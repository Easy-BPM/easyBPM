package com.easy.bpm.extensions.runtime

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.model.incident.*
import com.easy.bpm.repository.incident.IncidentEventRepository
import com.easy.bpm.repository.incident.IncidentRepository
import com.easy.bpm.repository.process.ProcessInstanceRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDateTime
import java.util.UUID

@Component
class ExtensionIncidentRetryService(private val incidents: IncidentRepository, private val events: IncidentEventRepository,
    private val processes: ProcessInstanceRepository, private val store: ExtensionInvocationStore, private val properties: ExtensionRuntimeProperties,
    private val entityManager: jakarta.persistence.EntityManager) {
    private fun conflict(): Nothing = throw ResponseStatusException(HttpStatus.CONFLICT, "Extension retry is stale or requires a new process entry")
    @Transactional fun retry(id: Long, actor: String?): Incident {
        if (!properties.enabled) conflict()
        val first = incidents.findById(id).orElseThrow { IllegalArgumentException("Incident not found") }
        val invocationId = try { UUID.fromString(first.externalReferenceId?.removePrefix("extension_invocation:")) } catch (_: Exception) { conflict() }
        val observedAttempt = store.get(invocationId)?.attempt ?: conflict()
        val instance = processes.findByIdForUpdate(first.processInstanceId) ?: conflict()
        val value = store.lock(invocationId) ?: conflict()
        // Reload under the process lock; all retry contenders take this lock before invocation/incident changes.
        val incident = incidents.findById(id).orElseThrow { IllegalArgumentException("Incident not found") }
        entityManager.refresh(incident)
        if (incident.source != IncidentSource.WORKER || incident.status !in setOf(IncidentStatus.OPEN, IncidentStatus.ACKNOWLEDGED) ||
            instance.status != ProcessStatus.FAILED || instance.errorNodeId != value.nodeId || value.processInstanceId != instance.id ||
            value.attempt != observedAttempt || !value.active || !value.applied || value.state !in setOf("FAILED", "OUTCOME_UNKNOWN") ||
            value.failureCode !in setOf("PACKAGE_UNAVAILABLE", "PACKAGE_MISMATCH", "SECRET_UNAVAILABLE", "ACTION_FAILED", "OUTCOME_UNKNOWN", "DISPATCH_TIMEOUT")) conflict()
        store.retry(value)
        instance.status = ProcessStatus.ACTIVE; instance.currentNode = (instance.currentNode.orEmpty() + value.nodeId).distinct(); instance.errorNodeId = null; instance.errorMessage = null; instance.updatedAt = LocalDateTime.now()
        processes.save(instance)
        incident.status = IncidentStatus.ACKNOWLEDGED; incident.acknowledgedAt = LocalDateTime.now(); incident.acknowledgedBy = actor; incident.updatedAt = LocalDateTime.now()
        incidents.save(incident)
        events.save(IncidentEvent(incidentId = incident.id, eventType = IncidentEventType.RETRY_REQUESTED, message = "Pinned extension invocation retry requested; external effects may repeat after an unknown outcome.", actor = actor))
        return incident
    }
}
