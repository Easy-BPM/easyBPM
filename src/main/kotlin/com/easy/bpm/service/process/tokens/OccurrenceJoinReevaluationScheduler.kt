package com.easy.bpm.service.process.tokens

import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** Fair bounded poller for durable join reevaluation generations. */
@Component
class OccurrenceJoinReevaluationScheduler(
    private val jdbc: JdbcTemplate,
    private val scanner: OccurrenceJoinScanner
) {
    private val logger = LoggerFactory.getLogger(OccurrenceJoinReevaluationScheduler::class.java)

    @Scheduled(fixedDelayString = "\${easybpm.occurrences.join-scan-ms:250}", initialDelayString = "\${easybpm.occurrences.initial-delay-ms:10000}")
    fun scanPending() {
        val pending = jdbc.query(
            "SELECT process_instance_id FROM process_join_reevaluation WHERE generation>completed_generation AND available_at<=clock_timestamp() ORDER BY available_at,process_instance_id LIMIT 32",
            { rs, _ -> rs.getLong(1) }
        )
        pending.forEach { process ->
            for (iteration in 0 until 5) {
                try {
                    if (scanner.scan(process, 100) < 100) break
                } catch (ex: Exception) {
                    logger.warn("Occurrence join reevaluation remains pending for process {}: {}", process, ex.javaClass.simpleName)
                    break
                }
            }
        }
    }
}
