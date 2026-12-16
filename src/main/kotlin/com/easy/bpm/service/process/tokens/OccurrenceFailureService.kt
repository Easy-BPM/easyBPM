package com.easy.bpm.service.process.tokens

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.model.incident.IncidentSource
import com.easy.bpm.model.process.ProcessInstanceEventType
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.repository.task.TaskRepository
import com.easy.bpm.service.process.ProcessInstanceTimelineService
import com.easy.bpm.service.variable.HistoricVariableArchiver
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Fixed diagnostics and occurrence/attempt dedup commit with the failed runtime state. */
@Service
class OccurrenceFailureService(
    private val instances: ProcessInstanceRepository,
    private val work: OccurrenceWorkStore,
    private val timeline: ProcessInstanceTimelineService,
    private val jdbc: JdbcTemplate,
    private val ledger: ExecutionTokenLedger,
    private val notifications: OccurrenceNotifications,
    private val tasks: TaskRepository,
    private val historicVariables: HistoricVariableArchiver
) {
    @Transactional
    fun fail(process: Long, token: UUID, operation: UUID, code: String, source: IncidentSource): Long {
        if (!code.matches(Regex("[A-Z][A-Z0-9_]{0,63}"))) throw TokenLedgerException("INVALID_FAILURE_CODE")
        val instance = instances.findByIdForUpdate(process) ?: throw TokenLedgerException("PROCESS_NOT_FOUND")
        if (instance.executionModelVersion != 2) throw TokenLedgerException("TOKEN_MODEL_UNSUPPORTED")
        val record = jdbc.query("""SELECT w.attempt,w.state,t.node_id,t.status FROM process_execution_work w JOIN process_execution_token t ON t.id=w.execution_token_id
            WHERE w.process_instance_id=? AND w.execution_token_id=? AND w.id=?""", { rs, _ -> listOf(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4)) }, process, token, operation).singleOrNull() ?: throw TokenLedgerException("WORK_NOT_FOUND")
        val reference = "work:$operation:attempt:${record[0]}"
        val existing = jdbc.query("SELECT id,message,source FROM incident WHERE process_instance_id=? AND execution_token_id=? AND external_reference_id=?", { rs, _ -> Triple(rs.getLong(1), rs.getString(2), rs.getString(3)) }, process, token, reference).singleOrNull()
        if (existing != null) {
            if (existing.second != code || existing.third != source.name) throw TokenLedgerException("FAILURE_CONFLICT")
            return existing.first
        }
        if (instance.status !in setOf(ProcessStatus.ACTIVE, ProcessStatus.WAITING) || record[1] !in setOf("PENDING", "RUNNING", "FAILED") || record[3] !in setOf("ACTIVE", "WAITING")) throw TokenLedgerException("STALE_SOURCE")
        val node = record[2] as String
        jdbc.update("UPDATE process_execution_work SET state='FAILED',fence=NULL,lease_until=NULL,result=coalesce(result,'{}'::jsonb)||jsonb_build_object('failureCode',CAST(? AS text)) WHERE process_instance_id=? AND id=?", code, process, operation)
        val pendingTasks = tasks.findByProcessInstanceId(process).filter { it.executionTokenId == token && it.status == com.easy.bpm.enum.TaskStatus.PENDING }
        pendingTasks.forEach { task -> historicVariables.archiveTaskVariables(task); tasks.delete(task) }
        jdbc.update("UPDATE message_subscription SET status='FAILED' WHERE process_instance_id=? AND execution_token_id=? AND status IN ('AWAITING','RECEIVED')", process, token)
        // Pause the process without discarding sibling occurrences. An authorized retry
        // can requeue only the failed operation while preserving join arrivals and waits.
        jdbc.update("UPDATE process_execution_outbox SET state='CANCELLED',lease_id=NULL,lease_until=NULL WHERE process_instance_id=? AND work_id=? AND attempt=? AND state IN ('PENDING','LEASED')", process, operation, record[0])
        notifications.cancel(process, token)
        instance.status = ProcessStatus.FAILED
        instance.currentNode = ledger.marking(process).map { it.nodeId }.distinct()
        instance.errorNodeId = node
        instance.errorMessage = code
        instances.save(instance)
        val incident = jdbc.queryForObject("INSERT INTO incident(process_instance_id,node_id,source,message,execution_token_id,external_reference_id) VALUES (?,?,?,?,?,?) RETURNING id", Long::class.java, process, node, source.name, code, token, reference)!!
        jdbc.update("INSERT INTO incident_event(incident_id,event_type,message) VALUES (?,'CREATED',?)", incident, code)
        timeline.recordOccurrence(process, node, ProcessInstanceEventType.INCIDENT_CREATED, code, token, operation)
        timeline.recordOccurrence(process, node, ProcessInstanceEventType.PROCESS_FAILED, code, token, operation)
        work.markingChanged(process)
        return incident
    }
}
