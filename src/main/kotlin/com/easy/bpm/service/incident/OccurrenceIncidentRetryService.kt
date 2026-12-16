package com.easy.bpm.service.incident

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.model.incident.Incident
import com.easy.bpm.model.incident.IncidentEvent
import com.easy.bpm.model.incident.IncidentEventType
import com.easy.bpm.model.incident.IncidentSource
import com.easy.bpm.model.incident.IncidentStatus
import com.easy.bpm.model.process.ProcessInstanceEventType
import com.easy.bpm.repository.incident.IncidentEventRepository
import com.easy.bpm.repository.incident.IncidentRepository
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.service.process.ProcessInstanceTimelineService
import com.easy.bpm.service.process.tokens.ExecutionTokenLedger
import com.easy.bpm.service.process.tokens.OccurrenceWorkStore
import com.easy.bpm.service.process.tokens.TokenLedgerException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.util.UUID

/** Resumes an exact failed model-2 occurrence without routing by ambiguous node ID. */
@Service
class OccurrenceIncidentRetryService(
    private val incidents: IncidentRepository,
    private val events: IncidentEventRepository,
    private val instances: ProcessInstanceRepository,
    private val ledger: ExecutionTokenLedger,
    private val work: OccurrenceWorkStore,
    private val timeline: ProcessInstanceTimelineService,
    private val jdbc: JdbcTemplate
) {
    private val referencePattern = Regex("^work:([0-9a-fA-F-]{36}):attempt:([1-9][0-9]*)$")

    @Transactional
    fun retry(incident: Incident, actor: String?): Incident {
        if (incident.source !in setOf(IncidentSource.PROCESS_ENGINE, IncidentSource.WORKER))
            throw IllegalStateException("This incident source does not support occurrence retry")
        if (incident.status == IncidentStatus.ACKNOWLEDGED && incident.resolutionNote?.contains("Occurrence retry requested") == true) return incident
        if (incident.status == IncidentStatus.RESOLVED) throw IllegalStateException("Resolved incidents cannot be retried")
        val token = incident.executionTokenId ?: throw IllegalStateException("Incident has no execution occurrence")
        val reference = incident.externalReferenceId?.let(referencePattern::matchEntire)
            ?: throw IllegalStateException("Incident has no retryable execution attempt")
        val operation = runCatching { UUID.fromString(reference.groupValues[1]) }.getOrNull()
            ?: throw IllegalStateException("Incident has no retryable execution attempt")
        val failedAttempt = reference.groupValues[2].toIntOrNull()
            ?: throw IllegalStateException("Incident has no retryable execution attempt")

        val instance = instances.findByIdForUpdate(incident.processInstanceId)
            ?: throw IllegalArgumentException("Process instance not found")
        if (instance.executionModelVersion != 2) throw IllegalStateException("Incident does not belong to occurrence execution")
        if (instance.status != ProcessStatus.FAILED) {
            val latest = incidents.findById(incident.id).orElse(incident)
            if (latest.status == IncidentStatus.ACKNOWLEDGED && latest.resolutionNote?.contains("Occurrence retry requested") == true) return latest
            throw IllegalStateException("Process instance is not failed")
        }
        if (jdbc.queryForObject("SELECT count(*) FROM process_execution_work WHERE process_instance_id=? AND id=? AND execution_token_id=? AND kind='EXECUTE' AND state='FAILED' AND attempt=?", Long::class.java,
                instance.id, operation, token, failedAttempt) != 1L) throw IllegalStateException("Failed execution attempt is no longer retryable")
        if (ledger.marking(instance.id).none { it.id == token }) throw TokenLedgerException("STALE_SOURCE")

        work.retryFailed(instance.id, token, operation)
        instance.status = ProcessStatus.ACTIVE
        instance.currentNode = ledger.marking(instance.id).map { it.nodeId }.distinct()
        instance.errorNodeId = null
        instance.errorMessage = null
        instance.updatedAt = LocalDateTime.now()
        instances.save(instance)
        work.markingChanged(instance.id)

        val now = LocalDateTime.now()
        incident.status = IncidentStatus.ACKNOWLEDGED
        incident.acknowledgedAt = now
        incident.acknowledgedBy = actor
        incident.resolutionNote = listOfNotNull(incident.resolutionNote, "Occurrence retry requested${actor?.let { " by $it" } ?: ""}.").joinToString(" ")
        incident.updatedAt = now
        val saved = incidents.save(incident)
        events.save(IncidentEvent(incidentId = saved.id, eventType = IncidentEventType.RETRY_REQUESTED,
            message = "Occurrence retry requested.", actor = actor))
        timeline.record(instance.id, ProcessInstanceEventType.INCIDENT_RETRY_REQUESTED,
            "Retry requested for incident #${incident.id}.", incident.nodeId, actor = actor)
        return saved
    }
}
