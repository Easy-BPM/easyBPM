package com.easy.bpm.service.process.tokens

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import com.fasterxml.jackson.databind.ObjectMapper

data class DispatchLease(val id: UUID, val processId: Long, val workId: UUID, val attempt: Int, val leaseId: UUID)
data class ReevaluationPass(val generation: Long, val cursor: String?)
data class JoinScan(val generation: Long, val remaining: List<String>)

/** Durable dispatch, retry and reevaluation records for gated model-2 execution. */
@Service
class OccurrenceWorkStore(private val jdbc: JdbcTemplate, private val mapper: ObjectMapper = ObjectMapper()) {
    private fun lock(process: Long, active: Boolean = true) {
        val value = jdbc.query("SELECT execution_model_version,status FROM process_instance WHERE id=? FOR UPDATE",
            { rs, _ -> rs.getInt(1) to rs.getString(2) }, process).singleOrNull()
        if (value?.first != 2) throw TokenLedgerException("TOKEN_MODEL_UNSUPPORTED")
        if (active && value.second !in setOf("ACTIVE", "WAITING")) throw TokenLedgerException("PROCESS_NOT_ACTIVE")
    }

    /** Caller may compose this with ledger advancement in one surrounding transaction. */
    @Transactional
    fun schedule(process: Long, token: UUID, operation: UUID, kind: String): UUID {
        lock(process)
        if (kind !in setOf("EXECUTE", "EXTERNAL", "CHILD_RETURN")) throw TokenLedgerException("INVALID_WORK_KIND")
        val live = jdbc.queryForObject("SELECT count(*) FROM process_execution_token WHERE process_instance_id=? AND id=? AND status IN ('ACTIVE','WAITING')", Long::class.java, process, token)
        if (live != 1L) throw TokenLedgerException("STALE_SOURCE")
        jdbc.update("INSERT INTO process_execution_work(id,process_instance_id,execution_token_id,kind) VALUES (?,?,?,?) ON CONFLICT DO NOTHING", operation, process, token, kind)
        val matching = jdbc.queryForObject("SELECT count(*) FROM process_execution_work WHERE id=? AND process_instance_id=? AND execution_token_id=? AND kind=?", Long::class.java, operation, process, token, kind)
        if (matching != 1L) throw TokenLedgerException("WORK_CONFLICT")
        val attempt = jdbc.queryForObject("SELECT attempt FROM process_execution_work WHERE process_instance_id=? AND id=?", Int::class.java, process, operation)!!
        jdbc.update("INSERT INTO process_execution_outbox(id,process_instance_id,work_id,attempt) VALUES (?,?,?,?) ON CONFLICT(work_id,attempt) DO NOTHING", UUID.randomUUID(), process, operation, attempt)
        return operation
    }

    /** Unlocked IDs are hints only; every lease is revalidated after the process lock. */
    fun dueDispatches(limit: Int = 100): List<Pair<UUID, Long>> {
        require(limit in 1..1000)
        return jdbc.query("SELECT o.id,o.process_instance_id FROM process_execution_outbox o JOIN process_execution_work w ON w.id=o.work_id AND w.attempt=o.attempt WHERE w.state='PENDING' AND o.available_at<=clock_timestamp() AND (o.state='PENDING' OR (o.state='LEASED' AND o.lease_until<=clock_timestamp())) ORDER BY o.available_at,o.id LIMIT ?",
            { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getLong(2) }, limit)
    }

    @Transactional
    fun lease(process: Long, id: UUID): DispatchLease? {
        lock(process)
        val lease = UUID.randomUUID()
        return jdbc.query("""UPDATE process_execution_outbox o SET state='LEASED',lease_id=?,lease_until=clock_timestamp()+INTERVAL '30 seconds'
            WHERE o.id=? AND o.process_instance_id=? AND o.available_at<=clock_timestamp()
            AND (o.state='PENDING' OR (o.state='LEASED' AND o.lease_until<=clock_timestamp()))
            AND EXISTS(SELECT 1 FROM process_execution_work w JOIN process_execution_token t ON t.id=w.execution_token_id
              WHERE w.id=o.work_id AND w.attempt=o.attempt AND w.state='PENDING' AND t.status IN ('ACTIVE','WAITING'))
            RETURNING o.work_id,o.attempt""", { rs, _ -> DispatchLease(id, process, rs.getObject(1, UUID::class.java), rs.getInt(2), lease) }, lease, id, process).singleOrNull()
    }

    /** Call only after publication; a crash before this update intentionally allows redelivery. */
    @Transactional
    fun acknowledge(value: DispatchLease): Boolean {
        lock(value.processId, false)
        return jdbc.update("UPDATE process_execution_outbox SET state='SENT',available_at=clock_timestamp()+INTERVAL '30 seconds',lease_id=NULL,lease_until=NULL WHERE id=? AND process_instance_id=? AND work_id=? AND attempt=? AND state='LEASED' AND lease_id=?", value.id, value.processId, value.workId, value.attempt, value.leaseId) == 1
    }

    fun unappliedProcesses(limit: Int = 100): List<Long> {
        require(limit in 1..1000)
        return jdbc.query("""SELECT DISTINCT o.process_instance_id FROM process_execution_outbox o
            JOIN process_execution_work w ON w.id=o.work_id
            WHERE o.state='SENT' AND o.available_at<=clock_timestamp() AND w.attempt=o.attempt AND w.state='PENDING' AND w.entered_at IS NULL
            ORDER BY o.process_instance_id LIMIT ?""", { rs, _ -> rs.getLong(1) }, limit)
    }

    /** A broker hint can be lost after publication; pending application remains recoverable. */
    @Transactional
    fun recoverUnapplied(process: Long): Int {
        lock(process)
        return jdbc.update("""UPDATE process_execution_outbox o SET state='PENDING'
            WHERE o.process_instance_id=? AND o.state='SENT' AND o.available_at<=clock_timestamp()
            AND EXISTS(SELECT 1 FROM process_execution_work w JOIN process_execution_token t ON t.id=w.execution_token_id
              WHERE w.id=o.work_id AND w.attempt=o.attempt AND w.state='PENDING' AND w.entered_at IS NULL AND t.status IN ('ACTIVE','WAITING'))""", process)
    }

    /** Called only in the same transaction that durably creates the task/wait/invocation. */
    @Transactional
    fun materialized(process: Long, operation: UUID): Boolean {
        lock(process)
        return jdbc.update("""UPDATE process_execution_work w SET entered_at=clock_timestamp()
            WHERE w.process_instance_id=? AND w.id=? AND w.kind='EXECUTE' AND w.state='PENDING' AND w.entered_at IS NULL
            AND EXISTS(SELECT 1 FROM process_execution_token t WHERE t.id=w.execution_token_id AND t.status IN ('ACTIVE','WAITING'))""", process, operation) == 1
    }

    /** Requeues one failed model-2 occurrence as a new fenced execution attempt. */
    @Transactional
    fun retryFailed(process: Long, token: UUID, operation: UUID): Int {
        lock(process, active = false)
        val instanceStatus = jdbc.queryForObject("SELECT status FROM process_instance WHERE id=?", String::class.java, process)
        if (instanceStatus != "FAILED") throw TokenLedgerException("PROCESS_NOT_FAILED")
        if (jdbc.queryForObject("SELECT count(*) FROM process_execution_token WHERE process_instance_id=? AND id=? AND status IN ('ACTIVE','WAITING')", Long::class.java, process, token) != 1L)
            throw TokenLedgerException("STALE_SOURCE")
        val changed = jdbc.update("""UPDATE process_execution_work SET state='PENDING',attempt=attempt+1,entered_at=NULL,
            fence=NULL,lease_until=NULL,result='{}'::jsonb
            WHERE process_instance_id=? AND id=? AND execution_token_id=? AND kind='EXECUTE' AND state='FAILED'""", process, operation, token)
        if (changed != 1) throw TokenLedgerException("WORK_NOT_FAILED")
        val attempt = jdbc.queryForObject("SELECT attempt FROM process_execution_work WHERE process_instance_id=? AND id=?", Int::class.java, process, operation)!!
        jdbc.update("INSERT INTO process_execution_outbox(id,process_instance_id,work_id,attempt) VALUES (?,?,?,?)", UUID.randomUUID(), process, operation, attempt)
        return attempt
    }

    @Transactional
    fun markingChanged(process: Long) {
        lock(process, false)
        jdbc.update("""INSERT INTO process_join_reevaluation(process_instance_id) VALUES (?)
            ON CONFLICT(process_instance_id) DO UPDATE SET generation=process_join_reevaluation.generation+1,
            scan_generation=NULL,scan_remaining=NULL,available_at=clock_timestamp()""", process)
    }

    @Transactional
    fun pendingPass(process: Long): ReevaluationPass? {
        lock(process)
        return jdbc.query("SELECT generation,cursor_node_id FROM process_join_reevaluation WHERE process_instance_id=? AND generation>completed_generation", { rs, _ -> ReevaluationPass(rs.getLong(1), rs.getString(2)) }, process).singleOrNull()
    }

    @Transactional
    fun prepareScan(process: Long, candidates: List<String>): JoinScan? {
        lock(process)
        if (candidates.size > 10000 || candidates.toSet().size != candidates.size || candidates.any { !validTokenIdentifier(it) }) throw TokenLedgerException("INVALID_GRAPH")
        val row = jdbc.query("SELECT generation,completed_generation,cursor_node_id,scan_generation,scan_remaining::text FROM process_join_reevaluation WHERE process_instance_id=?", { rs, _ ->
            listOf(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getObject(4), rs.getString(5))
        }, process).singleOrNull() ?: return null
        val generation = row[0] as Long
        if (generation == row[1]) return null
        if ((row[3] as? Number)?.toLong() == generation && row[4] != null) return JoinScan(generation, mapper.readTree(row[4] as String).map { it.asText() })
        val cursor = row[2] as? String
        val ordered = candidates.sorted().let { sorted -> if (cursor == null) sorted else sorted.filter { it > cursor } + sorted.filter { it <= cursor } }
        jdbc.update("UPDATE process_join_reevaluation SET scan_generation=?,scan_remaining=CAST(? AS jsonb) WHERE process_instance_id=?", generation, mapper.writeValueAsString(ordered), process)
        return JoinScan(generation, ordered)
    }

    /** Keep rotation fairness after a firing, while invalidating proof of quiescence. */
    @Transactional
    fun scanned(process: Long, scan: JoinScan, node: String?): Boolean {
        lock(process)
        if (scan.remaining.firstOrNull() != node || (node != null && !validTokenIdentifier(node))) throw TokenLedgerException("INVALID_SCAN")
        if (node != null) jdbc.update("UPDATE process_join_reevaluation SET cursor_node_id=? WHERE process_instance_id=?", node, process)
        val remaining = scan.remaining.drop(1)
        return if (remaining.isEmpty()) jdbc.update("UPDATE process_join_reevaluation SET completed_generation=?,scan_generation=NULL,scan_remaining=NULL WHERE process_instance_id=? AND generation=?", scan.generation, process, scan.generation) == 1
        else jdbc.update("UPDATE process_join_reevaluation SET scan_remaining=CAST(? AS jsonb) WHERE process_instance_id=? AND generation=? AND scan_generation=?", mapper.writeValueAsString(remaining), process, scan.generation, scan.generation) == 1
    }

    /** Compare generation prevents an older scan from acknowledging a newer marking. */
    @Transactional
    fun checkpoint(process: Long, pass: ReevaluationPass, nextCursor: String?): Boolean {
        lock(process)
        if (nextCursor != null && !validTokenIdentifier(nextCursor)) throw TokenLedgerException("INVALID_GRAPH")
        return if (nextCursor == null) jdbc.update("UPDATE process_join_reevaluation SET completed_generation=?,cursor_node_id=NULL WHERE process_instance_id=? AND generation=?", pass.generation, process, pass.generation) == 1
        else jdbc.update("UPDATE process_join_reevaluation SET cursor_node_id=? WHERE process_instance_id=? AND generation=?", nextCursor, process, pass.generation) == 1
    }

    @Transactional
    fun cancel(process: Long) {
        lock(process, false)
        jdbc.update("UPDATE process_execution_work SET state='CANCELLED',fence=NULL,lease_until=NULL WHERE process_instance_id=? AND state IN ('PENDING','RUNNING')", process)
        jdbc.update("UPDATE process_execution_outbox SET state='CANCELLED',lease_id=NULL,lease_until=NULL WHERE process_instance_id=? AND state IN ('PENDING','LEASED')", process)
        jdbc.update("UPDATE process_join_reevaluation SET completed_generation=generation,scan_generation=NULL,scan_remaining=NULL WHERE process_instance_id=?", process)
    }
}
