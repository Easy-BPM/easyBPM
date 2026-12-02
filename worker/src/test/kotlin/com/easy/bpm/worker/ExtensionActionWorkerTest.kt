package com.easy.bpm.worker

import com.easy.bpm.ai.service.CredentialVault
import com.easy.bpm.extensions.runtime.*
import com.easy.bpm.extensions.sdk.*
import com.fasterxml.jackson.databind.ObjectMapper
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.*
import org.mockito.Mockito.*
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ExtensionActionWorkerTest {
    // Mockito's Java matchers return null; provide non-null placeholders for Kotlin SDK methods.
    private fun equalUuid(value: UUID): UUID { eq(value); return value }
    private fun anyUuid(): UUID { any(UUID::class.java); return UUID(0, 0) }
    private val mapper = ObjectMapper()
    private val action = ActionDescriptor("run", "Run", kind = "jvm", outputs = listOf(FieldDescriptor("result", "Result", "json", true)))
    private val descriptor = ExtensionDescriptor(schemaVersion = 2, id = "org.example.unit", version = "1.0.0", name = "Unit", actions = listOf(action))
    private fun invocation(id: UUID = UUID.randomUUID()) = ExtensionInvocation(id = id, processInstanceId = 1, nodeId = "action", extensionId = descriptor.id,
        extensionVersion = descriptor.version, actionId = action.id, fingerprint = "fingerprint", state = "RUNNING", fence = UUID.randomUUID(),
        deadline = Instant.now().plusSeconds(30), snapshot = mapper.readTree("""{"configuration":{},"inputs":{},"outputs":[],"timeoutSeconds":30}"""))
    private fun message(id: UUID) = mapOf("protocolVersion" to 1, "invocationId" to id.toString(), "attempt" to 1)
    private fun await(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < until) { if (condition()) return; Thread.sleep(10) }
        fail<Unit>("Asynchronous worker condition was not reached")
    }

    @Test fun `runtime disabled and malformed notifications never claim or invoke`() {
        val store = mock(ExtensionInvocationStore::class.java)
        val packages = mock(InstalledExtensionPackages::class.java)
        val properties = ExtensionRuntimeProperties(enabled = false)
        ExtensionActionWorker(properties, packages, store, ExtensionRuntimeContract(packages, mapper, properties), mock(CredentialVault::class.java), mapper, SimpleMeterRegistry()).useWorker { worker ->
            worker.onRequest(message(UUID.randomUUID()))
            verifyNoInteractions(store, packages)
        }
        val enabled = ExtensionRuntimeProperties(enabled = true)
        ExtensionActionWorker(enabled, packages, store, ExtensionRuntimeContract(packages, mapper, enabled), mock(CredentialVault::class.java), mapper, SimpleMeterRegistry()).useWorker { worker ->
            listOf(mapOf("protocolVersion" to 2, "invocationId" to UUID.randomUUID().toString(), "attempt" to 1),
                mapOf("protocolVersion" to 1, "invocationId" to "bad", "attempt" to 1),
                mapOf("protocolVersion" to 1, "invocationId" to UUID.randomUUID().toString(), "attempt" to "1"),
                message(UUID.randomUUID()) + ("snapshot" to "must-not-be-consumed")).forEach(worker::onRequest)
            verifyNoInteractions(store, packages)
        }
    }

    @Test fun `missing package and fingerprint mismatch fail safely without latest fallback`() {
        for (missing in listOf(true, false)) {
            val store = mock(ExtensionInvocationStore::class.java)
            val installed = mock(InstalledExtensionPackages::class.java)
            val value = invocation()
            `when`(store.claim(value.id, 1)).thenReturn(value)
            `when`(store.finish(equalUuid(value.id), eq(1), equalUuid(value.fence!!), isNull(), anyString())).thenReturn(true)
            val calls = java.util.concurrent.atomic.AtomicInteger()
            if (!missing) {
                `when`(installed.find(descriptor.id, descriptor.version)).thenReturn(ExtensionPackage(descriptor = descriptor, executors = mapOf("run" to ActionExecutor { _, _, _ -> calls.incrementAndGet(); mapOf("result" to true) })))
                `when`(installed.fingerprint(descriptor)).thenReturn("different-fingerprint")
            }
            val props = ExtensionRuntimeProperties(enabled = true)
            val meters = SimpleMeterRegistry()
            ExtensionActionWorker(props, installed, store, ExtensionRuntimeContract(installed, mapper, props), mock(CredentialVault::class.java), mapper, meters).useWorker { worker ->
                worker.onRequest(message(value.id))
                val code = if (missing) "PACKAGE_UNAVAILABLE" else "PACKAGE_MISMATCH"
                await { meters.counter("easybpm.extension.worker.outcomes", "outcome", "failed", "reason", code).count() == 1.0 }
                verify(store).finish(value.id, 1, value.fence!!, null, code)
                assertEquals(0, calls.get())
            }
        }
    }

    @Test fun `bounded executor returns promptly and does not claim queued overflow`() {
        val store = mock(ExtensionInvocationStore::class.java)
        val installed = mock(InstalledExtensionPackages::class.java)
        val first = invocation(); val second = invocation()
        `when`(store.claim(first.id, 1)).thenReturn(first)
        `when`(store.claim(second.id, 1)).thenReturn(second)
        `when`(store.finish(anyUuid(), anyInt(), anyUuid(), any(), isNull())).thenReturn(true)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        `when`(installed.find(descriptor.id, descriptor.version)).thenReturn(ExtensionPackage(descriptor = descriptor, executors = mapOf("run" to ActionExecutor { _, _, _ -> entered.countDown(); release.await(3, TimeUnit.SECONDS); mapOf("result" to true) })))
        `when`(installed.fingerprint(descriptor)).thenReturn("fingerprint")
        val props = ExtensionRuntimeProperties(enabled = true, concurrency = 1)
        val meters = SimpleMeterRegistry()
        ExtensionActionWorker(props, installed, store, ExtensionRuntimeContract(installed, mapper, props), mock(CredentialVault::class.java), mapper, meters).useWorker { worker ->
            worker.onRequest(message(first.id))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val before = System.nanoTime(); worker.onRequest(message(second.id))
            assertTrue(System.nanoTime() - before < TimeUnit.SECONDS.toNanos(1))
            verify(store, never()).claim(second.id, 1)
            assertEquals(1.0, meters.counter("easybpm.extension.worker.outcomes", "outcome", "deferred", "reason", "CAPACITY").count())
            release.countDown()
        }
    }

    @Test fun `failed success persistence is left uncertain without a second finish or rerun`() {
        val store = mock(ExtensionInvocationStore::class.java)
        val installed = mock(InstalledExtensionPackages::class.java)
        val value = invocation()
        `when`(store.claim(value.id, 1)).thenReturn(value)
        `when`(installed.find(descriptor.id, descriptor.version)).thenReturn(ExtensionPackage(descriptor = descriptor, executors = mapOf("run" to ActionExecutor { _, _, _ -> mapOf("result" to true) })))
        `when`(installed.fingerprint(descriptor)).thenReturn("fingerprint")
        `when`(store.finish(equalUuid(value.id), eq(1), equalUuid(value.fence!!), any(), isNull())).thenThrow(IllegalStateException("db-error-canary"))
        val props = ExtensionRuntimeProperties(enabled = true)
        val meters = SimpleMeterRegistry()
        ExtensionActionWorker(props, installed, store, ExtensionRuntimeContract(installed, mapper, props), mock(CredentialVault::class.java), mapper, meters).useWorker { worker ->
            worker.onRequest(message(value.id))
            await { meters.counter("easybpm.extension.worker.outcomes", "outcome", "deferred", "reason", "PERSISTENCE_UNAVAILABLE").count() == 1.0 }
            verify(store, times(1)).finish(equalUuid(value.id), eq(1), equalUuid(value.fence!!), any(), isNull())
            verify(store, never()).finish(equalUuid(value.id), eq(1), equalUuid(value.fence!!), isNull(), anyString())
        }
    }

    private fun ExtensionActionWorker.useWorker(block: (ExtensionActionWorker) -> Unit) { try { block(this) } finally { close() } }
}
