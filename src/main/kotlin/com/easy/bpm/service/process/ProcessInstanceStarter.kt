package com.easy.bpm.service.process

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.model.process.ProcessDefinition
import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.model.process.ProcessInstanceEventType
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.service.metrics.MetricsService
import com.easy.bpm.util.BpmnXmlCodec
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.transaction.Transactional
import org.springframework.stereotype.Component
import org.springframework.beans.factory.annotation.Value
import com.easy.bpm.service.process.tokens.OccurrenceProcessAdmission
import com.easy.bpm.service.process.tokens.OccurrenceStartDispatcher

@Component
class ProcessInstanceStarter(
    private val processInstanceRepository: ProcessInstanceRepository,
    private val objectMapper: ObjectMapper,
    private val metricsService: MetricsService,
    private val timelineService: ProcessInstanceTimelineService,
    private val variableManager: ProcessVariableManager,
    private val navigator: ProcessNavigator,
    private val executionEngine: ProcessExecutionEngine,
    private val occurrenceAdmission: OccurrenceProcessAdmission? = null,
    private val occurrenceStartDispatcher: OccurrenceStartDispatcher? = null,
    @Value("\${easybpm.occurrences.admission-enabled:false}") private val occurrenceAdmissionEnabled: Boolean = false
) {
    @Transactional
    fun startWithDefinition(
        definition: ProcessDefinition,
        initialVariables: Map<String, Any?> = emptyMap(),
        startNodeId: String? = null
    ): ProcessInstance {
        val startTime = System.currentTimeMillis()
        val json = BpmnXmlCodec.parseDefinition(definition.definitionJson, objectMapper)
        if (occurrenceAdmissionEnabled) {
            requireNotNull(occurrenceAdmission) { "Occurrence admission is unavailable" }.validateDefinition(json)
        }

        val instance = processInstanceRepository.save(
            ProcessInstance(
                processDefinition = definition,
                status = ProcessStatus.ACTIVE,
                currentNode = emptyList(),
                executionModelVersion = if (occurrenceAdmissionEnabled) 2 else 1
            )
        )

        metricsService.recordProcessStarted()
        timelineService.record(
            processInstanceId = instance.id,
            eventType = ProcessInstanceEventType.PROCESS_STARTED,
            message = "Process instance started."
        )

        variableManager.initializeProcessVariables(instance, json)
        initialVariables.forEach { (name, value) ->
            variableManager.upsertProcessVariable(instance.id, name, objectMapper.valueToTree(value))
        }

        // Retain the established start-node validation before durable model-2 admission.
        val startNodes = navigator.getStartNodes(instance, json, startNodeId)
        val initialOccurrenceOperation = if (occurrenceAdmissionEnabled) {
            requireNotNull(occurrenceAdmission) { "Occurrence admission is unavailable" }.initializeStart(instance, startNodeId)
        } else {
            instance.currentNode = startNodes
            instance.nodeHistory = startNodes
            null
        }
        processInstanceRepository.save(instance)

        (if (occurrenceAdmissionEnabled) instance.currentNode.orEmpty() else startNodes).forEach { nodeId ->
            timelineService.record(
                processInstanceId = instance.id,
                nodeId = nodeId,
                eventType = ProcessInstanceEventType.NODE_ENTERED,
                message = "Entered node '$nodeId'."
            )
        }

        if (initialOccurrenceOperation != null) {
            requireNotNull(occurrenceStartDispatcher) { "Occurrence start dispatcher is unavailable" }
                .executeInitialPrefix(instance.id, initialOccurrenceOperation)
        } else {
            executionEngine.executeNodes(startNodes, instance, json)
        }

        val duration = System.currentTimeMillis() - startTime
        metricsService.recordProcessExecution(duration)

        return instance
    }
}
