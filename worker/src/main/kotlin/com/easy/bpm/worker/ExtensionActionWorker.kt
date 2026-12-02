package com.easy.bpm.worker

import com.easy.bpm.ai.service.CredentialVault
import com.easy.bpm.extensions.runtime.ExtensionInvocation
import com.easy.bpm.extensions.runtime.ExtensionInvocationStore
import com.easy.bpm.extensions.runtime.ExtensionRuntimeContract
import com.easy.bpm.extensions.runtime.ExtensionRuntimeException
import com.easy.bpm.extensions.runtime.ExtensionRuntimeProperties
import com.easy.bpm.extensions.runtime.InstalledExtensionPackages
import com.easy.bpm.extensions.sdk.ActionDescriptor
import com.easy.bpm.extensions.sdk.ActionExecutionContext
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.micrometer.core.instrument.MeterRegistry
import jakarta.annotation.PreDestroy
import org.springframework.amqp.rabbit.annotation.RabbitListener
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Notifications are hints, never authoritative execution data. Claims and results live in PostgreSQL.
 * A synchronous handoff queue bounds admitted tasks even when trusted code ignores interruption.
 */
@Service
class ExtensionActionWorker(
    private val properties: ExtensionRuntimeProperties,
    private val packages: InstalledExtensionPackages,
    private val store: ExtensionInvocationStore,
    private val contract: ExtensionRuntimeContract,
    private val vault: CredentialVault,
    mapper: ObjectMapper,
    private val meters: MeterRegistry
) {
    companion object {
        const val REQUEST_QUEUE = "extension-action-requests"
        private val reference = Regex("@secret:[A-Za-z][A-Za-z0-9_-]{1,99}")
        private val failureCodes = setOf("ACTION_FAILED", "PACKAGE_UNAVAILABLE", "PACKAGE_MISMATCH", "SECRET_UNAVAILABLE", "INVALID_OUTPUT", "PAYLOAD_LIMIT", "OUTCOME_UNKNOWN", "INVALID_CONFIGURATION")
    }

    private val json = mapper.copy().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
    private val threadNumber = AtomicInteger()
    private val threadFactory = ThreadFactory { task ->
        Thread(task, "easybpm-extension-action-${threadNumber.incrementAndGet()}").apply {
            isDaemon = true
            // Never let provider exception text reach the JVM's default stderr stack printer.
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, _ -> metric("failed", "ACTION_FAILED") }
        }
    }
    private val executor = ThreadPoolExecutor(
        properties.concurrency.also { require(it in 1..32) { "Invalid extension worker concurrency" } },
        properties.concurrency, 30, TimeUnit.SECONDS, SynchronousQueue(), threadFactory,
        ThreadPoolExecutor.AbortPolicy()
    )
    private val deadlines = ScheduledThreadPoolExecutor(1, threadFactory).apply {
        removeOnCancelPolicy = true
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }

    @RabbitListener(queues = [REQUEST_QUEUE])
    fun onRequest(message: Map<String, Any?>) {
        if (!properties.enabled) { metric("ignored", "DISABLED"); return }
        val notification = notification(message)
        if (notification == null) { metric("ignored", "INVALID_NOTIFICATION"); return }
        try {
            executor.execute { execute(notification.first, notification.second) }
        } catch (_: RejectedExecutionException) {
            // No unbounded local queue: committed PENDING work is recovered by the backend scanner.
            metric("deferred", "CAPACITY")
        }
    }

    private fun notification(message: Map<String, Any?>): Pair<UUID, Int>? {
        if (message.keys != setOf("protocolVersion", "invocationId", "attempt")) return null
        fun positiveInteger(value: Any?): Int? = when (value) {
            is Int -> value.takeIf { it > 0 }
            is Long -> value.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
            else -> null
        }
        if (positiveInteger(message["protocolVersion"]) != 1) return null
        val rawId = message["invocationId"] as? String ?: return null
        if (rawId.length != 36) return null
        val id = try { UUID.fromString(rawId).takeIf { it.toString().equals(rawId, true) } } catch (_: IllegalArgumentException) { null }
            ?: return null
        val attempt = positiveInteger(message["attempt"]) ?: return null
        return id to attempt
    }

    private fun execute(id: UUID, attempt: Int) {
        if (!properties.enabled) return
        val invocation = try { store.claim(id, attempt) } catch (_: Exception) {
            metric("deferred", "PERSISTENCE_UNAVAILABLE"); return
        } ?: run { metric("ignored", "STALE"); return }
        val fence = invocation.fence ?: return
        val deadline = invocation.deadline ?: return
        val started = System.nanoTime()
        val owner = Thread.currentThread()
        val interruptionGate = Any()
        var running = true
        val timeout = deadlines.schedule({ synchronized(interruptionGate) { if (running) owner.interrupt() } },
            maxOf(0L, java.time.Duration.between(Instant.now(), deadline).toMillis()), TimeUnit.MILLISECONDS)
        val secrets = ConcurrentHashMap.newKeySet<String>()
        var resultPersistenceStarted = false
        try {
            val installed = packages.find(invocation.extensionId, invocation.extensionVersion)
                ?: throw SafeWorkerFailure("PACKAGE_UNAVAILABLE")
            if (packages.fingerprint(installed.descriptor) != invocation.fingerprint) throw SafeWorkerFailure("PACKAGE_MISMATCH")
            val action = installed.descriptor.actions.singleOrNull { it.id == invocation.actionId && it.kind == "jvm" }
                ?: throw SafeWorkerFailure("PACKAGE_UNAVAILABLE")
            val handler = installed.executors[invocation.actionId] ?: throw SafeWorkerFailure("PACKAGE_UNAVAILABLE")
            val context = context(invocation, action, deadline, secrets)
            val configuration = values(invocation.snapshot.path("configuration"))
            val inputs = values(invocation.snapshot.path("inputs"))
            val result = handler.execute(context, configuration, inputs)
            val validated = contract.validateOutputs(action, result)
            if (containsResolvedSecret(validated, secrets)) throw SafeWorkerFailure("INVALID_OUTPUT")
            resultPersistenceStarted = true
            val committed = store.finish(id, attempt, fence, validated, null)
            metric(if (committed) "succeeded" else "ignored", if (committed) "NONE" else "STALE")
        } catch (error: Throwable) {
            if (resultPersistenceStarted) {
                // The external action already returned; an uncertain commit is recovered by expiry,
                // never converted into a second finish or a definite executor failure.
                metric("deferred", "PERSISTENCE_UNAVAILABLE")
                return
            }
            val code = when (error) {
                is SafeWorkerFailure -> error.code
                is ExtensionRuntimeException -> error.code.takeIf { it in failureCodes } ?: "ACTION_FAILED"
                is LinkageError -> "PACKAGE_UNAVAILABLE"
                is ClassNotFoundException -> "PACKAGE_UNAVAILABLE"
                else -> "ACTION_FAILED"
            }
            try {
                val committed = store.finish(id, attempt, fence, null, code)
                metric(if (committed) "failed" else "ignored", if (committed) code else "STALE")
            } catch (_: Exception) { metric("deferred", "PERSISTENCE_UNAVAILABLE") }
        } finally {
            synchronized(interruptionGate) { running = false }
            timeout.cancel(false)
            secrets.clear()
            Thread.interrupted()
            meters.timer("easybpm.extension.worker.duration").record(System.nanoTime() - started, TimeUnit.NANOSECONDS)
        }
    }

    private fun context(invocation: ExtensionInvocation, action: ActionDescriptor, limit: Instant, secrets: MutableSet<String>) = object : ActionExecutionContext {
        override val invocationId = invocation.id.toString()
        override val attempt = invocation.attempt
        override val deadline = limit
        override fun secret(fieldId: String): String {
            if (Instant.now() >= deadline) throw SafeWorkerFailure("OUTCOME_UNKNOWN")
            val field = action.configuration.singleOrNull { it.id == fieldId && it.type == "secret-reference" }
                ?: throw SafeWorkerFailure("SECRET_UNAVAILABLE")
            val value = invocation.snapshot.path("configuration").get(field.id)
            if (value == null || !value.isTextual || !reference.matches(value.asText())) throw SafeWorkerFailure("SECRET_UNAVAILABLE")
            val current = try { store.get(invocation.id) } catch (_: Exception) { throw SafeWorkerFailure("SECRET_UNAVAILABLE") }
            if (current == null || current.attempt != invocation.attempt || current.fence != invocation.fence || current.state != "RUNNING") throw SafeWorkerFailure("SECRET_UNAVAILABLE")
            val resolved = try { vault.resolveCredentialRef(value.asText(), CredentialVault.WORKSPACE_OWNER_ID) }
                catch (_: Exception) { throw SafeWorkerFailure("SECRET_UNAVAILABLE") }
            if (Instant.now() >= deadline) throw SafeWorkerFailure("OUTCOME_UNKNOWN")
            if (resolved.isBlank()) throw SafeWorkerFailure("SECRET_UNAVAILABLE")
            secrets.add(resolved)
            return resolved
        }
    }

    private fun values(node: JsonNode): Map<String, Any?> {
        if (!node.isObject) throw SafeWorkerFailure("INVALID_CONFIGURATION")
        @Suppress("UNCHECKED_CAST")
        return json.convertValue(node, Map::class.java) as Map<String, Any?>
    }

    private fun containsResolvedSecret(node: JsonNode, secrets: Set<String>): Boolean = when {
        secrets.isEmpty() -> false
        node.isObject -> node.fields().asSequence().any { entry -> secrets.any { entry.key.contains(it) } || containsResolvedSecret(entry.value, secrets) }
        node.isArray -> node.any { containsResolvedSecret(it, secrets) }
        else -> secrets.any { node.asText().contains(it) }
    }

    private fun metric(outcome: String, reason: String) = meters.counter("easybpm.extension.worker.outcomes", "outcome", outcome, "reason", reason).increment()
    private class SafeWorkerFailure(val code: String) : RuntimeException("Extension action failed")

    @PreDestroy fun close() {
        executor.shutdownNow()
        deadlines.shutdownNow()
    }
}
