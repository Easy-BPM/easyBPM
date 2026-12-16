package com.easy.bpm.service.process.tokens

import com.easy.bpm.enum.NodeType
import com.easy.bpm.model.incident.IncidentSource
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.service.process.ProcessVariableManager
import com.easy.bpm.util.BpmnXmlCodec
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Handles deterministic entry failures only after the failed entry transaction rolled back. */
@Service
class OccurrenceEntryFailureRouter(
    private val instances: ProcessInstanceRepository,
    private val mapper: ObjectMapper,
    private val variables: ProcessVariableManager,
    private val routing: OccurrenceRoutingCoordinator,
    private val failures: OccurrenceFailureService,
    private val jdbc: JdbcTemplate
) {
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun handle(process: Long, operation: UUID, error: Exception): Boolean {
        val code = safeCode(error) ?: return false
        val instance = instances.findByIdForUpdate(process) ?: return false
        if (instance.executionModelVersion != 2 || instance.status.name !in setOf("ACTIVE", "WAITING")) return false
        val token = jdbc.query("SELECT execution_token_id FROM process_execution_work WHERE process_instance_id=? AND id=? AND kind='EXECUTE' AND state='PENDING' AND entered_at IS NULL", { rs, _ -> rs.getObject(1, UUID::class.java) }, process, operation).singleOrNull() ?: return false
        val definition = BpmnXmlCodec.parseDefinition(instance.processDefinition.definitionJson, mapper)
        val node = definition.path("nodes").singleOrNull { it.path("id").asText() == jdbc.queryForObject("SELECT node_id FROM process_execution_token WHERE process_instance_id=? AND id=?", String::class.java, process, token) } ?: return false
        val type = runCatching { NodeType.fromString(node.path("type").asText()) }.getOrNull()
        val boundary = definition.path("nodes").firstOrNull {
            it.path("type").asText() == "ErrorBoundaryEvent" &&
                (it.path("attachedTo").asText().takeIf(String::isNotBlank)
                    ?: it.path("config").path("attachedTo").asText()) == node.path("id").asText()
        }
        if (boundary != null) {
            val variable = boundary.path("config").path("exceptionVariable").asText()
            if (variable.isNotBlank()) variables.assignProcessVariables(process, mapOf(variable to code))
            return routing.errorBoundary(process, token, operation, boundary.path("id").asText()).fired
        }
        val source = when (type) {
            NodeType.AiTask -> IncidentSource.AI_TASK
            NodeType.CodeTask -> IncidentSource.CODE_TASK
            else -> IncidentSource.PROCESS_ENGINE
        }
        failures.fail(process, token, operation, code, source)
        return true
    }

    private fun safeCode(error: Exception): String? = when (error) {
        is IllegalArgumentException -> "NODE_CONFIGURATION_FAILED"
        is TokenLedgerException -> error.code.takeIf { it in setOf("INVALID_GRAPH", "INVALID_ARRIVAL", "INVALID_DESTINATION", "CONDITION_FAILED", "NO_ROUTE", "INVALID_BOUNDARY", "INVALID_TASK_CONTINUATION", "INVALID_MESSAGE_CONTINUATION") }
        else -> null
    }
}
