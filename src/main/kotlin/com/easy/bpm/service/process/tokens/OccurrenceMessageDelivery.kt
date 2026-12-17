package com.easy.bpm.service.process.tokens

import com.easy.bpm.enum.MessageSubscriptionStatus
import com.easy.bpm.model.process.ProcessInstanceEventType
import com.easy.bpm.repository.message.MessageSubscriptionRepository
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.service.metrics.MetricsService
import com.easy.bpm.service.process.MessagePayloadMapper
import com.easy.bpm.service.process.ProcessInstanceTimelineService
import com.easy.bpm.service.process.ProcessVariableManager
import com.easy.bpm.util.BpmnXmlCodec
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.util.UUID

@Service
class OccurrenceMessageDelivery(
    private val instances: ProcessInstanceRepository,
    private val subscriptions: MessageSubscriptionRepository,
    private val variables: ProcessVariableManager,
    private val mapper: ObjectMapper,
    private val ledger: ExecutionTokenLedger,
    private val routing: OccurrenceRoutingCoordinator,
    private val timeline: ProcessInstanceTimelineService,
    private val metrics: MetricsService,
    private val jdbc: JdbcTemplate,
    private val eventRace: EventBasedGatewayRace? = null
) {
    /** false preserves the legacy/message-start path; never hands an occurrence row to that path. */
    @Transactional
    fun tryReceive(messageName: String, correlationKey: String, payload: Map<String, Any>?): Boolean {
        if (listOf(messageName, correlationKey).any { !validPostgresText(it) || it.codePointCount(0, it.length) > 255 }) throw TokenLedgerException("INVALID_MESSAGE")
        // Length framing preserves exact existing case/whitespace correlation semantics.
        val key = "${messageName.length}:$messageName${correlationKey.length}:$correlationKey"
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,103))", { rs -> rs.getObject(1); Unit }, key)
        val hint = jdbc.query("""SELECT s.id,s.process_instance_id,p.execution_model_version FROM message_subscription s
            JOIN process_instance p ON p.id=s.process_instance_id WHERE s.message_name=? AND s.correlation_key=? AND s.status='AWAITING'
            ORDER BY s.id LIMIT 1""", { rs, _ -> Triple(rs.getLong(1), rs.getLong(2), rs.getInt(3)) }, messageName, correlationKey).singleOrNull() ?: return false
        if (hint.third == 1) return false
        if (hint.third != 2) throw TokenLedgerException("TOKEN_MODEL_UNSUPPORTED")
        val instance = instances.findByIdForUpdate(hint.second) ?: throw TokenLedgerException("PROCESS_NOT_FOUND")
        if (instance.executionModelVersion != 2) throw TokenLedgerException("TOKEN_MODEL_UNSUPPORTED")
        val subscription = subscriptions.findByIdForUpdate(hint.first) ?: throw TokenLedgerException("WAIT_NOT_FOUND")
        if (subscription.processInstanceId != instance.id || subscription.messageName != messageName || subscription.correlationKey != correlationKey) throw TokenLedgerException("WAIT_CONFLICT")
        if (subscription.status != MessageSubscriptionStatus.AWAITING || instance.status.name !in setOf("ACTIVE", "WAITING")) throw TokenLedgerException("STALE_WAIT")
        val token = subscription.executionTokenId ?: throw TokenLedgerException("OCCURRENCE_REQUIRED")
        if (ledger.marking(instance.id).none { it.id == token && it.nodeId == subscription.nodeId }) throw TokenLedgerException("STALE_WAIT")
        val attempt = jdbc.query("SELECT id,attempt FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=? AND kind='EXECUTE' AND state='PENDING' AND entered_at IS NOT NULL", { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getInt(2) }, instance.id, token).singleOrNull() ?: throw TokenLedgerException("WORK_NOT_FOUND")
        if (subscription.executionAttempt != attempt.second) throw TokenLedgerException("STALE_WAIT")
        val operation = attempt.first
        when (eventRace?.claim(instance.id, token) ?: EventRaceClaim.NOT_RACE) {
            EventRaceClaim.LOST -> return true
            EventRaceClaim.WON, EventRaceClaim.NOT_RACE -> Unit
        }
        val definition = BpmnXmlCodec.parseDefinition(instance.processDefinition.definitionJson, mapper)
        val node = definition.path("nodes").singleOrNull { it.path("id").asText() == subscription.nodeId } ?: throw TokenLedgerException("INVALID_GRAPH")
        try {
            val mapped = MessagePayloadMapper.resolve(node, definition, payload, mapper)
            if (mapped == null) variables.saveMessageVariables(instance, payload)
            else mapped.forEach { (name, value) -> variables.upsertProcessVariable(instance.id, name, value) }
        } catch (_: Exception) { throw TokenLedgerException("MESSAGE_MAPPING_FAILED") }
        subscription.status = MessageSubscriptionStatus.RECEIVED
        subscription.messagePayload = payload
        subscription.receivedAt = LocalDateTime.now()
        subscriptions.save(subscription)
        if (!routing.advance(instance.id, token, operation).fired) throw TokenLedgerException("INVALID_WAIT_CONTINUATION")
        timeline.recordOccurrence(instance.id, subscription.nodeId, ProcessInstanceEventType.MESSAGE_RECEIVED, "Message received.", token, operation)
        metrics.recordMessageEventReceived(messageName)
        return true
    }
}
