package com.easy.bpm.service.process.tokens

import com.easy.bpm.enum.NodeType
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.service.process.handler.ProcessMessageNodeHandler
import com.easy.bpm.service.process.handler.ProcessUserTaskHandler
import com.easy.bpm.service.process.handler.CallActivityHandler
import com.easy.bpm.service.process.handler.ProcessBusinessRuleTaskHandler
import com.easy.bpm.util.BpmnXmlCodec
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Materializes node work for a durable model-2 occurrence; waits remain live until their own completion. */
@Service
class OccurrenceNodeEntry(
    private val instances: ProcessInstanceRepository,
    private val mapper: ObjectMapper,
    private val users: ProcessUserTaskHandler,
    private val messages: ProcessMessageNodeHandler,
    private val routing: OccurrenceRoutingCoordinator,
    private val ledger: ExecutionTokenLedger,
    private val work: OccurrenceWorkStore,
    private val jdbc: JdbcTemplate,
    private val callActivities: CallActivityHandler,
    private val externalWork: OccurrenceExternalWork,
    private val businessRules: ProcessBusinessRuleTaskHandler
) {
    @Transactional
    fun enter(process: Long, operation: UUID, attempt: Int = 1): Boolean {
        val instance = instances.findByIdForUpdate(process) ?: throw TokenLedgerException("PROCESS_NOT_FOUND")
        if (instance.executionModelVersion != 2) throw TokenLedgerException("TOKEN_MODEL_UNSUPPORTED")
        val record = jdbc.query("SELECT execution_token_id,state,entered_at IS NOT NULL FROM process_execution_work WHERE process_instance_id=? AND id=? AND kind='EXECUTE' AND attempt=?", { rs, _ -> Triple(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getBoolean(3)) }, process, operation, attempt).singleOrNull()
            ?: return false
        if (record.second != "PENDING" || record.third) return false
        if (instance.status.name !in setOf("ACTIVE", "WAITING")) return false
        val token = ledger.marking(process).singleOrNull { it.id == record.first } ?: return false
        val definition = BpmnXmlCodec.parseDefinition(instance.processDefinition.definitionJson, mapper)
        val node = definition.path("nodes").singleOrNull { it.path("id").asText() == token.nodeId } ?: throw TokenLedgerException("INVALID_GRAPH")
        val type = try { NodeType.fromString(node.path("type").asText()) } catch (_: IllegalArgumentException) { throw TokenLedgerException("INVALID_GRAPH") }
        when (type) {
            NodeType.StartEvent, NodeType.MessageStartEvent, NodeType.EndEvent, NodeType.ExclusiveGateway, NodeType.EventBasedGateway,
            NodeType.ParallelGateway, NodeType.InclusiveGateway -> {
                routing.advance(process, token.id, operation)
            }
            NodeType.UserTask -> users.handleUserTask(instance, node, token.id, operation)
            NodeType.MessageEvent -> messages.handleMessageEvent(instance, node, token.id, operation)
            NodeType.MessageIntermediateThrowEvent -> {
                messages.enqueueOccurrenceMessageThrow(instance, node, token.id, operation)
                if (!routing.advance(process, token.id, operation).fired) throw TokenLedgerException("INVALID_MESSAGE_CONTINUATION")
            }
            NodeType.MessageIntermediateCatchEvent -> messages.handleMessageIntermediateCatchEvent(instance, node, token.id, operation)
            NodeType.TimerEvent -> messages.handleTimerEvent(instance, node, "__internal.timer__", token.id, operation)
            NodeType.CallActivity -> callActivities.executeOccurrenceCallActivity(instance, node, definition, token.id, operation)
            NodeType.BusinessRuleTask -> {
                val result = routing.complete(process, token.id, operation) { locked, currentNode -> businessRules.execute(locked, currentNode) }
                if (!result.fired) throw TokenLedgerException("INVALID_TASK_CONTINUATION")
            }
            NodeType.APITask, NodeType.ServiceTask, NodeType.AiTask, NodeType.CodeTask,
            NodeType.AgentProcessCall -> externalWork.enter(instance, node, token.id, operation)
            // Admission is blocked until every existing node type has an occurrence-safe adapter.
            else -> throw TokenLedgerException("OCCURRENCE_ADAPTER_NOT_READY")
        }
        if (type == NodeType.EventBasedGateway) {
            val children = jdbc.query("SELECT id,attempt FROM process_execution_work WHERE process_instance_id=? AND execution_token_id IN (SELECT id FROM process_execution_token WHERE process_instance_id=? AND birth_transition_id=?) AND kind='EXECUTE' ORDER BY id",
                { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getInt(2) }, process, process, operation)
            if (children.size < 2) throw TokenLedgerException("INVALID_EVENT_GATEWAY")
            children.forEach { (childOperation, childAttempt) ->
                enter(process, childOperation, childAttempt)
                jdbc.update("UPDATE process_execution_outbox SET state='CANCELLED',lease_id=NULL,lease_until=NULL WHERE process_instance_id=? AND work_id=? AND state IN ('PENDING','LEASED')", process, childOperation)
            }
        }
        val stillLive = ledger.marking(process).any { it.id == token.id }
        if (stillLive) {
            jdbc.update("UPDATE process_execution_token SET status='WAITING' WHERE process_instance_id=? AND id=? AND status='ACTIVE'", process, token.id)
            work.materialized(process, operation)
        }
        val marking = ledger.marking(process)
        instance.currentNode = marking.map { it.nodeId }.distinct()
        instances.save(instance)
        return true
    }

}
