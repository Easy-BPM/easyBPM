package com.easy.bpm.service.process.tokens

import com.easy.bpm.service.process.ProcessExecutionEngine
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** Executes a bounded synchronous prefix so tasks and waits exist when start returns. */
@Service
class OccurrenceStartDispatcher(
    private val jdbc: JdbcTemplate,
    private val engine: ProcessExecutionEngine
) {
    @Transactional
    fun executeInitialPrefix(process: Long, initialOperation: java.util.UUID, budget: Int = 100): Int {
        require(budget in 1..1000)
        var next: java.util.UUID? = initialOperation
        val executed = mutableSetOf<java.util.UUID>()
        var count = 0
        while (count < budget) {
            val candidate = next?.let { operation ->
                jdbc.query("SELECT id,attempt FROM process_execution_work WHERE process_instance_id=? AND id=? AND kind='EXECUTE' AND state='PENDING' AND entered_at IS NULL",
                    { rs, _ -> rs.getObject(1, java.util.UUID::class.java) to rs.getInt(2) }, process, operation).singleOrNull()
            } ?: jdbc.query("SELECT id,attempt FROM process_execution_work WHERE process_instance_id=? AND kind='EXECUTE' AND state='PENDING' AND entered_at IS NULL ORDER BY created_at,id LIMIT 1",
                { rs, _ -> rs.getObject(1, java.util.UUID::class.java) to rs.getInt(2) }, process).firstOrNull()
            next = null
            if (candidate == null || !executed.add(candidate.first)) break
            engine.executeOccurrence(process, candidate.first, candidate.second)
            count++
        }
        // Any work left after the bound remains durable and the regular occurrence poller resumes it.
        return count
    }
}
