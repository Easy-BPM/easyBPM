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
            queuedAt = r.getTimestamp("queued_at").toInstant(), createdAt = r.getTimestamp("created_at").toInstant(), updatedAt = r.getTimestamp("updated_at").toInstant(),
            executionTokenId = r.getObject("execution_token_id", UUID::class.java))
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
    fun active(process: Long, node: String): ExtensionInvocation? = jdbc.query("SELECT * FROM extension_invocation WHERE process_instance_id=? AND node_id=? AND active=true AND execution_token_id IS NULL FOR UPDATE", row, process, node).firstOrNull()
    fun active(token: UUID): ExtensionInvocation? = jdbc.query("SELECT * FROM extension_invocation WHERE execution_token_id=? AND active=true FOR UPDATE", row, token).firstOrNull()
    /** Caller owns the process lock/entry transaction before acquiring invocation rows. */
    fun create(process: Long, node: String, config: JsonNode, snapshot: JsonNode, fingerprint: String, failure: String? = null, token: UUID? = null, operation: UUID? = null): ExtensionInvocation {
        entityManager.flush()
        if (token == null) active(process, node)?.let { return it } else active(token)?.let { return it }
        val id = operation ?: UUID.randomUUID()
        jdbc.update("""INSERT INTO extension_invocation(id,process_instance_id,node_id,extension_id,extension_version,action_id,fingerprint,snapshot,attempt,state,failure_code,active,applied,queued_at,created_at,updated_at,execution_token_id)
            VALUES(?,?,?,?,?,?,?,CAST(? AS jsonb),1,?,?,true,false,clock_timestamp(),clock_timestamp(),clock_timestamp(),?)""",
            id, process, node, config.path("extensionId").asText().take(128), config.path("extensionVersion").asText().take(32), config.path("actionId").asText().take(64), fingerprint, mapper.writeValueAsString(snapshot), if (failure == null) "PENDING" else "FAILED", failure, token)
        history(id, 1, if (failure == null) "PENDING" else "FAILED", failure)
        return get(id)!!
    }
    @Transactional
    fun claim(id: UUID, attempt: Int): ExtensionInvocation? {
        if (!properties.enabled) return null
        val observed = jdbc.query("SELECT process_instance_id,execution_token_id FROM extension_invocation WHERE id=?", { r, _ -> r.getLong(1) to r.getObject(2, UUID::class.java) }, id).singleOrNull() ?: return null
        val token = observed.second
        if (token != null) {
            val processState = jdbc.query("SELECT execution_model_version,status FROM process_instance WHERE id=? FOR UPDATE", { r, _ -> r.getInt(1) to r.getString(2) }, observed.first).singleOrNull()
            if (processState == null || processState.first != 2 || processState.second !in setOf("ACTIVE", "WAITING")) return null
        }
        val value = lock(id) ?: return null
        if (value.executionTokenId != token || value.attempt != attempt || !value.active || value.applied || value.state != "PENDING") return null
        val fence = UUID.randomUUID()
        if (token != null) {
            val work = jdbc.query("SELECT attempt,state,execution_token_id FROM process_execution_work WHERE process_instance_id=? AND id=? FOR UPDATE", { r, _ -> listOf(r.getInt(1), r.getString(2), r.getObject(3, UUID::class.java)) }, observed.first, id).singleOrNull()
            if (work == null || work[0] != attempt || work[1] != "PENDING" || work[2] != token) return null
            val claimed = jdbc.update("""UPDATE process_execution_work SET state='RUNNING',fence=?,lease_until=clock_timestamp()+(CAST(? AS integer)*INTERVAL '1 second')
                WHERE process_instance_id=? AND id=? AND execution_token_id=? AND attempt=? AND state='PENDING'""", fence, value.snapshot.path("timeoutSeconds").asInt(30), observed.first, id, token, attempt)
            if (claimed != 1) return null
        }
        val result = jdbc.query("""UPDATE extension_invocation i SET state='RUNNING',fence=?,deadline=clock_timestamp() + (CAST(i.snapshot->>'timeoutSeconds' AS integer)*INTERVAL '1 second'),updated_at=clock_timestamp()
            WHERE i.id=? AND i.attempt=? AND i.active=true AND i.applied=false AND i.state='PENDING'
            AND i.queued_at > clock_timestamp() - (? * INTERVAL '1 second')
            AND EXISTS(SELECT 1 FROM process_instance p WHERE p.id=i.process_instance_id AND p.status IN ('ACTIVE','WAITING') AND (i.execution_token_id IS NOT NULL OR p.current_nodes @> jsonb_build_array(i.node_id))) RETURNING i.*""", row, fence, id, attempt, properties.admissionWaitSeconds).firstOrNull()
        if (result == null && token != null) jdbc.update("UPDATE process_execution_work SET state='PENDING',fence=NULL,lease_until=NULL WHERE process_instance_id=? AND id=? AND fence=? AND state='RUNNING'", observed.first, id, fence)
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
            jdbc.update("UPDATE extension_invocation SET state=?,failure_code=?,fence=CASE WHEN execution_token_id IS NULL THEN NULL ELSE fence END,updated_at=clock_timestamp() WHERE id=? AND attempt=? AND state=?", if (unknown) "OUTCOME_UNKNOWN" else "FAILED", code, value.id, value.attempt, value.state)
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
        if (value.executionTokenId != null) {
            jdbc.update("UPDATE process_execution_work SET attempt=attempt+1,state='PENDING',fence=NULL,lease_until=NULL,result=NULL WHERE id=? AND attempt=? AND state='FAILED'", value.id, value.attempt)
        }
        jdbc.update("UPDATE extension_invocation SET attempt=attempt+1,state='PENDING',fence=NULL,deadline=NULL,result=NULL,failure_code=NULL,applied=false,queued_at=clock_timestamp(),updated_at=clock_timestamp() WHERE id=? AND attempt=?", value.id, value.attempt)
        history(value.id, value.attempt + 1, "PENDING", null)
    }
    private fun history(id: UUID, attempt: Int, state: String, reason: String?) {
        jdbc.update("INSERT INTO extension_invocation_attempt(invocation_id,attempt,state,reason,updated_at) VALUES(?,?,?,?,clock_timestamp()) ON CONFLICT(invocation_id,attempt) DO UPDATE SET state=EXCLUDED.state,reason=EXCLUDED.reason,updated_at=clock_timestamp()", id, attempt, state, reason)
        jdbc.update("DELETE FROM extension_invocation_attempt WHERE invocation_id=? AND attempt<=?", id, attempt - 100)
    }
    companion object { val FAILURE_CODES = setOf("PACKAGE_UNAVAILABLE","PACKAGE_MISMATCH","SECRET_UNAVAILABLE","ACTION_FAILED","OUTCOME_UNKNOWN","DISPATCH_TIMEOUT","INVALID_CONFIGURATION","INVALID_OUTPUT","PAYLOAD_LIMIT","RUNTIME_DISABLED") }
}
