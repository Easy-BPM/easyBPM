package com.easy.bpm.extensions.runtime

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.extensions.sdk.FieldDescriptor
import com.easy.bpm.model.incident.*
import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.model.process.ProcessInstanceEventType
import com.easy.bpm.repository.incident.IncidentEventRepository
import com.easy.bpm.repository.incident.IncidentRepository
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.service.process.*
import com.easy.bpm.util.BpmnXmlCodec
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.util.UUID
import com.easy.bpm.service.process.tokens.OccurrenceFailureService
import com.easy.bpm.service.process.tokens.OccurrenceRoutingCoordinator
import com.easy.bpm.service.process.tokens.TokenLedgerException
import org.springframework.jdbc.core.JdbcTemplate

@Component
class ExtensionResultApplicationService(private val processes: ProcessInstanceRepository, private val store: ExtensionInvocationStore,
    private val variables: ProcessVariableManager, private val contract: ExtensionRuntimeContract, private val mapper: ObjectMapper,
    private val navigator: ProcessNavigator, private val engine: ProcessExecutionEngine, private val incidents: IncidentRepository,
    private val incidentEvents: IncidentEventRepository, private val timeline: ProcessInstanceTimelineService, private val meters: MeterRegistry,
    private val routing: OccurrenceRoutingCoordinator, private val failures: OccurrenceFailureService, private val jdbc: JdbcTemplate) {
    @Transactional
    fun apply(id: UUID) {
        val observed = store.get(id) ?: return
        val process = processes.findByIdForUpdate(observed.processInstanceId) ?: return
        val value = store.lock(id) ?: return
        if (!value.active || value.applied || value.state !in setOf("SUCCEEDED", "FAILED", "OUTCOME_UNKNOWN")) return
        if (process.status !in setOf(ProcessStatus.ACTIVE, ProcessStatus.WAITING) || value.nodeId !in process.currentNode.orEmpty()) { store.cancel(id); return }
        val definition = BpmnXmlCodec.parseDefinition(process.processDefinition.definitionJson, mapper)
        val node = definition.path("nodes").firstOrNull { it.path("id").asText() == value.nodeId } ?: run { store.cancel(id); return }
        if (!node.path("config").has("extensionInvocation")) { store.cancel(id); return }
        var failure = value.failureCode
        val writes = linkedMapOf<String, JsonNode>()
        if (value.state == "SUCCEEDED") {
            try {
                val result = value.result ?: throw ExtensionRuntimeException("INVALID_OUTPUT")
                val schema = value.snapshot.path("outputSchema").map { f -> FieldDescriptor(f.path("id").asText(), f.path("label").asText(), f.path("type").asText(), f.path("required").asBoolean()) }
                contract.validateTyped(schema, result, true); contract.bounded(result, 524_288)
                for (binding in value.snapshot.path("outputs")) {
                    val source = binding.path("sourceName").asText(); val target = binding.path("targetVariable").asText()
                    if (source.isBlank() || target.isBlank() || target.length > 255 || writes.containsKey(target) || !result.has(source)) throw ExtensionRuntimeException("INVALID_OUTPUT")
                    writes[target] = result[source]
                }
            } catch (error: ExtensionRuntimeException) { failure = error.code }
        }
        val boundary = if (failure == null) null else navigator.findAttachedErrorBoundary(node, definition)
        val continueProcess = failure == null || boundary != null
        if (value.executionTokenId != null) {
            applyOccurrenceResult(process, value, node, boundary, continueProcess, failure, writes)
            meters.counter("easybpm.extension.applied", "outcome", if (failure == null) "success" else "failure", "reason", failure ?: "SUCCEEDED").increment()
            return
        }
        // JDBC consumes before graph continuation, so a same-node loop entry gets a fresh UUID now.
        store.consume(value.id, value.attempt, keepActiveForRetry = !continueProcess)
        if (failure == null) {
            writes.forEach { (name, data) -> variables.upsertProcessVariable(process.id, name, data) }
            resolveIncident(value)
        } else if (boundary != null) {
            val name = boundary.path("config").path("exceptionVariable").asText()
            if (name.isNotBlank()) variables.upsertProcessVariable(process.id, name, mapper.createObjectNode().put("code", failure).put("message", "Extension action failed"))
        } else {
            fail(process, value, failure)
        }
        timeline.record(processInstanceId = process.id, nodeId = value.nodeId, eventType = if (failure == null) ProcessInstanceEventType.WORKER_COMPLETED else ProcessInstanceEventType.WORKER_FAILED,
            message = "Extension action ${if (failure == null) "completed" else "failed"}.", details = "invocation=${value.id};attempt=${value.attempt};reason=${failure ?: "SUCCEEDED"};outputs=${if (failure == null) writes.size else 0}")
        if (continueProcess) {
            val next = navigator.getNextNodes(boundary ?: node, definition, process)
            navigator.advanceProcess(process, next, definition, value.nodeId)
            engine.executeNodes(next, process, definition)
        }
        meters.counter("easybpm.extension.applied", "outcome", if (failure == null) "success" else "failure", "reason", failure ?: "SUCCEEDED").increment()
    }

    private fun applyOccurrenceResult(process: ProcessInstance, value: ExtensionInvocation, node: JsonNode, boundary: JsonNode?, continueProcess: Boolean,
        failure: String?, writes: Map<String, JsonNode>) {
        val token = value.executionTokenId ?: throw TokenLedgerException("OCCURRENCE_REQUIRED")
        val work = jdbc.query("SELECT state,attempt,fence FROM process_execution_work WHERE process_instance_id=? AND id=? AND execution_token_id=? FOR UPDATE",
            { rs, _ -> listOf(rs.getString(1), rs.getInt(2), rs.getObject(3, UUID::class.java)) }, process.id, value.id, token).singleOrNull()
            ?: throw TokenLedgerException("WORK_NOT_FOUND")
        if (work[1] != value.attempt || work[2] != value.fence || work[0] !in (if (failure == null) setOf("RUNNING") else setOf("PENDING", "RUNNING", "FAILED"))) throw TokenLedgerException("STALE_SOURCE")
        // Consume the invocation and advance the exact occurrence in one process-locked transaction.
        store.consume(value.id, value.attempt, keepActiveForRetry = !continueProcess)
        if (failure == null) {
            resolveIncident(value)
            val result = routing.complete(process.id, token, value.id) { instance, _ -> writes.forEach { (name, data) -> variables.upsertProcessVariable(instance.id, name, data) } }
            if (!result.fired) throw TokenLedgerException("STALE_SOURCE")
            timeline.recordOccurrence(process.id, value.nodeId, ProcessInstanceEventType.WORKER_COMPLETED, "Extension action completed.", token, value.id)
        } else if (boundary != null) {
            val name = boundary.path("config").path("exceptionVariable").asText()
            if (name.isNotBlank()) variables.upsertProcessVariable(process.id, name, mapper.createObjectNode().put("code", failure).put("message", "Extension action failed"))
            val result = routing.errorBoundary(process.id, token, value.id, boundary.path("id").asText())
            if (!result.fired) throw TokenLedgerException("STALE_SOURCE")
            timeline.recordOccurrence(process.id, value.nodeId, ProcessInstanceEventType.WORKER_FAILED, "Extension action failed.", token, value.id)
        } else {
            failures.fail(process.id, token, value.id, failure, IncidentSource.WORKER)
        }
    }
    private fun fail(process: ProcessInstance, value: ExtensionInvocation, code: String) {
        process.status = ProcessStatus.FAILED; process.currentNode = process.currentNode.orEmpty().filter { it != value.nodeId }
        process.errorNodeId = value.nodeId; process.errorMessage = "Extension action failed: $code"; process.updatedAt = LocalDateTime.now()
        processes.save(process)
        val reference = "extension_invocation:${value.id}"
        val previous = incidents.findByProcessInstanceId(process.id).firstOrNull { it.externalReferenceId == reference && it.status != IncidentStatus.RESOLVED }
        val incident = previous ?: Incident(processInstanceId = process.id, nodeId = value.nodeId, source = IncidentSource.WORKER, message = process.errorMessage!!, externalReferenceId = reference)
        if (previous != null) incident.occurrenceCount++
        incident.status = IncidentStatus.OPEN; incident.message = process.errorMessage!!
        incident.technicalDetails = "invocation=${value.id};attempt=${value.attempt};reason=$code"
        incident.updatedAt = LocalDateTime.now(); incident.lastOccurredAt = LocalDateTime.now()
        val saved = incidents.saveAndFlush(incident)
        incidentEvents.save(IncidentEvent(incidentId = saved.id, eventType = if (previous == null) IncidentEventType.CREATED else IncidentEventType.OCCURRED_AGAIN, message = "Extension action failed: $code"))
    }
    private fun resolveIncident(value: ExtensionInvocation) {
        incidents.findByProcessInstanceId(value.processInstanceId).filter { it.externalReferenceId == "extension_invocation:${value.id}" && it.status != IncidentStatus.RESOLVED }.forEach {
            it.status = IncidentStatus.RESOLVED; it.resolutionAction = IncidentResolutionAction.RETRIED_SUCCESSFULLY; it.resolvedAt = LocalDateTime.now(); it.updatedAt = LocalDateTime.now()
            incidents.save(it)
            incidentEvents.save(IncidentEvent(incidentId = it.id, eventType = IncidentEventType.RESOLVED, message = "Extension action retry succeeded."))
        }
    }
}
