package com.easy.bpm.service.process.tokens

import com.easy.bpm.enum.TaskStatus
import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.model.process.ProcessInstanceEventType
import com.easy.bpm.model.task.Task
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.repository.task.TaskRepository
import com.easy.bpm.service.process.ProcessInstanceTimelineService
import com.easy.bpm.util.BpmnXmlCodec
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Uses TaskService's existing authorization/mapping/archive policies under process-first locking. */
@Service
class OccurrenceTaskCompletion(
    private val instances: ProcessInstanceRepository,
    private val tasks: TaskRepository,
    private val mapper: ObjectMapper,
    private val ledger: ExecutionTokenLedger,
    private val routing: OccurrenceRoutingCoordinator,
    private val notifications: OccurrenceNotifications,
    private val timeline: ProcessInstanceTimelineService,
    private val jdbc: JdbcTemplate
) {
    @Transactional
    fun tryComplete(taskId: Long, assignee: String, variables: Map<String, Any?>,
        authorize: (Task) -> Unit,
        apply: (Task, ProcessInstance, JsonNode) -> Unit,
        finish: (Task) -> Unit
    ): Boolean {
        val owner = jdbc.query("SELECT t.process_instance_id FROM task t JOIN process_instance p ON p.id=t.process_instance_id WHERE t.id=? AND p.execution_model_version=2", { rs, _ -> rs.getLong(1) }, taskId).singleOrNull() ?: return false
        val instance = instances.findByIdForUpdate(owner) ?: throw TokenLedgerException("PROCESS_NOT_FOUND")
        if (instance.executionModelVersion != 2) throw TokenLedgerException("TOKEN_MODEL_UNSUPPORTED")
        val task = tasks.findByIdForUpdate(taskId).orElseThrow { TokenLedgerException("TASK_NOT_FOUND") }
        if (task.processInstanceId != owner) throw TokenLedgerException("WORK_CONFLICT")
        authorize(task)
        if (task.status == TaskStatus.COMPLETED) throw IllegalStateException("Task already completed")
        if (instance.status.name !in setOf("ACTIVE", "WAITING")) throw TokenLedgerException("PROCESS_NOT_ACTIVE")
        val token = task.executionTokenId ?: throw TokenLedgerException("OCCURRENCE_REQUIRED")
        if (ledger.marking(owner).none { it.id == token && it.nodeId == task.nodeId }) throw TokenLedgerException("STALE_SOURCE")
        val operation = jdbc.query("SELECT id FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=? AND kind='EXECUTE' AND state='PENDING' AND entered_at IS NOT NULL", { rs, _ -> rs.getObject(1, UUID::class.java) }, owner, token).singleOrNull()
            ?: throw TokenLedgerException("WORK_NOT_FOUND")
        val definition = BpmnXmlCodec.parseDefinition(instance.processDefinition.definitionJson, mapper)
        val node = definition.path("nodes").singleOrNull { it.path("id").asText() == task.nodeId } ?: throw TokenLedgerException("INVALID_GRAPH")
        apply(task, instance, node)
        finish(task)
        val result = routing.advance(owner, token, operation)
        if (!result.fired) throw TokenLedgerException("INVALID_TASK_CONTINUATION")
        timeline.recordOccurrence(owner, task.nodeId, ProcessInstanceEventType.TASK_COMPLETED, "Task completed.", token, operation, task.id, assignee)
        notifications.enqueue(owner, token, operation, "TASK_COMPLETED", mapOf("taskId" to task.id, "processInstanceId" to owner, "nodeId" to task.nodeId, "assignee" to assignee, "variables" to variables))
        return true
    }
}
