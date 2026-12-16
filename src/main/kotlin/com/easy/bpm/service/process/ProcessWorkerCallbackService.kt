package com.easy.bpm.service.process

import com.easy.bpm.model.incident.IncidentSource
import com.easy.bpm.service.metrics.MetricsService
import com.easy.bpm.service.process.handler.ProcessWorkerCallbackHandler
import com.easy.bpm.service.process.handler.WorkerCallbackResult
import jakarta.transaction.Transactional
import org.springframework.stereotype.Component
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.service.process.tokens.OccurrenceFailureService
import com.easy.bpm.service.process.tokens.OccurrenceRoutingCoordinator
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.util.BpmnXmlCodec
import com.easy.bpm.service.process.ProcessVariableManager

@Component
class ProcessWorkerCallbackService(
    private val metricsService: MetricsService,
    private val navigator: ProcessNavigator,
    private val executionEngine: ProcessExecutionEngine,
    private val workerCallbackHandler: ProcessWorkerCallbackHandler,
    private val instances: ProcessInstanceRepository,
    private val jdbc: JdbcTemplate,
    private val routing: OccurrenceRoutingCoordinator,
    private val failures: OccurrenceFailureService,
    private val objectMapper: ObjectMapper,
    private val outputMapper: ServiceTaskOutputMapper,
    private val variableManager: ProcessVariableManager
) {
    @Transactional
    fun handleServiceTaskCompleted(processInstanceId: Long, nodeId: String, outputs: Map<String, String>) {
        val result = workerCallbackHandler.handleCompleted(processInstanceId, nodeId, outputs) ?: return
        continueFromWorkerCallback(result, nodeId)
    }

    @Transactional
    fun handleServiceTaskFailed(
        processInstanceId: Long,
        nodeId: String,
        errorMessage: String? = null,
        incidentSource: IncidentSource = IncidentSource.WORKER,
        externalReferenceId: String? = null
    ) {
        val result = workerCallbackHandler.handleFailed(
            processInstanceId = processInstanceId,
            nodeId = nodeId,
            errorMessage = errorMessage ?: "Service task failed",
            incidentSource = incidentSource,
            externalReferenceId = externalReferenceId
        ) ?: return
        continueFromWorkerCallback(result, nodeId)
    }

    /** Applies a fenced worker result to the exact model-2 execution occurrence. */
    @Transactional
    fun handleOccurrenceResult(
        processInstanceId: Long,
        nodeId: String,
        token: UUID,
        operation: UUID,
        attempt: Int,
        fence: UUID,
        outputs: Map<String, String>?,
        failureCode: String?
    ) {
        val instance = instances.findByIdForUpdate(processInstanceId) ?: return
        if (instance.executionModelVersion != 2) return
        val record = jdbc.query("""SELECT w.state,w.attempt,w.fence,t.node_id,t.status,w.result::text
            FROM process_execution_work w JOIN process_execution_token t ON t.id=w.execution_token_id
            WHERE w.process_instance_id=? AND w.id=? AND w.execution_token_id=? FOR UPDATE OF w""", { rs, _ ->
            listOf(rs.getString(1), rs.getInt(2), rs.getObject(3, UUID::class.java), rs.getString(4), rs.getString(5), rs.getString(6))
        }, processInstanceId, operation, token).singleOrNull() ?: return
        if (record[1] != attempt || record[3] != nodeId) return
        val prior = record[5] as? String
        val stored = prior?.let { objectMapper.readTree(it) }
        val storedFence = stored?.path("fence")?.asText()?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val storedToken = stored?.path("token")?.asText()?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val storedAttempt = stored?.path("attempt")?.asInt()

        if (record[0] == "SUCCEEDED") {
            if (storedFence != fence || storedToken != token || storedAttempt != attempt) return
            val completedResult = stored ?: return
            val storedOutputs = objectMapper.convertValue(completedResult.path("outputs"), object : com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() {})
            if (failureCode != null || outputs != storedOutputs) return
            routing.complete(processInstanceId, token, operation) { _, _ -> }
            return
        }
        if (record[0] != "RUNNING" || record[2] != fence || storedFence?.let { it != fence } == true || storedToken?.let { it != token } == true || storedAttempt?.let { it != attempt } == true) return
        if (record[4] !in setOf("ACTIVE", "WAITING") || instance.status !in setOf(ProcessStatus.ACTIVE, ProcessStatus.WAITING)) return

        if (failureCode != null) {
            val safeCode = failureCode.takeIf { it.matches(Regex("[A-Z][A-Z0-9_]{0,63}")) } ?: "EXTERNAL_OUTCOME_UNKNOWN"
            val definition = BpmnXmlCodec.parseDefinition(instance.processDefinition.definitionJson, objectMapper)
            val node = definition.path("nodes").singleOrNull { it.path("id").asText() == nodeId } ?: return
            val boundary = navigator.findAttachedErrorBoundary(node, definition)
            if (boundary == null) {
                failures.fail(processInstanceId, token, operation, safeCode, IncidentSource.WORKER)
            } else {
                val errorName = boundary.path("config").path("exceptionVariable").asText().trim()
                if (errorName.isNotEmpty()) variableManager.assignProcessVariables(instance.id, mapOf(errorName to "External worker outcome is unknown"))
                routing.errorBoundary(processInstanceId, token, operation, boundary.path("id").asText())
            }
            return
        }

        val resultOutputs = outputs ?: return
        if (storedFence == null) {
            val durable = jdbc.update("""UPDATE process_execution_work SET result=CAST(? AS jsonb)
                WHERE process_instance_id=? AND id=? AND execution_token_id=? AND attempt=? AND fence=? AND state='RUNNING' AND result IS NULL""",
                objectMapper.writeValueAsString(mapOf("outputs" to resultOutputs, "fence" to fence.toString(), "token" to token.toString(), "attempt" to attempt)),
                processInstanceId, operation, token, attempt, fence)
            if (durable != 1) return
        } else {
            val oldOutputs = objectMapper.convertValue(stored?.path("outputs"), object : com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() {})
            if (oldOutputs != resultOutputs) return
        }
        val definition = BpmnXmlCodec.parseDefinition(instance.processDefinition.definitionJson, objectMapper)
        val node = definition.path("nodes").singleOrNull { it.path("id").asText() == nodeId } ?: return
        val result = routing.complete(processInstanceId, token, operation) { process, _ -> applyExternalOutputs(process, node, resultOutputs) }
        if (!result.fired) return
        metricsService.recordServiceTaskExecution(0, success = true)
    }

    private fun applyExternalOutputs(process: com.easy.bpm.model.process.ProcessInstance, node: com.fasterxml.jackson.databind.JsonNode, outputs: Map<String, String>) {
        when (node.path("type").asText()) {
            "APITask", "ServiceTask" -> outputMapper.applyOutputMappings(process, node, outputs)
            "AiTask", "CodeTask" -> outputs.forEach { (name, raw) -> variableManager.assignProcessVariables(process.id, mapOf(name to parseWorkerValue(raw))) }
            "AgentProcessCall" -> {
                val payload = objectMapper.readTree(outputs["__agentPayload"] ?: throw IllegalArgumentException("Agent task output is missing"))
                variableManager.assignProcessVariables(process.id, mapOf(
                    "${node.path("id").asText()}_agentExecutionId" to payload.path("executionId"),
                    "${node.path("id").asText()}_agentDecision" to payload.path("decision")
                ))
                val config = node.path("config")
                config.path("outputs").forEach { mapping ->
                    val target = mapping.path("targetVariable").asText().ifBlank { mapping.path("value").asText() }
                    val source = mapping.path("sourceValue").asText().ifBlank { mapping.path("sourceName").asText() }
                    if (target.isNotBlank() && source.isNotBlank()) variableManager.assignProcessVariables(process.id, mapOf(target to variableManager.extractValueByPath(payload, source)))
                }
            }
            else -> throw IllegalArgumentException("Unsupported occurrence worker node type")
        }
    }

    private fun parseWorkerValue(raw: String): com.fasterxml.jackson.databind.JsonNode = try { objectMapper.readTree(raw) ?: objectMapper.nullNode() }
        catch (_: Exception) { objectMapper.nodeFactory.textNode(raw) }

    fun markServiceTaskTimedOut(
        processInstanceId: Long,
        nodeId: String,
        errorMessage: String,
        externalReferenceId: String? = null
    ) {
        handleServiceTaskFailed(
            processInstanceId = processInstanceId,
            nodeId = nodeId,
            errorMessage = errorMessage,
            incidentSource = IncidentSource.WORKER,
            externalReferenceId = externalReferenceId
        )
    }

    private fun continueFromWorkerCallback(result: WorkerCallbackResult, nodeId: String) {
        if (result.shouldContinue) {
            navigator.advanceProcess(result.instance, result.nextNodes, result.definition, nodeId)
            executionEngine.executeNodes(result.nextNodes, result.instance, result.definition)
        }

        val duration = System.currentTimeMillis() - result.startTime
        metricsService.recordServiceTaskExecution(duration, success = result.success)
    }
}
