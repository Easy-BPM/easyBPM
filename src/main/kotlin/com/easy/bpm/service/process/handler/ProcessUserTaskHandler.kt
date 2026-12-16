package com.easy.bpm.service.process.handler

import com.easy.bpm.messaging.RabbitPublisher
import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.model.process.ProcessInstanceEventType
import com.easy.bpm.model.task.Task
import com.easy.bpm.repository.task.TaskRepository
import com.easy.bpm.service.form.FormService
import com.easy.bpm.service.metrics.MetricsService
import com.easy.bpm.service.process.ProcessInstanceTimelineService
import com.easy.bpm.service.process.ProcessVariableManager
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.stereotype.Component

@Component
class ProcessUserTaskHandler(
    private val formService: FormService,
    private val taskRepository: TaskRepository,
    private val rabbitPublisher: RabbitPublisher,
    private val metricsService: MetricsService,
    private val variableManager: ProcessVariableManager,
    private val timelineService: ProcessInstanceTimelineService,
    private val slaService: com.easy.bpm.service.task.TaskSlaService? = null,
    private val notifications: com.easy.bpm.service.process.tokens.OccurrenceNotifications? = null
) {
    fun handleUserTask(instance: ProcessInstance, node: JsonNode, tokenId: java.util.UUID? = null, operationId: java.util.UUID? = null) {
        val form = resolveUserTaskForm(node)
        val task = taskRepository.save(
            Task(
                processInstanceId = instance.id,
                title = node.get("name").asText(),
                nodeId = node.get("id").asText(),
                formId = form?.id,
                executionTokenId = tokenId
            )
        )

        try { slaService?.configure(task, node) } catch (ex: IllegalArgumentException) {
            taskRepository.delete(task)
            throw ex
        }
        metricsService.recordTaskCreated(task.nodeId)
        if (tokenId != null) {
            timelineService.recordOccurrence(instance.id, task.nodeId, ProcessInstanceEventType.TASK_CREATED,
                "Task created.", tokenId, requireNotNull(operationId), task.id)
        } else timelineService.record(
            processInstanceId = instance.id,
            nodeId = task.nodeId,
            eventType = ProcessInstanceEventType.TASK_CREATED,
            message = "Task '${task.title ?: task.nodeId}' created.",
            details = "taskId=${task.id}"
        )

        if (tokenId == null) try {
            rabbitPublisher.publishTaskCreated(
                mapOf(
                    "taskId" to task.id,
                    "processInstanceId" to task.processInstanceId,
                    "nodeId" to task.nodeId,
                    "title" to task.title,
                    "formDbId" to task.formId,
                    "formId" to form?.formId
                )
            )
        } catch (_: Exception) {
        }

        if (tokenId != null) requireNotNull(notifications).enqueue(instance.id, tokenId, requireNotNull(operationId), "TASK_CREATED",
            mapOf("taskId" to task.id, "processInstanceId" to instance.id, "nodeId" to task.nodeId, "title" to task.title,
                "formDbId" to task.formId, "formId" to form?.formId))

        variableManager.applyTaskInputs(task, node, instance)
    }

    private fun resolveUserTaskForm(node: JsonNode) =
        node.get("config")?.get("formId")?.asText()?.trim()?.takeIf { it.isNotEmpty() }?.let { configuredFormRef ->
            formService.getLatestVersionByFormId(configuredFormRef)
                ?: configuredFormRef.toLongOrNull()?.let(formService::getById)
                ?: formService.getLatestVersionByName(configuredFormRef)
        } ?: formService.getLatestVersionByName(node.get("id").asText())
}
