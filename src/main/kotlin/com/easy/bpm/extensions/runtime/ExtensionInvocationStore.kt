package com.easy.bpm.extensions.runtime

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.persistence.EntityManager
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

@Component
class ExtensionInvocationStore(private val jdbc: JdbcTemplate, private val mapper: ObjectMapper, private val entityManager: EntityManager, private val contract: ExtensionRuntimeContract, private val properties: ExtensionRuntimeProperties) {
    private val precise = ExtensionJsonSupport.preciseMapper(mapper)
    private val row = RowMapper { r: ResultSet, _: Int ->
        ExtensionInvocation(id = r.getObject("id", UUID::class.java), processInstanceId = r.getLong("process_instance_id"), nodeId = r.getString("node_id"),
            extensionId = r.getString("extension_id"), extensionVersion = r.getString("extension_version"), actionId = r.getString("action_id"), fingerprint = r.getString("fingerprint"),
            snapshot = precise.readTree(r.getString("snapshot")), attempt = r.getInt("attempt"), state = r.getString("state"), fence = r.getObject("fence", UUID::class.java),
            deadline = r.getTimestamp("deadline")?.toInstant(), result = r.getString("result")?.let(precise::readTree), failureCode = r.getString("failure_code"), active = r.getBoolean("active"), applied = r.getBoolean("applied"),
            queuedAt = r.getTimestamp("queued_at").toInstant(), createdAt = r.getTimestamp("created_at").toInstant(), updatedAt = r.getTimestamp("updated_at").toInstant())
    }
    fun get(id: UUID): ExtensionInvocation? = jdbc.query("SELECT * FROM extension_invocation WHERE id=?", row, id).firstOrNull()
    fun variableSnapshot(process: Long, names: Set<String>? = null): Map<String, JsonNode> {
        names?.forEach { contract.validateVariableReference(mapper.nodeFactory.textNode(it)) }
        if (names?.isEmpty() == true) return emptyMap()
        entityManager.flush()
        return try {
            val filter = names?.let { " AND name IN (${it.joinToString(",") { "?" }})" }.orEmpty()
            val parameters = listOf<Any>(process) + names.orEmpty()
            jdbc.query("SELECT name,value::text AS value FROM process_variable WHERE process_instance_id=?$filter", { result, _ -> result.getString("name") to precise.readTree(result.getString("value")) }, *parameters.toTypedArray()).toMap()
        } catch (_: com.fasterxml.jackson.core.JsonProcessingException) {
            throw ExtensionRuntimeException("INVALID_CONFIGURATION")
        }
    }
    fun lock(id: UUID): ExtensionInvocation? = jdbc.query("SELECT * FROM extension_invocation WHERE id=? FOR UPDATE", row, id).firstOrNull()
    fun active(process: Long, node: String): ExtensionInvocation? = jdbc.query("SELECT * FROM extension_invocation WHERE process_instance_id=? AND node_id=? AND active=true FOR UPDATE", row, process, node).firstOrNull()
    /** Caller owns the process lock/entry transaction before acquiring invocation rows. */
    fun create(process: Long, node: String, config: JsonNode, snapshot: JsonNode, fingerprint: String, failure: String? = null): ExtensionInvocation {
        entityManager.flush()
        active(process, node)?.let { return it }
        val id = UUID.randomUUID()
        jdbc.update("""INSERT INTO extension_invocation(id,process_instance_id,node_id,extension_id,extension_version,action_id,fingerprint,snapshot,attempt,state,failure_code,active,applied,queued_at,created_at,updated_at)
            VALUES(?,?,?,?,?,?,?,CAST(? AS jsonb),1,?,?,true,false,clock_timestamp(),clock_timestamp(),clock_timestamp())""",
            id, process, node, config.path("extensionId").asText().take(128), config.path("extensionVersion").asText().take(32), config.path("actionId").asText().take(64), fingerprint, mapper.writeValueAsString(snapshot), if (failure == null) "PENDING" else "FAILED", failure)
        history(id, 1, if (failure == null) "PENDING" else "FAILED", failure)
        return get(id)!!
    }
    @Transactional
    fun claim(id: UUID, attempt: Int): ExtensionInvocation? {
        if (!properties.enabled) return null
        val fence = UUID.randomUUID()
        val result = jdbc.query("""UPDATE extension_invocation i SET state='RUNNING',fence=?,deadline=clock_timestamp() + (CAST(i.snapshot->>'timeoutSeconds' AS integer)*INTERVAL '1 second'),updated_at=clock_timestamp()
            WHERE i.id=? AND i.attempt=? AND i.active=true AND i.applied=false AND i.state='PENDING'
            AND i.queued_at > clock_timestamp() - (? * INTERVAL '1 second')
            AND EXISTS(SELECT 1 FROM process_instance p WHERE p.id=i.process_instance_id AND p.status IN ('ACTIVE','WAITING') AND p.current_nodes @> jsonb_build_array(i.node_id)) RETURNING i.*""", row, fence, id, attempt, properties.admissionWaitSeconds).firstOrNull()
        if (result != null) history(id, attempt, "RUNNING", null)
        return result
    }
    @Transactional
    fun finish(id: UUID, attempt: Int, fence: UUID, result: JsonNode?, failureCode: String?): Boolean {
        if (result != null) contract.bounded(result, 524_288)
        val code = failureCode?.takeIf { it in FAILURE_CODES } ?: if (failureCode != null) "ACTION_FAILED" else null
        if (result == null && code == null) throw ExtensionRuntimeException("INVALID_OUTPUT")
        val changed = jdbc.update("""UPDATE extension_invocation SET state=?,result=CAST(? AS jsonb),failure_code=?,updated_at=clock_timestamp()
            WHERE id=? AND attempt=? AND fence=? AND state='RUNNING' AND active=true AND applied=false AND deadline>clock_timestamp()""",
            if (code == null) "SUCCEEDED" else "FAILED", result?.let(mapper::writeValueAsString), code, id, attempt, fence)
        if (changed == 1) history(id, attempt, if (code == null) "SUCCEEDED" else "FAILED", code)
        return changed == 1
    }
    @Transactional fun expire(now: Instant = Instant.now()) {
        // Database time is authoritative. The argument exists for scanner/test clock observability only.
        val rows = jdbc.query("""SELECT * FROM extension_invocation WHERE active=true AND applied=false AND
            ((state='RUNNING' AND deadline<=clock_timestamp()) OR (state='PENDING' AND queued_at<=clock_timestamp()-(?*INTERVAL '1 second')))
            ORDER BY updated_at,id LIMIT 100 FOR UPDATE SKIP LOCKED""", row, properties.admissionWaitSeconds)
        rows.forEach { value ->
            val unknown = value.state == "RUNNING"; val code = if (unknown) "OUTCOME_UNKNOWN" else "DISPATCH_TIMEOUT"
            jdbc.update("UPDATE extension_invocation SET state=?,failure_code=?,fence=NULL,updated_at=clock_timestamp() WHERE id=? AND attempt=? AND state=?", if (unknown) "OUTCOME_UNKNOWN" else "FAILED", code, value.id, value.attempt, value.state)
            history(value.id, value.attempt, if (unknown) "OUTCOME_UNKNOWN" else "FAILED", code)
        }
    }
    fun recoverable(): List<ExtensionInvocation> = jdbc.query("SELECT * FROM extension_invocation WHERE active=true AND (state='PENDING' OR (state IN ('SUCCEEDED','FAILED','OUTCOME_UNKNOWN') AND applied=false)) ORDER BY updated_at,id LIMIT 100", row)
    fun dispatched(id: UUID, attempt: Int) { jdbc.update("UPDATE extension_invocation SET updated_at=clock_timestamp() WHERE id=? AND attempt=? AND state='PENDING'", id, attempt) }
    fun consume(id: UUID, attempt: Int, keepActiveForRetry: Boolean) { jdbc.update("UPDATE extension_invocation SET applied=true,active=?,updated_at=clock_timestamp() WHERE id=? AND attempt=?", keepActiveForRetry, id, attempt) }
    fun cancel(id: UUID) { jdbc.update("UPDATE extension_invocation SET state='CANCELLED',active=false,applied=true,fence=NULL,updated_at=clock_timestamp() WHERE id=?", id) }
    fun cancelProcess(process: Long) { jdbc.update("UPDATE extension_invocation SET state='CANCELLED',active=false,applied=true,fence=NULL,updated_at=clock_timestamp() WHERE process_instance_id=? AND active=true", process) }
    fun cancelNode(process: Long, node: String) { jdbc.update("UPDATE extension_invocation SET state='CANCELLED',active=false,applied=true,fence=NULL,updated_at=clock_timestamp() WHERE process_instance_id=? AND node_id=? AND active=true", process, node) }
    fun deleteProcess(process: Long) {
        jdbc.update("DELETE FROM extension_invocation_attempt WHERE invocation_id IN (SELECT id FROM extension_invocation WHERE process_instance_id=?)", process)
        jdbc.update("DELETE FROM extension_invocation WHERE process_instance_id=?", process)
    }
    fun retry(value: ExtensionInvocation) {
        jdbc.update("UPDATE extension_invocation SET attempt=attempt+1,state='PENDING',fence=NULL,deadline=NULL,result=NULL,failure_code=NULL,applied=false,queued_at=clock_timestamp(),updated_at=clock_timestamp() WHERE id=? AND attempt=?", value.id, value.attempt)
        history(value.id, value.attempt + 1, "PENDING", null)
    }
    private fun history(id: UUID, attempt: Int, state: String, reason: String?) {
        jdbc.update("INSERT INTO extension_invocation_attempt(invocation_id,attempt,state,reason,updated_at) VALUES(?,?,?,?,clock_timestamp()) ON CONFLICT(invocation_id,attempt) DO UPDATE SET state=EXCLUDED.state,reason=EXCLUDED.reason,updated_at=clock_timestamp()", id, attempt, state, reason)
        jdbc.update("DELETE FROM extension_invocation_attempt WHERE invocation_id=? AND attempt<=?", id, attempt - 100)
    }
    companion object { val FAILURE_CODES = setOf("PACKAGE_UNAVAILABLE","PACKAGE_MISMATCH","SECRET_UNAVAILABLE","ACTION_FAILED","OUTCOME_UNKNOWN","DISPATCH_TIMEOUT","INVALID_CONFIGURATION","INVALID_OUTPUT","PAYLOAD_LIMIT","RUNTIME_DISABLED") }
}
