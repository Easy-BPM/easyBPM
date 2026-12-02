package com.easy.bpm.worker

import com.easy.bpm.extensions.sdk.*
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Test-classpath-only trusted package exercising failure/recovery; never shipped with worker artifacts. */
class RuntimeTestPackageProvider : ExtensionPackageProvider {
    companion object {
        val calls = AtomicInteger()
        @Volatile var entered = CountDownLatch(1)
        @Volatile var release = CountDownLatch(1)
        fun reset() { calls.set(0); entered = CountDownLatch(1); release = CountDownLatch(1) }
    }

    override fun packages() = listOf(ExtensionPackage(descriptor = ExtensionDescriptor(
        schemaVersion = 2, id = "org.example.runtime-test", version = "1.0.0", name = "Runtime test package",
        actions = listOf(ActionDescriptor(id = "exercise", name = "Exercise runtime", kind = "jvm",
            configuration = listOf(FieldDescriptor("credential", "Workspace credential", "secret-reference")),
            inputs = listOf(FieldDescriptor("mode", "Mode", "string", true), FieldDescriptor("value", "Value", "json")),
            outputs = listOf(FieldDescriptor("result", "Result", "json", true)))))
    , executors = mapOf("exercise" to ActionExecutor { context, _, inputs ->
        calls.incrementAndGet()
        when (inputs["mode"]) {
            "throw" -> throw IllegalStateException("provider-exception-canary: never persist or log this")
            "invalid" -> mapOf("undeclared" to "output-canary")
            "oversize" -> mapOf("result" to "x".repeat(262_144))
            "leak" -> mapOf("result" to mapOf("nested" to listOf("prefix-" + context.secret("credential"))))
            "secret" -> { context.secret("credential"); mapOf("result" to true) }
            "illegal-secret" -> { context.secret("not-declared"); mapOf("result" to true) }
            "block" -> {
                entered.countDown()
                release.await(20, TimeUnit.SECONDS)
                mapOf("result" to inputs["value"])
            }
            "late" -> {
                entered.countDown()
                val finish = context.deadline.plusMillis(250)
                while (Instant.now() < finish) try { Thread.sleep(20) } catch (_: InterruptedException) { /* deliberately ignore */ }
                mapOf("result" to "late-output-canary")
            }
            else -> mapOf("result" to inputs["value"])
        }
    })))
}
