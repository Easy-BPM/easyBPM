package com.easy.bpm.service.process.tokens

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import com.easy.bpm.model.process.ProcessInstanceEventType
import com.easy.bpm.service.process.ProcessInstanceTimelineService

enum class EventRaceClaim { NOT_RACE, WON, LOST }

/** Serializes message and timer contenders under the owning process transaction. */
@Service
class EventBasedGatewayRace(private val jdbc: JdbcTemplate, private val timeline: ProcessInstanceTimelineService? = null) {
    @Transactional
    fun claim(process: Long, token: UUID): EventRaceClaim {
        val activationRow = jdbc.query("SELECT event_gateway_activation_id IS NOT NULL,event_gateway_activation_id::text FROM process_execution_token WHERE process_instance_id=? AND id=?", { rs, _ -> rs.getBoolean(1) to rs.getString(2) }, process, token).singleOrNull()
            ?: return EventRaceClaim.LOST
        if (!activationRow.first) return EventRaceClaim.NOT_RACE
        val activation = UUID.fromString(requireNotNull(activationRow.second))
        val activationData = jdbc.query("SELECT state,gateway_node_id FROM process_event_gateway_activation WHERE process_instance_id=? AND id=? FOR UPDATE", { rs, _ -> rs.getString(1) to rs.getString(2) }, process, activation).singleOrNull()
        if (activationData?.first != "WAITING") return EventRaceClaim.LOST
        jdbc.update("UPDATE process_event_gateway_activation SET state='WON',winner_token_id=?,completed_at=clock_timestamp() WHERE process_instance_id=? AND id=? AND state='WAITING'", token, process, activation)
        val losers = jdbc.query("SELECT id FROM process_execution_token WHERE process_instance_id=? AND event_gateway_activation_id=? AND id<>? AND status IN ('ACTIVE','WAITING')", { rs, _ -> rs.getObject(1, UUID::class.java) }, process, activation, token)
        losers.forEach { losing ->
            jdbc.update("UPDATE message_subscription SET status='CANCELLED',received_at=clock_timestamp() WHERE process_instance_id=? AND execution_token_id=? AND status='AWAITING'", process, losing)
            jdbc.update("UPDATE process_execution_token SET status='CANCELLED' WHERE process_instance_id=? AND id=? AND status IN ('ACTIVE','WAITING')", process, losing)
            jdbc.update("UPDATE process_execution_work SET state='CANCELLED',fence=NULL,lease_until=NULL WHERE process_instance_id=? AND execution_token_id=? AND state IN ('PENDING','RUNNING')", process, losing)
            jdbc.update("UPDATE process_execution_outbox SET state='CANCELLED',lease_id=NULL,lease_until=NULL WHERE process_instance_id=? AND work_id IN (SELECT id FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=?) AND state IN ('PENDING','LEASED')", process, process, losing)
            jdbc.update("UPDATE process_occurrence_notification SET state='CANCELLED',lease_id=NULL,lease_until=NULL WHERE process_instance_id=? AND execution_token_id=? AND state IN ('PENDING','LEASED')", process, losing)
        }
        val operation = jdbc.query("SELECT id FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=? AND kind='EXECUTE' ORDER BY created_at DESC LIMIT 1", { rs, _ -> rs.getObject(1, UUID::class.java) }, process, token).singleOrNull()
        if (operation != null) timeline?.recordOccurrence(process, activationData.second, ProcessInstanceEventType.GATEWAY_EVALUATED,
            "Event-based gateway selected the first committed event.", token, operation)
        return EventRaceClaim.WON
    }

    /** Manual movement cancels this race while preserving the selected source token for replacement. */
    @Transactional
    fun cancelForManualMove(process: Long, token: UUID) {
        val activationRow = jdbc.query("SELECT event_gateway_activation_id IS NOT NULL,event_gateway_activation_id::text FROM process_execution_token WHERE process_instance_id=? AND id=?", { rs, _ -> rs.getBoolean(1) to rs.getString(2) }, process, token).singleOrNull() ?: return
        if (!activationRow.first) return
        val activation = UUID.fromString(requireNotNull(activationRow.second))
        jdbc.update("UPDATE process_event_gateway_activation SET state='CANCELLED',completed_at=clock_timestamp() WHERE process_instance_id=? AND id=? AND state='WAITING'", process, activation)
        val siblings = jdbc.query("SELECT id FROM process_execution_token WHERE process_instance_id=? AND event_gateway_activation_id=? AND id<>? AND status IN ('ACTIVE','WAITING')", { rs, _ -> rs.getObject(1, UUID::class.java) }, process, activation, token)
        siblings.forEach { sibling ->
            jdbc.update("UPDATE message_subscription SET status='CANCELLED',received_at=clock_timestamp() WHERE process_instance_id=? AND execution_token_id=? AND status='AWAITING'", process, sibling)
            jdbc.update("UPDATE process_execution_token SET status='CANCELLED' WHERE process_instance_id=? AND id=? AND status IN ('ACTIVE','WAITING')", process, sibling)
            jdbc.update("UPDATE process_execution_work SET state='CANCELLED',fence=NULL,lease_until=NULL WHERE process_instance_id=? AND execution_token_id=? AND state IN ('PENDING','RUNNING')", process, sibling)
            jdbc.update("UPDATE process_execution_outbox SET state='CANCELLED',lease_id=NULL,lease_until=NULL WHERE process_instance_id=? AND work_id IN (SELECT id FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=?) AND state IN ('PENDING','LEASED')", process, process, sibling)
            jdbc.update("UPDATE process_occurrence_notification SET state='CANCELLED',lease_id=NULL,lease_until=NULL WHERE process_instance_id=? AND execution_token_id=? AND state IN ('PENDING','LEASED')", process, sibling)
        }
    }
}
