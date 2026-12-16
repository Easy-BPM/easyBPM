package com.easy.bpm.service.worker

import com.easy.bpm.model.worker.WorkerRequestStatus
import com.easy.bpm.repository.worker.WorkerRequestRepository
import com.easy.bpm.service.process.ProcessService
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.time.LocalDateTime
import com.easy.bpm.model.incident.IncidentSource
import com.easy.bpm.service.process.tokens.OccurrenceFailureService
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

@Service
class WorkerRequestTimeoutService(
    private val workerRequestRepository: WorkerRequestRepository,
    private val processService: ProcessService,
    private val jdbc: JdbcTemplate,
    private val occurrenceFailures: OccurrenceFailureService
) {
    private val logger = LoggerFactory.getLogger(WorkerRequestTimeoutService::class.java)

    companion object {
        private const val TIMEOUT_MINUTES = 2L
    }

    @Scheduled(fixedDelay = 30000, initialDelay = 60000)
    @Transactional
    fun failTimedOutApiTasks() {
        val cutoff = LocalDateTime.now().minusMinutes(TIMEOUT_MINUTES)
        // Read IDs as hints only. Model-2 timeout paths acquire process/work locks before
        // updating the worker tracker to preserve the runtime's process-first order.
        val timedOut = workerRequestRepository.findTimedOutRequests(listOf(WorkerRequestStatus.IN_PROGRESS, WorkerRequestStatus.PENDING), cutoff)

        timedOut.forEach { request ->
            val message = "API task '${request.nodeId}' timed out after $TIMEOUT_MINUTES minutes without completion"
            logger.warn("Failing timed out API task: instance={}, node={}, request={}", request.processInstanceId, request.nodeId, request.id)

            val token = request.executionTokenId
            if (token != null) {
                jdbc.query("SELECT id FROM process_instance WHERE id=? FOR UPDATE", { rs, _ -> rs.getLong(1) }, request.processInstanceId).singleOrNull() ?: return@forEach
                val work = jdbc.query("""SELECT id,state,attempt,fence,lease_until,result IS NOT NULL FROM process_execution_work
                    WHERE process_instance_id=? AND execution_token_id=? AND kind='EXECUTE' FOR UPDATE""", { rs, _ ->
                    listOf(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getInt(3), rs.getObject(4, UUID::class.java), rs.getTimestamp(5)?.toInstant(), rs.getBoolean(6))
                }, request.processInstanceId, token).singleOrNull() ?: return@forEach
                if (work[5] == true) return@forEach // A durable result is applied by occurrence recovery.
                val expired = work[1] == "RUNNING" && work[4] is java.time.Instant && (work[4] as java.time.Instant).isBefore(java.time.Instant.now())
                if (!expired) return@forEach
                val changed = jdbc.update("UPDATE worker_request SET status='DLQ',last_error=?,completed_at=now() WHERE id=? AND status IN ('IN_PROGRESS','PENDING') AND last_attempt_at<?", "EXTERNAL_OUTCOME_UNKNOWN", request.id, cutoff)
                if (changed == 1) occurrenceFailures.fail(request.processInstanceId, token, work[0] as UUID, "EXTERNAL_OUTCOME_UNKNOWN", IncidentSource.WORKER)
                return@forEach
            }

            request.status = WorkerRequestStatus.DLQ
            request.lastError = message
            request.completedAt = LocalDateTime.now()
            workerRequestRepository.save(request)

            processService.markServiceTaskTimedOut(
                processInstanceId = request.processInstanceId,
                nodeId = request.nodeId,
                errorMessage = message,
                externalReferenceId = "worker_request:${request.id}"
            )
        }
    }
}
