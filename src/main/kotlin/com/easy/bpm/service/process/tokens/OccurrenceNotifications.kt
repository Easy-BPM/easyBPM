package com.easy.bpm.service.process.tokens

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.util.UUID

data class OccurrenceNotification(val id: UUID, val process: Long, val kind: String, val payload: String, val lease: UUID)

@Service
class OccurrenceNotifications(private val jdbc: JdbcTemplate, mapper: ObjectMapper) {
    private val json = mapper.copy().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
    private fun lock(process: Long) {
        val version = jdbc.query("SELECT execution_model_version FROM process_instance WHERE id=? FOR UPDATE", { rs, _ -> rs.getInt(1) }, process).singleOrNull()
        if (version != 2) throw TokenLedgerException("TOKEN_MODEL_UNSUPPORTED")
    }

    @Transactional
    fun enqueue(process: Long, token: UUID, operation: UUID, kind: String, payload: Map<String, Any?>) {
        lock(process)
        if (kind !in setOf("TASK_CREATED", "TASK_COMPLETED", "MESSAGE_EXPECTED", "MESSAGE_THROWN")) throw TokenLedgerException("INVALID_NOTIFICATION")
        val attempt = jdbc.query("SELECT attempt FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=? AND id=?", { rs, _ -> rs.getInt(1) }, process, token, operation).singleOrNull() ?: throw TokenLedgerException("WORK_NOT_FOUND")
        val serialized = json.writeValueAsString(payload)
        if (serialized.toByteArray(Charsets.UTF_8).size > 2000000) throw TokenLedgerException("INVALID_NOTIFICATION")
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(serialized.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        jdbc.update("INSERT INTO process_occurrence_notification(id,process_instance_id,execution_token_id,operation_id,kind,payload,fingerprint,execution_attempt) VALUES (?,?,?,?,?,CAST(? AS jsonb),?,?) ON CONFLICT(operation_id,execution_attempt,kind) DO NOTHING", UUID.randomUUID(), process, token, operation, kind, serialized, fingerprint, attempt)
        val matches = jdbc.queryForObject("SELECT count(*) FROM process_occurrence_notification WHERE operation_id=? AND execution_attempt=? AND kind=? AND process_instance_id=? AND execution_token_id=? AND fingerprint=?", Long::class.java, operation, attempt, kind, process, token, fingerprint)
        if (matches != 1L) throw TokenLedgerException("NOTIFICATION_CONFLICT")
    }

    fun due(limit: Int = 100): List<Pair<UUID, Long>> {
        require(limit in 1..1000)
        return jdbc.query("SELECT id,process_instance_id FROM process_occurrence_notification WHERE state='PENDING' OR (state='LEASED' AND lease_until<=clock_timestamp()) ORDER BY created_at,id LIMIT ?", { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getLong(2) }, limit)
    }

    @Transactional
    fun lease(process: Long, id: UUID): OccurrenceNotification? {
        lock(process)
        val lease = UUID.randomUUID()
        return jdbc.query("""UPDATE process_occurrence_notification n SET state='LEASED',lease_id=?,lease_until=clock_timestamp()+INTERVAL '30 seconds'
            WHERE n.id=? AND n.process_instance_id=? AND (n.state='PENDING' OR (n.state='LEASED' AND n.lease_until<=clock_timestamp()))
            AND NOT EXISTS(SELECT 1 FROM process_occurrence_notification earlier WHERE earlier.process_instance_id=n.process_instance_id
                AND (earlier.created_at,earlier.id)<(n.created_at,n.id) AND earlier.state IN ('PENDING','LEASED'))
            RETURNING kind,payload::text""", { rs, _ -> OccurrenceNotification(id, process, rs.getString(1), rs.getString(2), lease) }, lease, id, process).singleOrNull()
    }

    /** Only a confirmed, non-returned broker publication authorizes this acknowledgement. */
    @Transactional
    fun acknowledge(notification: OccurrenceNotification): Boolean {
        lock(notification.process)
        return jdbc.update("UPDATE process_occurrence_notification SET state='SENT',lease_id=NULL,lease_until=NULL WHERE process_instance_id=? AND id=? AND state='LEASED' AND lease_id=?", notification.process, notification.id, notification.lease) == 1
    }

    @Transactional
    fun cancel(process: Long, token: UUID? = null) {
        lock(process)
        if (token == null) jdbc.update("UPDATE process_occurrence_notification SET state='CANCELLED',lease_id=NULL,lease_until=NULL WHERE process_instance_id=? AND state IN ('PENDING','LEASED')", process)
        else jdbc.update("UPDATE process_occurrence_notification SET state='CANCELLED',lease_id=NULL,lease_until=NULL WHERE process_instance_id=? AND execution_token_id=? AND state IN ('PENDING','LEASED')", process, token)
    }
}
