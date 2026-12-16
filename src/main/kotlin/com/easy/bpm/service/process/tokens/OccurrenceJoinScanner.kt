package com.easy.bpm.service.process.tokens

import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.util.BpmnXmlCodec
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** One bounded transaction; pending generations persist until a complete unchanged pass. */
@Service
class OccurrenceJoinScanner(
    private val instances: ProcessInstanceRepository,
    private val mapper: ObjectMapper,
    private val work: OccurrenceWorkStore,
    private val coordinator: OccurrenceRoutingCoordinator,
    private val ledger: ExecutionTokenLedger,
    private val jdbc: JdbcTemplate
) {
    @Transactional
    fun scan(process: Long, budget: Int = 16): Int {
        require(budget in 1..100)
        val instance = instances.findByIdForUpdate(process) ?: throw TokenLedgerException("PROCESS_NOT_FOUND")
        if (instance.executionModelVersion != 2) throw TokenLedgerException("TOKEN_MODEL_UNSUPPORTED")
        if (instance.status.name !in setOf("ACTIVE", "WAITING")) return 0
        val definition = BpmnXmlCodec.parseDefinition(instance.processDefinition.definitionJson, mapper)
        val flows = definition.path("flows").toList()
        val candidates = definition.path("nodes").filter { node ->
            val id = node.path("id").asText()
            node.path("type").asText() in setOf("InclusiveGateway", "ParallelGateway") &&
                flows.count { (it.get("target") ?: it.get("to"))?.asText() == id } > 1
        }.map { it.path("id").asText() }
        var checked = 0
        while (checked < budget) {
            val pass = work.prepareScan(process, candidates) ?: break
            val node = pass.remaining.firstOrNull()
            if (node == null) { work.scanned(process, pass, null); break }
            // The globally smallest UUID is also the selected representative of its incoming flow.
            val arrival = ledger.marking(process).filter { it.nodeId == node }.minByOrNull { it.id.toString() }
            if (arrival != null) {
                val operation = jdbc.query("SELECT id FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=? AND kind='EXECUTE' AND state IN ('PENDING','RUNNING')", { rs, _ -> rs.getObject(1, UUID::class.java) }, process, arrival.id).singleOrNull()
                    ?: throw TokenLedgerException("WORK_NOT_FOUND")
                coordinator.advance(process, arrival.id, operation)
            }
            work.scanned(process, pass, node)
            checked++
        }
        return checked
    }
}
