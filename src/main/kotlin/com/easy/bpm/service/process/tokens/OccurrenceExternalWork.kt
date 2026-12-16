package com.easy.bpm.service.process.tokens

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.messaging.AmqpConfig
import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.repository.variable.ProcessVariableRepository
import com.easy.bpm.service.process.ApiTaskRequestResolver
import com.easy.bpm.service.process.ProcessVariableManager
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import org.springframework.scheduling.annotation.Scheduled
import com.easy.bpm.model.incident.IncidentSource

/** Occurrence-scoped API/service worker dispatch. The process lock is held only while claiming durable work. */
@Service
class OccurrenceExternalWork(
    private val jdbc: JdbcTemplate,
    private val variables: ProcessVariableRepository,
    private val mapper: ObjectMapper,
    private val rabbitProvider: ObjectProvider<RabbitTemplate>,
    private val extensionEntry: com.easy.bpm.extensions.runtime.ExtensionEntryService? = null,
    private val failures: OccurrenceFailureService,
    private val routing: OccurrenceRoutingCoordinator,
    private val variableManager: ProcessVariableManager
) {
    @Transactional
    fun enter(instance: ProcessInstance, node: JsonNode, token: UUID, operation: UUID): Boolean {
        if (instance.executionModelVersion != 2 || instance.status !in setOf(ProcessStatus.ACTIVE, ProcessStatus.WAITING))
            throw TokenLedgerException("TOKEN_MODEL_UNSUPPORTED")
        val type = node.path("type").asText()
        if (type !in setOf("APITask", "ServiceTask", "AiTask", "CodeTask", "AgentProcessCall")) throw TokenLedgerException("OCCURRENCE_ADAPTER_NOT_READY")
        val process = instance.id
        val owner = jdbc.query("SELECT process_instance_id,node_id,status FROM process_execution_token WHERE id=?", { rs, _ -> Triple(rs.getLong(1), rs.getString(2), rs.getString(3)) }, token).singleOrNull()
            ?: throw TokenLedgerException("STALE_SOURCE")
        if (owner.first != process || owner.second != node.path("id").asText() || owner.third !in setOf("ACTIVE", "WAITING")) throw TokenLedgerException("STALE_SOURCE")

        if (node.path("config").has("extensionInvocation")) {
            requireNotNull(extensionEntry) { "Extension runtime is unavailable" }.enter(instance, node, token, operation)
            return true
        }

        if (type == "ServiceTask" && node.path("config").path("variables").isArray) {
            val variablesJson = node.path("config").path("variables")
            val result = routing.complete(process, token, operation) { current, _ ->
                variablesJson.forEach { value ->
                    val name = value.path("name").asText().takeIf { it.isNotBlank() } ?: throw TokenLedgerException("INVALID_CONFIGURATION")
                    val data = when (value.path("source").asText("static")) {
                        "static" -> variableManager.parseStaticValue(value.get("value"))
                        "variable" -> {
                            val source = value.path("value").asText()
                            variables.findByProcessInstanceIdAndName(current.id, source)?.value ?: throw TokenLedgerException("INVALID_CONFIGURATION")
                        }
                        else -> throw TokenLedgerException("INVALID_CONFIGURATION")
                    }
                    variableManager.upsertProcessVariable(current.id, name, data)
                }
            }
            if (!result.fired) throw TokenLedgerException("STALE_SOURCE")
            return true
        }

        val processVariables = variables.findByProcessInstanceId(process).associate { it.name to it.value }
        val workType = when (type) { "APITask", "ServiceTask" -> "HTTP"; "AiTask" -> "AI"; "CodeTask" -> "CODE"; else -> "AGENT" }
        val snapshot = if (workType == "HTTP") {
            val config = (if (type == "APITask") node.get("properties") ?: node.get("service") else node.get("config"))
                ?: throw TokenLedgerException("INVALID_CONFIGURATION")
            mapper.createObjectNode().apply {
                put("workType", workType)
                set<JsonNode>("properties", ApiTaskRequestResolver.resolve(config, processVariables))
            }
        } else {
            mapper.createObjectNode().apply {
                put("workType", workType)
                set<JsonNode>("node", node)
                set<JsonNode>("variables", mapper.valueToTree(processVariables))
            }
        }
        val existing = jdbc.query("SELECT state,attempt,fence,input_snapshot::text FROM process_execution_work WHERE process_instance_id=? AND id=? AND execution_token_id=? AND kind='EXECUTE' FOR UPDATE", { rs, _ -> listOf(rs.getString(1), rs.getInt(2), rs.getObject(3, UUID::class.java), rs.getString(4)) }, process, operation, token).singleOrNull()
            ?: throw TokenLedgerException("WORK_NOT_FOUND")
        val attempt: Int
        val fence: UUID
        val payloadProperties: JsonNode
        if (existing[0] == "PENDING") {
            attempt = existing[1] as Int
            fence = UUID.randomUUID()
            payloadProperties = snapshot
            val changed = jdbc.update("""UPDATE process_execution_work SET state='RUNNING',fence=?,lease_until=clock_timestamp()+INTERVAL '2 minutes',input_snapshot=CAST(? AS jsonb),entered_at=coalesce(entered_at,clock_timestamp())
                WHERE process_instance_id=? AND id=? AND execution_token_id=? AND kind='EXECUTE' AND state='PENDING' AND attempt=?""", fence, mapper.writeValueAsString(snapshot), process, operation, token, attempt)
            if (changed != 1) return false
        } else if (existing[0] == "RUNNING" && existing[2] is UUID) {
            attempt = existing[1] as Int
            fence = existing[2] as UUID
            payloadProperties = mapper.readTree(existing[3] as String)
        } else return false

        val common = mapOf(
            "processInstanceId" to process,
            "nodeId" to node.path("id").asText(),
            "executionTokenId" to token.toString(),
            "operationId" to operation.toString(),
            "attempt" to attempt,
            "fence" to fence.toString()
        )
        val payload = when (payloadProperties.path("workType").asText()) {
            "HTTP" -> common + ("properties" to mapper.convertValue(payloadProperties.path("properties"), Map::class.java)) + ("workType" to "HTTP")
            else -> common + ("workType" to payloadProperties.path("workType").asText()) + ("node" to mapper.convertValue(payloadProperties.path("node"), Map::class.java)) +
                ("variables" to mapper.convertValue(payloadProperties.path("variables"), Map::class.java))
        }
        publishAfterCommit(payload)
        return true
    }

    private fun publishAfterCommit(payload: Map<String, Any>) {
        val publish = {
            val rabbit = rabbitProvider.getIfAvailable() ?: throw IllegalStateException("RabbitMQ is unavailable")
            rabbit.convertAndSend(AmqpConfig.EXCHANGE, AmqpConfig.REQUEST_ROUTING_KEY, payload)
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit() { publish() }
            })
        } else publish()
    }

    /** Retries only broker delivery. WorkerRequest's durable IN_PROGRESS row prevents repeating a started HTTP effect. */
    @Scheduled(fixedDelay = 15000, initialDelayString = "\${easybpm.occurrences.initial-delay-ms:10000}")
    fun recoverDispatches() {
        val rows = jdbc.query("""SELECT w.process_instance_id,t.node_id,t.id,w.id,w.attempt,w.fence,w.input_snapshot::text
            FROM process_execution_work w JOIN process_execution_token t ON t.id=w.execution_token_id
            JOIN process_instance p ON p.id=w.process_instance_id
            WHERE p.execution_model_version=2 AND p.status IN ('ACTIVE','WAITING') AND t.status IN ('ACTIVE','WAITING')
              AND w.kind='EXECUTE' AND w.state='RUNNING' AND w.result IS NULL AND w.lease_until>clock_timestamp()
              AND w.input_snapshot->>'workType' IS NOT NULL
            ORDER BY w.created_at,w.id LIMIT 100""", { rs, _ ->
            listOf(rs.getLong(1), rs.getString(2), rs.getObject(3, UUID::class.java), rs.getObject(4, UUID::class.java), rs.getInt(5), rs.getObject(6, UUID::class.java), mapper.readTree(rs.getString(7)))
        })
        rows.forEach { row ->
            try {
                val token = row[2] as UUID
                val operation = row[3] as UUID
                val fence = row[5] as UUID
                val snapshot = row[6] as JsonNode
                val common = mapOf("processInstanceId" to row[0], "nodeId" to row[1], "executionTokenId" to token.toString(), "operationId" to operation.toString(), "attempt" to row[4], "fence" to fence.toString())
                val payload = if (snapshot.path("workType").asText() == "HTTP") common + mapOf("workType" to "HTTP", "properties" to mapper.convertValue(snapshot.path("properties"), Map::class.java))
                    else common + mapOf("workType" to snapshot.path("workType").asText(), "node" to mapper.convertValue(snapshot.path("node"), Map::class.java), "variables" to mapper.convertValue(snapshot.path("variables"), Map::class.java))
                val rabbit = rabbitProvider.getIfAvailable() ?: return@forEach
                rabbit.convertAndSend(AmqpConfig.EXCHANGE, AmqpConfig.REQUEST_ROUTING_KEY, payload)
            } catch (_: Exception) { /* Keep delivery eligible; the durable work row remains the source of truth. */ }
        }
    }

    /** An expired request without a committed result is an unknown external outcome, never an auto-retry. */
    @Scheduled(fixedDelay = 5000, initialDelayString = "\${easybpm.occurrences.initial-delay-ms:10000}")
    @Transactional
    fun failExpiredExternalWork() {
        val expired = jdbc.query("""SELECT process_instance_id,execution_token_id,id,attempt,fence FROM process_execution_work
            WHERE kind='EXECUTE' AND state='RUNNING' AND result IS NULL AND lease_until<=clock_timestamp()
            ORDER BY lease_until,id LIMIT 100""", { rs, _ -> listOf(rs.getLong(1), rs.getObject(2, UUID::class.java), rs.getObject(3, UUID::class.java), rs.getInt(4), rs.getObject(5, UUID::class.java)) })
        expired.forEach { row ->
            val process = row[0] as Long; val token = row[1] as UUID; val operation = row[2] as UUID
            val attempt = row[3] as Int; val fence = row[4] as UUID
            try {
                jdbc.query("SELECT id FROM process_instance WHERE id=? FOR UPDATE", { rs, _ -> rs.getLong(1) }, process).singleOrNull() ?: return@forEach
                val stillExpired = jdbc.queryForObject("""SELECT count(*) FROM process_execution_work WHERE process_instance_id=? AND id=? AND execution_token_id=?
                    AND attempt=? AND fence=? AND state='RUNNING' AND result IS NULL AND lease_until<=clock_timestamp()""", Long::class.java,
                    process, operation, token, attempt, fence) == 1L
                if (stillExpired) failures.fail(process, token, operation, "EXTERNAL_OUTCOME_UNKNOWN", IncidentSource.WORKER)
            } catch (_: TokenLedgerException) { /* A competing completion, stop or retry already won. */ }
        }
    }

}
