package com.easy.bpm.worker

import com.easy.bpm.model.worker.WorkerRequest
import com.easy.bpm.model.worker.WorkerRequestStatus
import com.easy.bpm.repository.worker.WorkerRequestRepository
import org.springframework.amqp.rabbit.annotation.RabbitListener
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Service
import org.springframework.web.util.UriComponentsBuilder
import org.springframework.web.client.RestTemplate
import org.springframework.http.client.SimpleClientHttpRequestFactory
import java.security.MessageDigest
import java.time.LocalDateTime
import java.util.logging.Logger
import com.easy.bpm.ai.service.CredentialVault
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import com.easy.bpm.handler.AITaskHandler
import com.easy.bpm.handler.AgentProcessCallHandler
import com.easy.bpm.handler.CodeTaskHandler
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.fasterxml.jackson.databind.JsonNode

@Service
class WorkerListener(
    private val rabbitTemplate: RabbitTemplate,
    private val workerRequestRepository: WorkerRequestRepository,
    private val jdbc: JdbcTemplate,
    private val objectMapper: ObjectMapper,
    private val aiTaskHandler: AITaskHandler,
    private val codeTaskHandler: CodeTaskHandler,
    private val agentProcessCallHandler: AgentProcessCallHandler,
    private val processInstances: ProcessInstanceRepository,
    private val credentialVault: CredentialVault? = null
) {

    companion object {
        const val EXCHANGE = "bpm.exchange"
        const val REQUEST_ROUTING_KEY = "service.task.request"
        const val RETRY_ROUTING_KEY = "service.task.request.retry"
        const val COMPLETION_ROUTING_KEY = "service.task.completed"
        const val DLQ_ROUTING_KEY = "service.task.request.dlq"
        const val REQUEST_QUEUE = "service-task-requests"
        const val MAX_RETRIES = 3
        const val INITIAL_RETRY_DELAY_MS = 5000
    }

    private val restTemplate = RestTemplate(
        SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(10000)
            setReadTimeout(30000)
        }
    )
    private val logger = Logger.getLogger(WorkerListener::class.java.name)

    @RabbitListener(queues = [REQUEST_QUEUE])
    fun onRequest(message: Map<String, Any>) {
        val processInstanceIdAny = message["processInstanceId"]
        val nodeId = message["nodeId"] as? String ?: return
        val properties = message["properties"] as? Map<*, *> ?: emptyMap<Any, Any>()

        val processInstanceId = when (processInstanceIdAny) {
            is Int -> processInstanceIdAny.toLong()
            is Long -> processInstanceIdAny
            is String -> processInstanceIdAny.toLong()
            else -> throw IllegalArgumentException("Invalid processInstanceId type: ${processInstanceIdAny?.javaClass}")
        }

        val occurrence = occurrenceIdentity(message)
        if (message.keys.any { it in setOf("executionTokenId", "operationId", "attempt", "fence") } && occurrence == null) {
            throw IllegalArgumentException("Invalid occurrence worker identity")
        }
        if (occurrence == null && message["workType"] != null) throw IllegalArgumentException("Occurrence work type requires occurrence identity")

        // Generate idempotency key
        val idempotencyKey = occurrence?.let { generateOccurrenceIdempotencyKey(it.operation, it.attempt) }
            ?: generateIdempotencyKey(processInstanceId, nodeId)

        // Check if already processed (idempotency)
        val existing = workerRequestRepository.findByIdempotencyKey(idempotencyKey)
        if (existing != null) {
            when (existing.status) {
                WorkerRequestStatus.COMPLETED -> {
                    // Already completed, send completion again
                    if (occurrence == null) sendCompletion(existing.processInstanceId, existing.nodeId, emptyMap())
                    else loadOccurrenceResult(occurrence)?.let { sendOccurrenceCompletion(occurrence, it) }
                    return
                }
                WorkerRequestStatus.IN_PROGRESS -> {
                    // Currently processing, ignore duplicate
                    logger.warning("Ignoring duplicate request for $idempotencyKey (in progress)")
                    return
                }
                WorkerRequestStatus.FAILED, WorkerRequestStatus.PENDING -> {
                    if (occurrence != null && existing.status == WorkerRequestStatus.FAILED) {
                        sendOccurrenceFailure(occurrence, "EXTERNAL_OUTCOME_UNKNOWN")
                        return
                    }
                    // Legacy jobs retain their established retry policy. A model-2 PENDING
                    // record has not yet started the external request and can be claimed.
                }
                WorkerRequestStatus.DLQ -> {
                    // Already in DLQ, ignore
                    if (occurrence != null) sendOccurrenceFailure(occurrence, "EXTERNAL_OUTCOME_UNKNOWN")
                    return
                }
            }
        }

        // Create or update worker request tracker
        val workerRequest = existing ?: WorkerRequest(
            processInstanceId = processInstanceId,
            nodeId = nodeId,
            idempotencyKey = idempotencyKey,
            executionTokenId = occurrence?.token
        )

        try {
            workerRequest.status = WorkerRequestStatus.IN_PROGRESS
            workerRequest.lastAttemptAt = LocalDateTime.now()
            workerRequestRepository.save(workerRequest)

            if (occurrence != null && !isCurrentOccurrence(processInstanceId, nodeId, occurrence)) {
                workerRequest.status = WorkerRequestStatus.DLQ
                workerRequest.lastError = "STALE_OCCURRENCE"
                workerRequest.completedAt = LocalDateTime.now()
                workerRequestRepository.save(workerRequest)
                return
            }

            // Perform the work
            val result = if (occurrence == null) executeRequest(processInstanceId, nodeId, properties)
            else executeOccurrenceRequest(message, processInstanceId, nodeId)

            if (occurrence != null && !persistOccurrenceResult(occurrence, result)) {
                logger.warning("Discarding stale occurrence worker result for operation=${occurrence.operation}")
                return
            }

            // Mark as completed
            workerRequest.status = WorkerRequestStatus.COMPLETED
            workerRequest.completedAt = LocalDateTime.now()
            workerRequest.lastAttemptAt = LocalDateTime.now()
            workerRequestRepository.save(workerRequest)

            // Send completion
            if (occurrence == null) sendCompletion(processInstanceId, nodeId, result)
            else sendOccurrenceCompletion(occurrence, result)

            logger.info("Successfully completed work for $idempotencyKey")

        } catch (ex: Exception) {
            // Action HTTP errors can contain credential-bearing URLs or echoed upstream bodies.
            val safeError = if (properties["bodyEncoding"] == "json") "API action request failed" else ex.message?.take(1000)
            workerRequest.lastError = safeError
            workerRequest.lastAttemptAt = LocalDateTime.now()
            workerRequest.retryCount++

            if (occurrence != null) {
                // HTTP timeouts may occur after the provider committed the side effect. Never retry
                // model-2 work automatically; the backend records the outcome as unknown.
                workerRequest.status = WorkerRequestStatus.DLQ
                workerRequest.completedAt = LocalDateTime.now()
                workerRequestRepository.save(workerRequest)
                persistOccurrenceFailure(occurrence, "EXTERNAL_OUTCOME_UNKNOWN")
                sendOccurrenceFailure(occurrence, "EXTERNAL_OUTCOME_UNKNOWN")
                logger.warning("Occurrence worker outcome is unknown for operation=${occurrence.operation}")
                return
            }

            if (workerRequest.retryCount >= MAX_RETRIES) {
                // Max retries exceeded, send to DLQ
                workerRequest.status = WorkerRequestStatus.DLQ
                workerRequestRepository.save(workerRequest)

                logger.severe("Max retries exceeded for $idempotencyKey, routing to DLQ: $safeError")
                logger.severe("Worker: Sending to DLQ - processInstanceId=$processInstanceId, nodeId=$nodeId, reason=$safeError")
                routeToDlq(message, safeError ?: "Unknown error")

            } else {
                // Schedule retry with exponential backoff
                val backoffMs = INITIAL_RETRY_DELAY_MS.toLong() * (1L shl (workerRequest.retryCount - 1))
                workerRequest.status = WorkerRequestStatus.PENDING
                workerRequestRepository.save(workerRequest)

                logger.warning("Retry ${workerRequest.retryCount}/$MAX_RETRIES for $idempotencyKey in ${backoffMs}ms: $safeError")
                scheduleRetry(message, backoffMs)
            }
        }
    }

    private fun executeRequest(
        processInstanceId: Long,
        nodeId: String,
        properties: Map<*, *>
    ): Map<String, String> {
        var url = properties["url"] as? String ?: throw IllegalArgumentException("Missing url")
        val method = (properties["method"] as? String ?: "POST").uppercase()

        val headers = HttpHeaders()
        (properties["headers"] as? Map<*, *>)?.forEach { (k, v) -> headers[k.toString()] = v.toString() }

        val auth = properties["auth"] as? Map<*, *>
        if (auth != null) {
            val authType = auth["type"]?.toString()?.trim()?.lowercase()
                ?: throw IllegalArgumentException("Auth is missing 'type'")
            val authRef = auth["ref"]?.toString()?.trim().orEmpty()
            if (authRef.isEmpty()) {
                throw IllegalArgumentException("Auth is missing 'ref'")
            }

            when (authType) {
                "bearer" -> {
                    val token = resolveReference(authRef)
                    headers.setBearerAuth(token)
                }
                "basic" -> {
                    require(!authRef.startsWith("@secret:")) { "Basic auth requires an environment prefix" }
                    val prefix = authRef.removePrefix("$")
                    val username = resolveEnv("${prefix}_USERNAME")
                    val password = resolveEnv("${prefix}_PASSWORD")
                    headers.setBasicAuth(username, password)
                }
                "apikey" -> {
                    val apiKeyValue = resolveReference(authRef)
                    val keyName = auth["key"]?.toString()?.trim().takeUnless { it.isNullOrEmpty() } ?: "X-API-Key"
                    val target = auth["in"]?.toString()?.trim()?.lowercase() ?: "header"

                    if (target == "query") {
                        url = UriComponentsBuilder
                            .fromHttpUrl(url)
                            .queryParam(keyName, apiKeyValue)
                            .build(true)
                            .toUriString()
                    } else {
                        headers[keyName] = apiKeyValue
                    }
                }
                else -> throw IllegalArgumentException("Unsupported auth type '$authType'")
            }
        }

        val body = if (properties["bodyEncoding"] == "json" && properties.containsKey("body")) {
            headers.contentType = MediaType.APPLICATION_JSON
            objectMapper.writeValueAsString(properties["body"])
        } else properties["body"] ?: emptyMap<String, Any>()
        val entity = HttpEntity(body, headers)

        val response: Any? = when (method) {
            "POST" -> restTemplate.postForEntity(url, entity, Any::class.java).body
            "PUT" -> restTemplate.exchange(url, org.springframework.http.HttpMethod.PUT, entity, Any::class.java).body
            "DELETE" -> restTemplate.exchange(url, org.springframework.http.HttpMethod.DELETE, entity, Any::class.java).body
            "GET" -> restTemplate.exchange(url, org.springframework.http.HttpMethod.GET, entity, Any::class.java).body
            else -> throw IllegalArgumentException("Unsupported method $method")
        }

        // Return response as JSON string to preserve structure for backend to apply output mappings
        val jsonString = if (response != null) {
            objectMapper.writeValueAsString(response)
        } else {
            "{}"
        }
        
        return mapOf("__response" to jsonString)
    }

    private fun resolveEnv(name: String): String {
        return System.getenv(name)
            ?: throw IllegalArgumentException("Missing environment variable '$name' for API task auth")
    }

    private fun resolveReference(reference: String): String = when {
        reference.startsWith("@secret:") -> try {
            require(reference.matches(Regex("@secret:[A-Za-z][A-Za-z0-9_-]{1,99}")))
            requireNotNull(credentialVault).resolveCredentialRef(reference, CredentialVault.WORKSPACE_OWNER_ID)
        } catch (_: Exception) { throw IllegalArgumentException("Workspace runtime secret is unavailable") }
        reference.startsWith("$") -> resolveEnv(reference.removePrefix("$"))
        else -> resolveEnv(reference) // Legacy ordinary API tasks retain bare environment-name semantics.
    }

    private fun sendCompletion(processInstanceId: Long, nodeId: String, outputs: Map<String, String>) {
        val payload = mapOf(
            "processInstanceId" to processInstanceId,
            "nodeId" to nodeId,
            "outputs" to outputs
        )
        rabbitTemplate.convertAndSend(EXCHANGE, COMPLETION_ROUTING_KEY, payload)
    }

    private data class OccurrenceIdentity(val token: UUID, val operation: UUID, val attempt: Int, val fence: UUID)

    private fun occurrenceIdentity(message: Map<String, Any>): OccurrenceIdentity? {
        val tokenRaw = message["executionTokenId"] as? String ?: return null
        val operationRaw = message["operationId"] as? String ?: return null
        val fenceRaw = message["fence"] as? String ?: return null
        val attempt = (message["attempt"] as? Number)?.toInt()?.takeIf { it > 0 } ?: return null
        return try { OccurrenceIdentity(UUID.fromString(tokenRaw), UUID.fromString(operationRaw), attempt, UUID.fromString(fenceRaw)) }
        catch (_: IllegalArgumentException) { null }
    }

    private fun executeOccurrenceRequest(message: Map<String, Any>, processInstanceId: Long, nodeId: String): Map<String, String> {
        val workType = message["workType"] as? String ?: "HTTP"
        if (workType == "HTTP") {
            val properties = message["properties"] as? Map<*, *> ?: throw IllegalArgumentException("Missing HTTP task properties")
            return executeRequest(processInstanceId, nodeId, properties)
        }
        val node = objectMapper.valueToTree<JsonNode>(message["node"] ?: throw IllegalArgumentException("Missing worker node snapshot"))
        if (node.path("id").asText() != nodeId) throw IllegalArgumentException("Worker node identity mismatch")
        val rawVariables = message["variables"] as? Map<*, *> ?: throw IllegalArgumentException("Missing worker input snapshot")
        val inputVariables = rawVariables.entries.associate { it.key.toString() to it.value }
        return when (workType) {
            "AI" -> aiTaskHandler.executeAITask(processInstanceId, node, inputVariables, allowRetries = false, recordIncident = false)
                .mapValues { objectMapper.writeValueAsString(it.value) }
            "CODE" -> {
                val config = node.get("config") ?: node.get("properties") ?: throw IllegalArgumentException("Missing code task configuration")
                val jarId = config.path("jarId").takeIf { it.canConvertToLong() }?.asLong() ?: throw IllegalArgumentException("Invalid code task JAR")
                val className = config.path("className").asText().takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Missing code task class")
                val methodName = config.path("methodName").asText().takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Missing code task method")
                val inputs = config.path("inputs").filter { it.path("source").asText() == "variable" }
                    .associate { it.path("value").asText() to it.path("targetName").asText() }
                val outputs = config.path("outputs").associate { mapping ->
                    val source = mapping.path("sourceName").asText(mapping.path("sourceValue").asText("returnValue"))
                    val target = mapping.path("value").asText(mapping.path("targetVariable").asText())
                    source to target
                }
                codeTaskHandler.executeCodeTask(processInstanceId, nodeId, jarId, className, methodName, inputs, outputs, inputVariables, recordIncident = false)
                    .mapValues { objectMapper.writeValueAsString(it.value) }
            }
            "AGENT" -> {
                val instance = processInstances.findById(processInstanceId).orElseThrow { IllegalArgumentException("Process instance not found") }
                val execution = agentProcessCallHandler.execute(instance, node, applyVariables = false, allowRetries = false)
                mapOf("__agentPayload" to execution.outputPayload.orEmpty())
            }
            else -> throw IllegalArgumentException("Unsupported occurrence worker type")
        }
    }

    private fun generateOccurrenceIdempotencyKey(operation: UUID, attempt: Int): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$operation:$attempt".toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun persistOccurrenceResult(identity: OccurrenceIdentity, outputs: Map<String, String>): Boolean {
        val json = objectMapper.writeValueAsString(mapOf("outputs" to outputs, "fence" to identity.fence.toString(), "token" to identity.token.toString(), "attempt" to identity.attempt))
        return jdbc.update("""UPDATE process_execution_work SET result=CAST(? AS jsonb)
            WHERE id=? AND execution_token_id=? AND attempt=? AND fence=? AND state='RUNNING' AND lease_until>clock_timestamp() AND result IS NULL""",
            json, identity.operation, identity.token, identity.attempt, identity.fence) == 1
    }

    private fun isCurrentOccurrence(process: Long, node: String, identity: OccurrenceIdentity): Boolean =
        (jdbc.queryForObject("""SELECT count(*) FROM process_execution_work w
            JOIN process_execution_token t ON t.id=w.execution_token_id AND t.process_instance_id=w.process_instance_id
            JOIN process_instance p ON p.id=w.process_instance_id
            WHERE p.id=? AND p.execution_model_version=2 AND p.status IN ('ACTIVE','WAITING')
              AND t.id=? AND t.node_id=? AND t.status IN ('ACTIVE','WAITING')
              AND w.id=? AND w.execution_token_id=? AND w.attempt=? AND w.fence=? AND w.state='RUNNING' AND w.lease_until>clock_timestamp()""", Long::class.java,
            process, identity.token, node, identity.operation, identity.token, identity.attempt, identity.fence) ?: 0L) == 1L

    private fun persistOccurrenceFailure(identity: OccurrenceIdentity, code: String): Boolean {
        val json = objectMapper.writeValueAsString(mapOf("failureCode" to code, "fence" to identity.fence.toString(), "token" to identity.token.toString(), "attempt" to identity.attempt))
        return jdbc.update("""UPDATE process_execution_work SET result=CAST(? AS jsonb)
            WHERE id=? AND execution_token_id=? AND attempt=? AND fence=? AND state='RUNNING' AND lease_until>clock_timestamp() AND result IS NULL""",
            json, identity.operation, identity.token, identity.attempt, identity.fence) == 1
    }

    private fun loadOccurrenceResult(identity: OccurrenceIdentity): Map<String, String>? = jdbc.query("""SELECT result::text FROM process_execution_work
        WHERE id=? AND execution_token_id=? AND attempt=? AND fence=? AND state='RUNNING' AND result IS NOT NULL""",
        { rs, _ -> objectMapper.readTree(rs.getString(1)).path("outputs").let { objectMapper.convertValue(it, object : com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() {}) } },
        identity.operation, identity.token, identity.attempt, identity.fence).singleOrNull()

    private fun identityPayload(identity: OccurrenceIdentity) = mapOf(
        "executionTokenId" to identity.token.toString(), "operationId" to identity.operation.toString(),
        "attempt" to identity.attempt, "fence" to identity.fence.toString()
    )

    private fun sendOccurrenceCompletion(identity: OccurrenceIdentity, outputs: Map<String, String>) {
        val process = jdbc.queryForObject("SELECT process_instance_id FROM process_execution_work WHERE id=?", Long::class.java, identity.operation) ?: return
        val node = workerRequestRepository.findByIdempotencyKey(generateOccurrenceIdempotencyKey(identity.operation, identity.attempt))?.nodeId ?: return
        rabbitTemplate.convertAndSend(EXCHANGE, COMPLETION_ROUTING_KEY, identityPayload(identity) + mapOf(
            "processInstanceId" to process, "nodeId" to node, "outputs" to outputs
        ))
    }

    private fun sendOccurrenceFailure(identity: OccurrenceIdentity, code: String) {
        val process = jdbc.queryForObject("SELECT process_instance_id FROM process_execution_work WHERE id=?", Long::class.java, identity.operation) ?: return
        val node = workerRequestRepository.findByIdempotencyKey(generateOccurrenceIdempotencyKey(identity.operation, identity.attempt))?.nodeId ?: return
        rabbitTemplate.convertAndSend(EXCHANGE, COMPLETION_ROUTING_KEY, identityPayload(identity) + mapOf(
            "processInstanceId" to process, "nodeId" to node, "failureCode" to code
        ))
    }

    private fun scheduleRetry(message: Map<String, Any>, delayMs: Long) {
        rabbitTemplate.convertAndSend(EXCHANGE, RETRY_ROUTING_KEY, message) { amqpMessage ->
            amqpMessage.messageProperties.expiration = delayMs.toString()
            amqpMessage
        }
    }

    private fun routeToDlq(message: Map<String, Any>, reason: String) {
        val dlqMessage = mapOf(
            *message.toList().toTypedArray(),
            "dlqReason" to reason,
            "dlqTimestamp" to LocalDateTime.now().toString()
        )
        rabbitTemplate.convertAndSend(EXCHANGE, DLQ_ROUTING_KEY, dlqMessage)
    }

    private fun generateIdempotencyKey(processInstanceId: Long, nodeId: String): String {
        val data = "$processInstanceId:$nodeId"
        val digest = MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(data.toByteArray())
        return hashBytes.joinToString("") { "%02x".format(it) }
    }
}

