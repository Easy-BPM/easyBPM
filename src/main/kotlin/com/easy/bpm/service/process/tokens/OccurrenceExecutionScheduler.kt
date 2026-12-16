package com.easy.bpm.service.process.tokens

import com.easy.bpm.service.process.ProcessExecutionEngine
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** Bounded recovery dispatcher for committed EXECUTE records; outbox delivery is a hint, not process state. */
@Component
class OccurrenceExecutionScheduler(
    private val work: OccurrenceWorkStore,
    private val engine: ProcessExecutionEngine,
    private val failures: OccurrenceEntryFailureRouter
) {
    private val logger = LoggerFactory.getLogger(OccurrenceExecutionScheduler::class.java)

    @Scheduled(fixedDelayString = "\${easybpm.occurrences.execution-scan-ms:250}", initialDelayString = "\${easybpm.occurrences.initial-delay-ms:10000}")
    fun dispatch() {
        work.dueDispatches(100).forEach { (dispatchId, process) ->
            val lease = try { work.lease(process, dispatchId) } catch (ex: Exception) {
                logger.warn("Could not lease occurrence execution dispatch {}: {}", dispatchId, ex.javaClass.simpleName)
                null
            } ?: return@forEach
            try {
                engine.executeOccurrence(process, lease.workId, lease.attempt)
                work.acknowledge(lease)
            } catch (ex: Exception) {
                // Deterministic configuration/routing failures are applied after the entry transaction rolls back.
                val failed = try { failures.handle(process, lease.workId, ex) } catch (failure: Exception) {
                    logger.warn("Could not apply occurrence entry failure {}: {}", dispatchId, failure.javaClass.simpleName)
                    false
                }
                if (failed) work.acknowledge(lease)
                else logger.warn("Occurrence execution dispatch {} will be retried: {}", dispatchId, ex.javaClass.simpleName)
            }
        }
    }
}
