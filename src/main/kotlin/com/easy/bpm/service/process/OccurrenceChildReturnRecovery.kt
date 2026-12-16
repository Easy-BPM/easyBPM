package com.easy.bpm.service.process

import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.repository.process.CallActivityMappingRepository
import com.easy.bpm.service.process.handler.CallActivityHandler
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.slf4j.LoggerFactory

/** Replays durable child-to-parent links after a child committed completion. */
@Component
class OccurrenceChildReturnRecovery(
    private val jdbc: JdbcTemplate,
    private val instances: ProcessInstanceRepository,
    private val callActivities: CallActivityHandler
) {
    private val logger = LoggerFactory.getLogger(OccurrenceChildReturnRecovery::class.java)

    @Scheduled(fixedDelayString = "\${easybpm.occurrences.child-return-scan-ms:1000}", initialDelayString = "\${easybpm.occurrences.initial-delay-ms:10000}")
    fun recover() {
        val children = jdbc.query(
            "SELECT child.id,child.status,coalesce(child.error_message,'Child process failed'),parent.process_definition_id FROM call_activity_mapping m JOIN process_instance parent ON parent.id=m.parent_instance_id JOIN process_instance child ON child.id=m.child_instance_id WHERE parent.execution_model_version=2 AND parent.status IN ('ACTIVE','WAITING') AND child.status IN ('COMPLETED','FAILED') ORDER BY child.id LIMIT 100",
            { rs, _ -> listOf(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4)) }
        )
        children.forEach { row ->
            val child = instances.findById(row[0] as Long).orElse(null) ?: return@forEach
            try {
                if (row[1] == "COMPLETED") callActivities.handleChildCompletion(child)
                else {
                    val parentDefinition = jdbc.queryForObject("SELECT definition_json FROM process_definition WHERE id=?", String::class.java, row[3] as Long) ?: return@forEach
                    callActivities.propagateErrorToParent(child, row[2] as String, parentDefinition)
                }
            } catch (ex: Exception) { logger.warn("Occurrence child return will be retried for child {}: {}", child.id, ex.javaClass.simpleName) }
        }
    }
}
