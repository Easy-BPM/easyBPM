package com.easy.bpm.service.process.tokens

import com.easy.bpm.service.process.ProcessWorkerCallbackService
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.util.UUID

/** Applies results already committed by the worker if its Rabbit callback was lost. */
@Service
class OccurrenceExternalResultRecovery(
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val callbacks: ProcessWorkerCallbackService
) {
    @Scheduled(fixedDelay = 5000, initialDelayString = "\${easybpm.occurrences.initial-delay-ms:10000}")
    fun recoverPersistedResults() {
        val rows = jdbc.query("""SELECT w.process_instance_id,t.node_id,t.id,w.id,w.attempt,w.fence,w.result::text
            FROM process_execution_work w JOIN process_execution_token t ON t.id=w.execution_token_id
            WHERE w.kind='EXECUTE' AND w.state='RUNNING' AND w.result IS NOT NULL
            ORDER BY w.created_at,w.id LIMIT 100""", { rs, _ ->
            listOf(rs.getLong(1), rs.getString(2), rs.getObject(3, UUID::class.java), rs.getObject(4, UUID::class.java), rs.getInt(5), rs.getObject(6, UUID::class.java), mapper.readTree(rs.getString(7)))
        })
        rows.forEach { row ->
            try {
                val result = row[6] as com.fasterxml.jackson.databind.JsonNode
                val fence = row[5] as UUID
                val token = row[2] as UUID
                if (result.path("fence").asText() != fence.toString() || result.path("token").asText() != token.toString() || result.path("attempt").asInt() != row[4]) return@forEach
                val failure = result.path("failureCode").asText().takeIf { it.isNotBlank() }
                val outputs = if (failure == null) mapper.convertValue(result.path("outputs"), object : com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() {}) else null
                callbacks.handleOccurrenceResult(row[0] as Long, row[1] as String, token, row[3] as UUID, row[4] as Int, fence, outputs, failure)
            } catch (_: Exception) { /* Keep the durable result eligible for the next scan. */ }
        }
    }
}
