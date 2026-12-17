package com.easy.bpm.service.process.tokens

import com.easy.bpm.enum.MessageSubscriptionStatus
import com.easy.bpm.model.process.ProcessInstanceEventType
import com.easy.bpm.repository.message.MessageSubscriptionRepository
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.service.process.ProcessInstanceTimelineService
import com.easy.bpm.util.BpmnXmlCodec
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.util.UUID

@Service
class OccurrenceTimerTimeouts(
    private val instances: ProcessInstanceRepository,
    private val subscriptions: MessageSubscriptionRepository,
    private val mapper: ObjectMapper,
    private val ledger: ExecutionTokenLedger,
    private val routing: OccurrenceRoutingCoordinator,
    private val timeline: ProcessInstanceTimelineService,
    private val jdbc: JdbcTemplate,
    private val failures: OccurrenceFailureService? = null,
    private val eventRace: EventBasedGatewayRace? = null
) {
    fun due(): List<Long> = jdbc.query("""SELECT s.id FROM message_subscription s JOIN process_instance p ON p.id=s.process_instance_id
        WHERE p.execution_model_version=2 AND p.status IN ('ACTIVE','WAITING') AND s.execution_token_id IS NOT NULL
        AND s.status='AWAITING' AND s.timeout_at<=? ORDER BY s.timeout_at,s.id LIMIT 100""", { rs, _ -> rs.getLong(1) }, LocalDateTime.now())

    /** Null means legacy. IDs from the scanner are hints, never locked before the process. */
    @Transactional
    fun tryTimeout(id: Long): Boolean? {
        val owner = jdbc.query("SELECT s.process_instance_id FROM message_subscription s JOIN process_instance p ON p.id=s.process_instance_id WHERE s.id=? AND p.execution_model_version=2", { rs, _ -> rs.getLong(1) }, id).singleOrNull() ?: return null
        val instance = instances.findByIdForUpdate(owner) ?: return false
        if (instance.executionModelVersion != 2) throw TokenLedgerException("TOKEN_MODEL_UNSUPPORTED")
        val subscription = subscriptions.findByIdForUpdate(id) ?: return false
        if (subscription.processInstanceId != owner) throw TokenLedgerException("WAIT_CONFLICT")
        if (instance.status.name !in setOf("ACTIVE", "WAITING") || subscription.status != MessageSubscriptionStatus.AWAITING || subscription.timeoutAt == null || subscription.timeoutAt!!.isAfter(LocalDateTime.now())) return false
        val token = subscription.executionTokenId ?: throw TokenLedgerException("OCCURRENCE_REQUIRED")
        if (ledger.marking(owner).none { it.id == token && it.nodeId == subscription.nodeId }) return false
        val definition = BpmnXmlCodec.parseDefinition(instance.processDefinition.definitionJson, mapper)
        val node = definition.path("nodes").singleOrNull { it.path("id").asText() == subscription.nodeId } ?: throw TokenLedgerException("INVALID_GRAPH")
        val timer = node.path("type").asText() == "TimerEvent" && subscription.messageName == "__internal.timer__"
        if (!timer && node.path("type").asText() != "MessageEvent") throw TokenLedgerException("INVALID_WAIT_TYPE")
        val attempt = jdbc.query("SELECT id,attempt FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=? AND kind='EXECUTE' AND state='PENDING' AND entered_at IS NOT NULL", { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getInt(2) }, owner, token).singleOrNull() ?: throw TokenLedgerException("WORK_NOT_FOUND")
        if (subscription.executionAttempt != attempt.second) return false
        val operation = attempt.first
        when (eventRace?.claim(owner, token) ?: EventRaceClaim.NOT_RACE) {
            EventRaceClaim.LOST -> return true
            EventRaceClaim.WON, EventRaceClaim.NOT_RACE -> Unit
        }
        subscription.status = MessageSubscriptionStatus.TIMEOUT
        subscription.receivedAt = LocalDateTime.now()
        subscriptions.save(subscription)
        if (timer) {
            if (!routing.advance(owner, token, operation).fired) throw TokenLedgerException("INVALID_WAIT_CONTINUATION")
            timeline.recordOccurrence(owner, subscription.nodeId, ProcessInstanceEventType.TIMER_TRIGGERED, "Timer triggered.", token, operation)
        } else {
            val boundary = definition.path("nodes").firstOrNull { it.path("type").asText() == "ErrorBoundaryEvent" && it.path("attachedTo").asText() == subscription.nodeId }
            if (boundary != null) {
                if (!routing.errorBoundary(owner, token, operation, boundary.path("id").asText()).fired) throw TokenLedgerException("INVALID_WAIT_CONTINUATION")
                timeline.recordOccurrence(owner, boundary.path("id").asText(), ProcessInstanceEventType.GATEWAY_EVALUATED, "Message timeout routed through error boundary.", token, operation)
            } else requireNotNull(failures).fail(owner, token, operation, "MESSAGE_WAIT_TIMEOUT", com.easy.bpm.model.incident.IncidentSource.MESSAGE)
        }
        return true
    }
}

/** Each timeout uses its own proxied process transaction, independently of legacy batch claims. */
@Service
class OccurrenceTimeoutPoller(private val timeouts: OccurrenceTimerTimeouts) {
    private val log = org.slf4j.LoggerFactory.getLogger(javaClass)
    @Scheduled(fixedDelay = 1000, initialDelayString = "\${easybpm.occurrences.initial-delay-ms:10000}")
    fun poll() {
        for (id in timeouts.due()) {
            try { timeouts.tryTimeout(id) }
            catch (_: TokenLedgerException) { log.warn("Occurrence timeout requires runtime recovery") }
        }
    }
}
