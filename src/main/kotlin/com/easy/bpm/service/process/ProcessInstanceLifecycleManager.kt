package com.easy.bpm.service.process

import com.easy.bpm.enum.NodeType
import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.enum.TaskStatus
import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.model.process.ProcessInstanceEventType
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.repository.task.TaskRepository
import com.easy.bpm.repository.variable.ProcessVariableRepository
import com.easy.bpm.repository.variable.TaskVariableRepository
import com.easy.bpm.repository.worker.WorkerRequestRepository
import com.easy.bpm.service.message.MessageSubscriptionService
import com.easy.bpm.service.metrics.MetricsService
import com.easy.bpm.service.process.handler.ProcessUserTaskHandler
import com.easy.bpm.service.variable.HistoricVariableArchiver
import com.easy.bpm.util.BpmnXmlCodec
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.transaction.Transactional
import org.springframework.stereotype.Component
import java.time.LocalDateTime
import java.util.UUID
import com.easy.bpm.service.process.tokens.ExecutionTokenLedger
import com.easy.bpm.service.process.tokens.OccurrenceWorkStore
import com.easy.bpm.service.process.tokens.OccurrenceNotifications
import com.easy.bpm.service.process.tokens.TokenDestination
import com.easy.bpm.service.process.tokens.TokenLedgerException
import org.springframework.jdbc.core.JdbcTemplate
import com.easy.bpm.service.process.tokens.EventBasedGatewayRace

@Component
class ProcessInstanceLifecycleManager(
    private val processInstanceRepository: ProcessInstanceRepository,
    private val processVariableRepository: ProcessVariableRepository,
    private val taskVariableRepository: TaskVariableRepository,
    private val taskRepository: TaskRepository,
    private val workerRequestRepository: WorkerRequestRepository,
    private val objectMapper: ObjectMapper,
    private val messageSubscriptionService: MessageSubscriptionService,
    private val metricsService: MetricsService,
    private val timelineService: ProcessInstanceTimelineService,
    private val userTaskHandler: ProcessUserTaskHandler,
    private val historicVariableArchiver: HistoricVariableArchiver,
    private val extensionStore: com.easy.bpm.extensions.runtime.ExtensionInvocationStore? = null,
    private val extensionEntry: com.easy.bpm.extensions.runtime.ExtensionEntryService? = null,
    private val occurrenceLedger: ExecutionTokenLedger? = null,
    private val occurrenceWork: OccurrenceWorkStore? = null,
    private val occurrenceNotifications: OccurrenceNotifications? = null,
    private val jdbc: JdbcTemplate? = null,
    private val eventGatewayRace: EventBasedGatewayRace? = null
) {
    @Transactional
    fun moveProcessNode(processInstanceId: Long, fromNode: String, toNode: String): ProcessInstance {
        val instance = processInstanceRepository.findByIdForUpdate(processInstanceId)
            ?: throw IllegalArgumentException("Process instance not found")

        if (instance.executionModelVersion == 2) return moveOccurrence(instance, fromNode, toNode)

        val currentNodes = instance.currentNode ?: emptyList()
        if (!currentNodes.contains(fromNode)) {
            throw IllegalArgumentException("Instance is not currently at node '$fromNode'")
        }

        val definition = parseDefinition(instance.processDefinition.definitionJson)
        val toNodeDefinition = findNode(definition, toNode)
        extensionStore?.cancelNode(instance.id, fromNode)

        syncTasksForManualMove(instance, fromNode, toNode, toNodeDefinition)

        val movedNodes = currentNodes.map { if (it == fromNode) toNode else it }
        instance.currentNode = movedNodes
        if (instance.nodeHistory.lastOrNull() != toNode) {
            instance.nodeHistory = instance.nodeHistory + toNode
        }
        instance.updatedAt = LocalDateTime.now()

        val saved = processInstanceRepository.save(instance)
        if (toNodeDefinition.path("config").has("extensionInvocation")) extensionEntry?.enter(instance, toNodeDefinition)
        timelineService.record(
            processInstanceId = processInstanceId,
            nodeId = toNode,
            eventType = ProcessInstanceEventType.MANUAL_MOVE,
            message = "Token moved from '$fromNode' to '$toNode'.",
            details = "fromNode=$fromNode; toNode=$toNode"
        )
        timelineService.record(
            processInstanceId = processInstanceId,
            nodeId = toNode,
            eventType = ProcessInstanceEventType.NODE_ENTERED,
            message = "Entered node '$toNode'."
        )
        return saved
    }

    @Transactional
    fun stopProcessInstance(id: Long): ProcessInstance {
        val instance = processInstanceRepository.findByIdForUpdate(id)
            ?: throw IllegalArgumentException("Process instance not found")

        if (instance.status !in setOf(ProcessStatus.ACTIVE, ProcessStatus.WAITING)) {
            return instance
        }
        if (instance.executionModelVersion == 2) {
            requireNotNull(jdbc).update("UPDATE process_event_gateway_activation SET state='CANCELLED',completed_at=clock_timestamp() WHERE process_instance_id=? AND state='WAITING'", id)
            val marking = requireNotNull(occurrenceLedger).marking(id)
            marking.forEach { cancelOwnedOccurrenceRows(id, it.id) }
            requireNotNull(occurrenceLedger).cancel(id)
            requireNotNull(occurrenceWork).cancel(id)
            requireNotNull(occurrenceNotifications).cancel(id)
            cancelOccurrenceChildren(id)
        }
        extensionStore?.cancelProcess(id)

        val pendingTasks = taskRepository.findByProcessInstanceId(id)
            .filter { it.status == TaskStatus.PENDING }
        pendingTasks.forEach { task ->
            historicVariableArchiver.archiveTaskVariables(task)
            taskRepository.delete(task)
        }

        messageSubscriptionService.deleteSubscriptionsForInstance(id)

        instance.status = ProcessStatus.CANCELLED
        instance.currentNode = emptyList()
        instance.updatedAt = LocalDateTime.now()
        val saved = processInstanceRepository.save(instance)
        historicVariableArchiver.archiveProcessInstanceVariables(id)
        timelineService.record(
            processInstanceId = id,
            eventType = ProcessInstanceEventType.PROCESS_CANCELLED,
            message = "Process instance cancelled."
        )
        return saved
    }

    @Transactional
    fun deleteProcessInstance(id: Long) {
        val instance = processInstanceRepository.findByIdForUpdate(id)
            ?: throw IllegalArgumentException("Process instance not found")
        if (instance.executionModelVersion == 2) {
            requireNotNull(jdbc).update("UPDATE process_event_gateway_activation SET state='CANCELLED',completed_at=clock_timestamp() WHERE process_instance_id=? AND state='WAITING'", id)
            val marking = requireNotNull(occurrenceLedger).marking(id)
            marking.forEach { cancelOwnedOccurrenceRows(id, it.id) }
            requireNotNull(occurrenceLedger).cancel(id)
            requireNotNull(occurrenceWork).cancel(id)
            requireNotNull(occurrenceNotifications).cancel(id)
            cancelOccurrenceChildren(id)
        }
        extensionStore?.deleteProcess(id)

        val tasks = taskRepository.findByProcessInstanceId(id)
        tasks.forEach { task ->
            taskVariableRepository.deleteByTaskId(task.id)
        }

        taskRepository.deleteByProcessInstanceId(id)
        processVariableRepository.deleteByProcessInstanceId(id)
        messageSubscriptionService.deleteSubscriptionsForInstance(id)
        workerRequestRepository.deleteByProcessInstanceId(id)
        processInstanceRepository.delete(instance)
    }

    fun finishProcess(instance: ProcessInstance, endNodeId: String? = null) {
        if (endNodeId != null) {
            instance.currentNode = instance.currentNode.orEmpty().filter { it != endNodeId }
            if (instance.currentNode.orEmpty().isNotEmpty()) {
                processInstanceRepository.save(instance)
                return
            }
        }
        if (instance.status == ProcessStatus.COMPLETED) return
        instance.status = ProcessStatus.COMPLETED
        instance.currentNode = emptyList()
        instance.updatedAt = LocalDateTime.now()
        processInstanceRepository.save(instance)
        historicVariableArchiver.archiveProcessInstanceVariables(instance.id)

        metricsService.recordProcessCompleted()
        timelineService.record(
            processInstanceId = instance.id,
            eventType = ProcessInstanceEventType.PROCESS_COMPLETED,
            message = "Process instance completed."
        )
    }

    private fun syncTasksForManualMove(
        instance: ProcessInstance,
        fromNode: String,
        toNode: String,
        toNodeDefinition: JsonNode
    ) {
        val fromPendingTasks = taskRepository.findByProcessInstanceIdAndNodeIdAndStatus(
            instance.id,
            fromNode,
            TaskStatus.PENDING
        )

        fromPendingTasks.forEach { task ->
            historicVariableArchiver.archiveTaskVariables(task)
            taskRepository.delete(task)
        }

        val targetType = NodeType.fromString(toNodeDefinition.get("type").asText())
        if (targetType != NodeType.UserTask) {
            return
        }

        val existingTargetTasks = taskRepository.findByProcessInstanceIdAndNodeIdAndStatus(
            instance.id,
            toNode,
            TaskStatus.PENDING
        )

        if (existingTargetTasks.isEmpty()) {
            userTaskHandler.handleUserTask(instance, toNodeDefinition)
        }
    }

    /** Replaces every live occurrence at the selected node, preserving multiplicity and exact ownership. */
    private fun moveOccurrence(instance: ProcessInstance, fromNode: String, toNode: String): ProcessInstance {
        val ledger = requireNotNull(occurrenceLedger)
        val work = requireNotNull(occurrenceWork)
        val notifications = requireNotNull(occurrenceNotifications)
        val sources = ledger.marking(instance.id).filter { it.nodeId == fromNode }
        if (sources.isEmpty()) throw IllegalArgumentException("Instance is not currently at node '$fromNode'")
        val definition = parseDefinition(instance.processDefinition.definitionJson)
        findNode(definition, toNode)
        extensionStore?.cancelNode(instance.id, fromNode)
        sources.forEach { source ->
            eventGatewayRace?.cancelForManualMove(instance.id, source.id)
            cancelOwnedOccurrenceRows(instance.id, source.id)
            notifications.cancel(instance.id, source.id)
        }
        val transitioned = ledger.advance(instance.id, UUID.randomUUID(), sources.map { it.id },
            sources.map { TokenDestination(toNode, null) })
        transitioned.tokenIds.forEach { work.schedule(instance.id, it, UUID.randomUUID(), "EXECUTE") }
        work.markingChanged(instance.id)
        instance.currentNode = ledger.marking(instance.id).map { it.nodeId }.distinct()
        if (instance.nodeHistory.lastOrNull() != toNode) instance.nodeHistory = instance.nodeHistory + toNode
        instance.status = ProcessStatus.ACTIVE
        instance.updatedAt = LocalDateTime.now()
        val saved = processInstanceRepository.save(instance)
        timelineService.record(instance.id, ProcessInstanceEventType.MANUAL_MOVE, "Token moved from '$fromNode' to '$toNode'.", toNode,
            details = "fromNode=$fromNode; toNode=$toNode; occurrences=${sources.size}")
        sources.indices.forEach { index ->
            timelineService.recordOccurrence(instance.id, toNode, ProcessInstanceEventType.NODE_ENTERED, "Entered node '$toNode'.", transitioned.tokenIds[index], UUID.randomUUID())
        }
        return saved
    }

    private fun cancelOwnedOccurrenceRows(process: Long, token: UUID) {
        val jdbc = requireNotNull(jdbc)
        val tasks = jdbc.query("SELECT id FROM task WHERE process_instance_id=? AND execution_token_id=? AND status='PENDING'", { rs, _ -> rs.getLong(1) }, process, token)
        tasks.forEach { id ->
            taskRepository.findById(id).orElse(null)?.let { historicVariableArchiver.archiveTaskVariables(it) }
            taskRepository.deleteById(id)
        }
        jdbc.update("DELETE FROM message_subscription WHERE process_instance_id=? AND execution_token_id=?", process, token)
        jdbc.update("UPDATE worker_request SET status='FAILED',last_error='Occurrence cancelled by lifecycle change',completed_at=clock_timestamp() WHERE process_instance_id=? AND execution_token_id=? AND status IN ('PENDING','IN_PROGRESS')", process, token)
        jdbc.update("UPDATE extension_invocation SET state='CANCELLED',active=false,applied=true,fence=NULL,updated_at=clock_timestamp() WHERE process_instance_id=? AND execution_token_id=? AND active=true", process, token)
        jdbc.update("UPDATE extension_invocation_attempt SET state='CANCELLED',reason='Occurrence cancelled by lifecycle change',updated_at=clock_timestamp() WHERE invocation_id IN (SELECT id FROM extension_invocation WHERE process_instance_id=? AND execution_token_id=?) AND state IN ('PENDING','RUNNING')", process, token)
        jdbc.update("DELETE FROM decision_task_pin WHERE instance_id=? AND execution_token_id=?", process, token)
        jdbc.update("UPDATE process_execution_work SET state='CANCELLED',fence=NULL,lease_until=NULL WHERE process_instance_id=? AND execution_token_id=? AND state IN ('PENDING','RUNNING')", process, token)
        jdbc.update("UPDATE process_execution_outbox SET state='CANCELLED',lease_id=NULL,lease_until=NULL WHERE process_instance_id=? AND work_id IN (SELECT id FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=?) AND state IN ('PENDING','LEASED')", process, process, token)
    }

    private fun cancelOccurrenceChildren(parent: Long) {
        val jdbc = requireNotNull(jdbc)
        val childIds = jdbc.query("SELECT child_instance_id FROM call_activity_mapping WHERE parent_instance_id=? ORDER BY child_instance_id", { rs, _ -> rs.getLong(1) }, parent)
        childIds.forEach { childId ->
            val child = processInstanceRepository.findByIdForUpdate(childId) ?: return@forEach
            if (child.status in setOf(ProcessStatus.ACTIVE, ProcessStatus.WAITING)) {
                if (child.executionModelVersion == 2) {
                    occurrenceLedger?.marking(childId)?.forEach { cancelOwnedOccurrenceRows(childId, it.id) }
                    occurrenceLedger?.cancel(childId)
                    occurrenceWork?.cancel(childId)
                    occurrenceNotifications?.cancel(childId)
                }
                extensionStore?.cancelProcess(childId)
                child.status = ProcessStatus.CANCELLED
                child.currentNode = emptyList()
                child.updatedAt = LocalDateTime.now()
                processInstanceRepository.save(child)
                historicVariableArchiver.archiveProcessInstanceVariables(childId)
            }
        }
        jdbc.update("DELETE FROM call_activity_mapping WHERE parent_instance_id=?", parent)
    }

    private fun parseDefinition(definitionJson: String): JsonNode =
        BpmnXmlCodec.parseDefinition(definitionJson, objectMapper)

    private fun findNode(definition: JsonNode, nodeId: String): JsonNode =
        definition.get("nodes")
            .find { it.get("id").asText() == nodeId }
            ?: throw IllegalArgumentException("Node '$nodeId' not found")
}
