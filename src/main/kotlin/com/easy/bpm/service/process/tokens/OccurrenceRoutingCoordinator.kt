package com.easy.bpm.service.process.tokens

import com.easy.bpm.enum.NodeType
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.service.process.GatewayService
import com.easy.bpm.util.BpmnXmlCodec
import com.easy.bpm.service.process.EventBasedGatewayGraphValidator
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.JsonNode
import com.easy.bpm.model.process.ProcessInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import com.easy.bpm.enum.TaskStatus
import com.easy.bpm.repository.task.TaskRepository
import com.easy.bpm.service.variable.HistoricVariableArchiver
import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.model.process.ProcessInstanceEventType
import com.easy.bpm.service.metrics.MetricsService
import com.easy.bpm.service.process.ProcessInstanceTimelineService
import java.time.LocalDateTime

data class OccurrenceAdvance(val fired: Boolean, val replay: Boolean, val tokenIds: List<UUID>)

/** Routes a previously completed occurrence. It never executes external effects or admits instances. */
@Service
class OccurrenceRoutingCoordinator(
    private val instances: ProcessInstanceRepository,
    private val mapper: ObjectMapper,
    private val gateways: GatewayService,
    private val ledger: ExecutionTokenLedger,
    private val work: OccurrenceWorkStore,
    private val jdbc: JdbcTemplate,
    private val tasks: TaskRepository,
    private val historicVariables: HistoricVariableArchiver,
    private val timeline: ProcessInstanceTimelineService,
    private val metrics: MetricsService
) {
    @Transactional
    fun advance(process: Long, token: UUID, operation: UUID): OccurrenceAdvance = route(process, token, operation, null) { _, _ -> }

    @Transactional
    fun complete(process: Long, token: UUID, operation: UUID, applyOutputs: (ProcessInstance, JsonNode) -> Unit): OccurrenceAdvance =
        route(process, token, operation, null, applyOutputs)

    @Transactional
    fun errorBoundary(process: Long, token: UUID, operation: UUID, boundaryNodeId: String): OccurrenceAdvance =
        route(process, token, operation, boundaryNodeId) { _, _ -> }

    private fun route(process: Long, token: UUID, operation: UUID, boundaryNodeId: String?, applyOutputs: (ProcessInstance, JsonNode) -> Unit): OccurrenceAdvance {
        val instance = instances.findByIdForUpdate(process) ?: throw TokenLedgerException("PROCESS_NOT_FOUND")
        if (instance.executionModelVersion != 2) throw TokenLedgerException("TOKEN_MODEL_UNSUPPORTED")
        if (boundaryNodeId != null && !validTokenIdentifier(boundaryNodeId)) throw TokenLedgerException("INVALID_GRAPH")
        val existing = jdbc.query("SELECT state,result->>'transitionId',result->>'boundaryNodeId' FROM process_execution_work WHERE process_instance_id=? AND id=? AND execution_token_id=?", { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getString(3)) }, process, operation, token).singleOrNull()
            ?: throw TokenLedgerException("WORK_NOT_FOUND")
        if (existing.first == "SUCCEEDED" && existing.second != null) {
            if (existing.third != boundaryNodeId) throw TokenLedgerException("TRANSITION_CONFLICT")
            val outputs = jdbc.query("SELECT id FROM process_execution_token WHERE process_instance_id=? AND birth_transition_id=? ORDER BY id", { rs, _ -> rs.getObject(1, UUID::class.java) }, process, UUID.fromString(existing.second))
            return OccurrenceAdvance(true, true, outputs)
        }
        if (instance.status.name !in setOf("ACTIVE", "WAITING") || existing.first !in setOf("PENDING", "RUNNING")) throw TokenLedgerException("STALE_SOURCE")
        val marking = ledger.marking(process)
        val current = marking.singleOrNull { it.id == token } ?: throw TokenLedgerException("STALE_SOURCE")
        val definition = BpmnXmlCodec.parseDefinition(instance.processDefinition.definitionJson, mapper)
        try { EventBasedGatewayGraphValidator.validate(definition) } catch (_: IllegalArgumentException) { throw TokenLedgerException("INVALID_EVENT_GATEWAY") }
        val nodes = definition.path("nodes").toList()
        if (nodes.size > 10000 || nodes.any { !validTokenIdentifier(it.path("id").asText()) } || nodes.map { it.path("id").asText() }.toSet().size != nodes.size) throw TokenLedgerException("INVALID_GRAPH")
        val currentNode = nodes.singleOrNull { it.path("id").asText() == current.nodeId } ?: throw TokenLedgerException("INVALID_GRAPH")
        val node = if (boundaryNodeId == null) currentNode else nodes.singleOrNull { it.path("id").asText() == boundaryNodeId && it.path("type").asText() == "ErrorBoundaryEvent" && it.path("attachedTo").asText() == current.nodeId } ?: throw TokenLedgerException("INVALID_BOUNDARY")
        val routingNodeId = node.path("id").asText()
        val nodeIds = nodes.map { it.path("id").asText() }.toSet()
        val flowNodes = definition.path("flows").toList()
        val flows = flowNodes.map { ExecutionFlow(it.path("id").asText(), (it.get("source") ?: it.path("from")).asText(), (it.get("target") ?: it.path("to")).asText()) }
        if (flows.size > 10000 || flows.map { it.id }.toSet().size != flows.size || flows.any { !validTokenIdentifier(it.id) || it.source !in nodeIds || it.target !in nodeIds } || marking.any { it.nodeId !in nodeIds }) throw TokenLedgerException("INVALID_GRAPH")
        if (marking.any { marked -> marked.incomingFlowId != null && flows.none { it.id == marked.incomingFlowId && it.target == marked.nodeId } }) throw TokenLedgerException("INVALID_ARRIVAL")
        val type = try { NodeType.fromString(node.path("type").asText()) } catch (_: IllegalArgumentException) { throw TokenLedgerException("INVALID_GRAPH") }
        val incoming = flows.filter { it.target == routingNodeId }
        val outgoing = flows.filter { it.source == routingNodeId }
        val sources = when {
            type == NodeType.InclusiveGateway && incoming.size > 1 -> InclusiveMarking.consumable(current.nodeId, flows, marking)
            type == NodeType.ParallelGateway && incoming.size > 1 -> incoming.mapNotNull { flow -> marking.filter { it.nodeId == current.nodeId && it.incomingFlowId == flow.id }.minByOrNull { it.id.toString() }?.id }.takeIf { it.size == incoming.size }.orEmpty()
            else -> listOf(token)
        }
        // Readiness is decided before any outgoing expression, including a combined join/split.
        if (sources.isEmpty()) {
            if (type in setOf(NodeType.InclusiveGateway, NodeType.ParallelGateway) && incoming.size > 1) {
                recordGatewayEvent(process, routingNodeId, token, operation, "join-wait", "Gateway '$routingNodeId' is waiting for other branch arrivals.")
            }
            return OccurrenceAdvance(false, false, emptyList())
        }
        if (token !in sources) return OccurrenceAdvance(false, false, emptyList())
        applyOutputs(instance, currentNode)
        val selected = when (type) {
            NodeType.EndEvent -> emptyList()
            NodeType.InclusiveGateway -> {
                val branches = outgoing.map { flow -> InclusiveBranch(flow.id, flow.source, flow.target, flowNodes.single { it.path("id").asText() == flow.id }.get("condition")?.takeUnless { it.isNull }?.asText()) }
                InclusiveSplit.select(current.nodeId, branches, node.get("defaultFlowId")?.takeUnless { it.isNull }?.asText()) { gateways.evaluateCondition(it, instance) }.map { branch -> flows.single { it.id == branch.id } }
            }
            NodeType.ExclusiveGateway -> {
                val selectedFlow = outgoing.firstOrNull { flow ->
                    val expression = flowNodes.single { it.path("id").asText() == flow.id }.get("condition")?.takeUnless { it.isNull }?.asText()
                    expression.isNullOrBlank() || try { gateways.evaluateCondition(expression, instance) } catch (_: Exception) { throw TokenLedgerException("CONDITION_FAILED") }
                } ?: throw TokenLedgerException("NO_ROUTE")
                listOf(selectedFlow)
            }
            NodeType.EventBasedGateway -> outgoing.also { if (it.size < 2) throw TokenLedgerException("INVALID_EVENT_GATEWAY") }
            else -> outgoing.also { if (it.isEmpty()) throw TokenLedgerException("NO_ROUTE") }
        }
        val destinations = selected.map { TokenDestination(it.target, it.id) }
        val eventActivation = if (type == NodeType.EventBasedGateway) UUID.randomUUID() else null
        if (eventActivation != null) {
            jdbc.update("INSERT INTO process_event_gateway_activation(id,process_instance_id,gateway_node_id,source_token_id) VALUES (?,?,?,?)", eventActivation, process, routingNodeId, token)
        }
        val outputs = if (type == NodeType.InclusiveGateway && incoming.size > 1) {
            val result = ledger.fireJoin(process, operation, current.nodeId, flows, destinations)
            if (!result.fired) return OccurrenceAdvance(false, false, emptyList())
            result.tokenIds
        } else ledger.advance(process, operation, sources, destinations, eventActivation).tokenIds
        if (type in setOf(NodeType.InclusiveGateway, NodeType.ParallelGateway, NodeType.ExclusiveGateway, NodeType.EventBasedGateway)) {
            val selectedIds = selected.map { it.id }
            val shown = selectedIds.take(20).joinToString(",")
            val suffix = if (selectedIds.size > 20) ",…" else ""
            recordGatewayEvent(process, routingNodeId, token, operation, "routed", "Gateway '$routingNodeId' selected ${selectedIds.size} flow(s): $shown$suffix.")
        }
        if (boundaryNodeId != null) sources.forEach { cancelBoundaryOwnedResources(process, it) }
        sources.forEach { source ->
            jdbc.update("UPDATE process_execution_work SET state='SUCCEEDED',fence=NULL,lease_until=NULL,result=coalesce(result,'{}'::jsonb)||jsonb_build_object('transitionId',CAST(? AS text),'boundaryNodeId',CAST(? AS text)) WHERE process_instance_id=? AND execution_token_id=?", operation.toString(), boundaryNodeId, process, source)
            jdbc.update("UPDATE process_execution_outbox SET state='CANCELLED',lease_id=NULL,lease_until=NULL WHERE process_instance_id=? AND work_id IN (SELECT id FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=?) AND state IN ('PENDING','LEASED')", process, process, source)
        }
        outputs.forEach { next -> work.schedule(process, next, UUID.randomUUID(), "EXECUTE") }
        work.markingChanged(process)
        val remaining = ledger.marking(process)
        instance.currentNode = remaining.map { it.nodeId }.distinct()
        if (remaining.isEmpty() && jdbc.queryForObject("SELECT count(*) FROM call_activity_mapping WHERE parent_instance_id=?", Long::class.java, process) == 0L && instance.status in setOf(ProcessStatus.ACTIVE, ProcessStatus.WAITING)) {
            instance.status = ProcessStatus.COMPLETED
            instance.updatedAt = LocalDateTime.now()
            historicVariables.archiveProcessInstanceVariables(process)
            timeline.recordOccurrence(process, routingNodeId, ProcessInstanceEventType.PROCESS_COMPLETED, "Process instance completed.", token, operation)
            metrics.recordProcessCompleted()
        }
        instances.save(instance)
        return OccurrenceAdvance(true, false, outputs)
    }

    /** Idempotent timeline evidence contains only bounded flow identity and occurrence IDs. */
    private fun recordGatewayEvent(process: Long, node: String, token: UUID, operation: UUID, phase: String, message: String) {
        val details = "occurrence=$token; operation=$operation; phase=$phase"
        val exists = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM process_instance_event WHERE process_instance_id=? AND node_id=? AND event_type='GATEWAY_EVALUATED' AND details=?)", Boolean::class.java, process, node, details) == true
        if (!exists) timeline.recordOccurrence(process, node, ProcessInstanceEventType.GATEWAY_EVALUATED, message, token, operation, detailSuffix = "phase=$phase")
    }

    /** Error boundaries invalidate only resources linked to the failed occurrence. */
    private fun cancelBoundaryOwnedResources(process: Long, token: UUID) {
        tasks.findByProcessInstanceId(process).filter { it.executionTokenId == token && it.status == TaskStatus.PENDING }
            .forEach { historicVariables.archiveTaskVariables(it); tasks.delete(it) }
        jdbc.update("UPDATE message_subscription SET status='FAILED' WHERE process_instance_id=? AND execution_token_id=? AND status IN ('AWAITING','RECEIVED')", process, token)
        jdbc.update("UPDATE worker_request SET status='FAILED',last_error='Occurrence cancelled by error boundary',completed_at=clock_timestamp() WHERE process_instance_id=? AND execution_token_id=? AND status IN ('PENDING','IN_PROGRESS')", process, token)
        jdbc.update("UPDATE extension_invocation SET state='CANCELLED',active=false,applied=true,fence=NULL,updated_at=clock_timestamp() WHERE process_instance_id=? AND execution_token_id=? AND active=true", process, token)
        jdbc.update("UPDATE extension_invocation_attempt SET state='CANCELLED',reason='Occurrence cancelled by error boundary',updated_at=clock_timestamp() WHERE invocation_id IN (SELECT id FROM extension_invocation WHERE process_instance_id=? AND execution_token_id=?) AND state IN ('PENDING','RUNNING')", process, token)
        jdbc.update("DELETE FROM decision_task_pin WHERE instance_id=? AND execution_token_id=?", process, token)
    }
}
