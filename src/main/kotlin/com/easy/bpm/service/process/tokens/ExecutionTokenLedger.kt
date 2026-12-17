package com.easy.bpm.service.process.tokens

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import java.security.MessageDigest

class TokenLedgerException(val code: String) : IllegalStateException("Token ledger rejected: $code")
data class TokenDestination(val nodeId: String, val incomingFlowId: String?)
data class JoinFiring(val fired: Boolean, val replay: Boolean, val tokenIds: List<UUID>)
data class TokenTransitionResult(val applied: Boolean, val tokenIds: List<UUID>)

/** Durable model-2 occurrence ledger; admission remains operator-gated until acceptance passes. */
@Service
class ExecutionTokenLedger(private val jdbc: JdbcTemplate) {
    private fun lock(process: Long, allowTerminal: Boolean = false) {
        val row = jdbc.query("SELECT execution_model_version,status FROM process_instance WHERE id=? FOR UPDATE",
            { rs, _ -> rs.getInt(1) to rs.getString(2) }, process).singleOrNull()
        if (row?.first != 2) throw TokenLedgerException("TOKEN_MODEL_UNSUPPORTED")
        if (!allowTerminal && row.second !in setOf("ACTIVE", "WAITING")) throw TokenLedgerException("PROCESS_NOT_ACTIVE")
    }
    private fun validate(destinations: List<TokenDestination>) {
        if (destinations.size > 1000 || destinations.any { !validTokenIdentifier(it.nodeId) || it.incomingFlowId?.let { f -> !validTokenIdentifier(f) } == true })
            throw TokenLedgerException("INVALID_DESTINATION")
    }
    private fun active(process: Long) {
        if (jdbc.queryForObject("SELECT status FROM process_instance WHERE id=?", String::class.java, process) !in setOf("ACTIVE", "WAITING"))
            throw TokenLedgerException("PROCESS_NOT_ACTIVE")
    }
    fun marking(process: Long): List<ExecutionToken> = jdbc.query(
        "SELECT id,node_id,incoming_flow_id,status FROM process_execution_token WHERE process_instance_id=? AND status IN ('ACTIVE','WAITING') ORDER BY created_at,id",
        { rs, _ -> ExecutionToken(rs.getObject("id", UUID::class.java), rs.getString("node_id"), rs.getString("incoming_flow_id"), rs.getString("status")) }, process)

    @Transactional
    fun initialize(process: Long, transition: UUID, destinations: List<TokenDestination>): TokenTransitionResult {
        lock(process, true); validate(destinations)
        val fingerprint = fingerprint(emptyList(), destinations, "INITIALIZE")
        if (exists(process, transition, fingerprint)) return TokenTransitionResult(false, outputs(process, transition))
        active(process)
        if (jdbc.queryForObject("SELECT count(*) FROM process_token_transition WHERE process_instance_id=?", Long::class.java, process) != 0L)
            throw TokenLedgerException("ALREADY_INITIALIZED")
        record(process, transition, fingerprint); insert(process, transition, destinations); return TokenTransitionResult(true, outputs(process, transition))
    }

    @Transactional
    fun advance(process: Long, transition: UUID, sources: List<UUID>, destinations: List<TokenDestination>, eventGatewayActivationId: UUID? = null): TokenTransitionResult {
        lock(process, true); validate(destinations)
        if (sources.isEmpty() || sources.size > 1000 || sources.toSet().size != sources.size) throw TokenLedgerException("INVALID_SOURCE")
        val fingerprint = fingerprint(sources, destinations, eventGatewayActivationId?.let { "EVENT_GATEWAY:$it" } ?: "ADVANCE")
        if (exists(process, transition, fingerprint)) return TokenTransitionResult(false, outputs(process, transition))
        active(process)
        sources.forEach { id ->
            if (jdbc.update("UPDATE process_execution_token SET status='CONSUMED' WHERE process_instance_id=? AND id=? AND status IN ('ACTIVE','WAITING')", process, id) != 1)
                throw TokenLedgerException("STALE_SOURCE")
        }
        record(process, transition, fingerprint)
        sources.forEach { jdbc.update("INSERT INTO process_token_transition_source(process_instance_id,transition_id,token_id) VALUES (?,?,?)", process, transition, it) }
        insert(process, transition, destinations, eventGatewayActivationId); return TokenTransitionResult(true, outputs(process, transition))
    }

    @Transactional
    fun fireJoin(process: Long, transition: UUID, join: String, flows: List<ExecutionFlow>, destinations: List<TokenDestination>): JoinFiring {
        lock(process, true); validate(destinations)
        if (!validTokenIdentifier(join) || flows.size > 10000 || flows.any { !validTokenIdentifier(it.id) || !validTokenIdentifier(it.source) || !validTokenIdentifier(it.target) } || flows.map { it.id }.toSet().size != flows.size)
            throw TokenLedgerException("INVALID_GRAPH")
        if (destinations.isEmpty() || destinations.map { it.incomingFlowId }.toSet().size != destinations.size || destinations.any { d -> flows.none { it.id == d.incomingFlowId && it.source == join && it.target == d.nodeId } })
            throw TokenLedgerException("INVALID_DESTINATION")
        val graphKey = flows.sortedBy { it.id }.flatMap { listOf(TokenDestination(it.id, it.source), TokenDestination(it.target, null)) }
        val request = fingerprint(emptyList(), listOf(TokenDestination(join, null)) + graphKey + destinations, "JOIN:${flows.size}")
        if (exists(process, transition, request)) return JoinFiring(true, true, outputs(process, transition))
        active(process)
        val sources = InclusiveMarking.consumable(join, flows, marking(process))
        if (sources.isEmpty()) return JoinFiring(false, false, emptyList())
        sources.forEach { id ->
            if (jdbc.update("UPDATE process_execution_token SET status='CONSUMED' WHERE process_instance_id=? AND id=? AND status IN ('ACTIVE','WAITING')", process, id) != 1)
                throw TokenLedgerException("STALE_SOURCE")
        }
        record(process, transition, request)
        sources.forEach { jdbc.update("INSERT INTO process_token_transition_source(process_instance_id,transition_id,token_id) VALUES (?,?,?)", process, transition, it) }
        insert(process, transition, destinations)
        return JoinFiring(true, false, outputs(process, transition))
    }

    private fun outputs(process: Long, transition: UUID): List<UUID> = jdbc.query(
        "SELECT id FROM process_execution_token WHERE process_instance_id=? AND birth_transition_id=? ORDER BY id",
        { rs, _ -> rs.getObject(1, UUID::class.java) }, process, transition)

    @Transactional
    fun cancel(process: Long) {
        lock(process, allowTerminal = true)
        jdbc.update("UPDATE process_execution_token SET status='CANCELLED' WHERE process_instance_id=? AND status IN ('ACTIVE','WAITING')", process)
    }
    private fun fingerprint(sources: List<UUID>, destinations: List<TokenDestination>, operation: String = "ADVANCE"): String {
        val value = buildString {
            append(operation).append('|').append(sources.size).append('|').append(destinations.size).append('|')
            append(sources.sorted().joinToString(",")); append('|')
            destinations.forEach { append(it.nodeId.length).append(':').append(it.nodeId); append(it.incomingFlowId?.length ?: -1).append(':').append(it.incomingFlowId ?: "") }
        }
        return MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
    private fun exists(process: Long, transition: UUID, fingerprint: String): Boolean {
        val owners = jdbc.query("SELECT process_instance_id,request_fingerprint FROM process_token_transition WHERE id=?", { rs, _ -> rs.getLong(1) to rs.getString(2) }, transition)
        if (owners.isNotEmpty() && owners.single().first != process) throw TokenLedgerException("TRANSITION_SCOPE_MISMATCH")
        if (owners.isNotEmpty() && owners.single().second != fingerprint) throw TokenLedgerException("TRANSITION_CONFLICT")
        return owners.isNotEmpty()
    }
    private fun record(process: Long, transition: UUID, fingerprint: String) {
        try { jdbc.update("INSERT INTO process_token_transition(id,process_instance_id,request_fingerprint) VALUES (?,?,?)", transition, process, fingerprint) }
        catch (_: org.springframework.dao.DuplicateKeyException) { throw TokenLedgerException("TRANSITION_CONFLICT") }
    }
    private fun insert(process: Long, transition: UUID, destinations: List<TokenDestination>, eventGatewayActivationId: UUID? = null) {
        destinations.forEach { d -> jdbc.update("INSERT INTO process_execution_token(id,process_instance_id,node_id,incoming_flow_id,birth_transition_id,status,event_gateway_activation_id) VALUES (?,?,?,?,?,'ACTIVE',?)", UUID.randomUUID(), process, d.nodeId, d.incomingFlowId, transition, eventGatewayActivationId) }
    }
}
