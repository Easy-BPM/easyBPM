package com.easy.bpm.extensions.sdk

import java.math.BigDecimal
import java.math.BigInteger
import java.net.URLClassLoader
import java.nio.file.Files
import java.time.Instant
import kotlin.test.*

class ExtensionRuntimeSdkTest {
    private val executor = ActionExecutor { context, _, input -> mapOf("invocation-id" to context.invocationId, "value" to input["value"]) }
    private fun descriptor(schema: Int = 2, version: String = "1.0.0") = ExtensionDescriptor(schema, "org.example.test", version, "Test", actions = listOf(ActionDescriptor("run", "Run", kind = if (schema == 2) "jvm" else "http")))
    private fun packageOf() = ExtensionPackage(descriptor = descriptor(), executors = mapOf("run" to executor))

    @Test fun `schema one HTTP and schema two JVM are explicit compatible contracts`() {
        assertTrue(ExtensionValidator.validate(descriptor(1)).isEmpty())
        assertTrue(ExtensionValidator.validate(descriptor()).isEmpty())
        for (value in listOf(descriptor().copy(actions = listOf(ActionDescriptor("run", "Run", kind = "http"))), descriptor(1).copy(actions = listOf(ActionDescriptor("run", "Run", kind = "jvm"))))) {
            assertContains(ExtensionValidator.validate(value).map { it.code }, "INVALID_ACTION_KIND")
        }
        assertEquals(1, ExtensionPackages.validate(listOf(ExtensionPackage(descriptor = descriptor(1), executors = emptyMap()))).size)
        assertFailsWith<ExtensionPackageException> { ExtensionPackages.validate(listOf(ExtensionPackage(descriptor = descriptor(1), executors = mapOf("run" to executor)))) }
    }
    @Test fun `package registry enforces runtime coverage duplicates and immutable snapshots`() {
        val item = packageOf()
        val bad = listOf(item.copy(runtimeApiVersion = 2), item.copy(executors = emptyMap()), item.copy(executors = mapOf("other" to executor)), item.copy(descriptor = item.descriptor.copy(schemaVersion = 3)))
        bad.forEach { assertFailsWith<ExtensionPackageException> { ExtensionPackages.validate(listOf(it)) } }
        assertEquals("DUPLICATE_PACKAGE", assertFailsWith<ExtensionPackageException> { ExtensionPackages.validate(listOf(item, item)) }.code)
        assertEquals(2, ExtensionPackages.validate(listOf(item, item.copy(descriptor = descriptor(version = "2.0.0")))) .size)
        val actions = item.descriptor.actions.toMutableList()
        val executors = item.executors.toMutableMap()
        val frozen = ExtensionPackages.validate(listOf(item.copy(descriptor = item.descriptor.copy(actions = actions), executors = executors)))
        actions.clear(); executors.clear()
        assertEquals("run", frozen.single().descriptor.actions.single().id)
        assertNotNull(frozen.single().executors["run"])
        assertFailsWith<UnsupportedOperationException> { (frozen as MutableList).clear() }
        assertFailsWith<UnsupportedOperationException> { (frozen.single().executors as MutableMap).clear() }
        assertEquals("PACKAGE_LIMIT", assertFailsWith<ExtensionPackageException> { ExtensionPackages.validate(List(101) { item }) }.code)
        assertEquals(100, ExtensionPackages.validate((1..100).map { item.copy(descriptor = descriptor(version = "$it.0.0")) }).size)
    }
    @Test fun `service discovery errors never expose provider or classloader content`() {
        val directory = Files.createTempDirectory("easybpm-provider-test")
        try {
            val service = directory.resolve("META-INF/services/${ExtensionPackageProvider::class.java.name}")
            Files.createDirectories(service.parent)
            Files.writeString(service, "SECRET_CANARY.invalid.Provider")
            URLClassLoader(arrayOf(directory.toUri().toURL()), ExtensionPackageProvider::class.java.classLoader).use { loader ->
                val error = assertFailsWith<ExtensionPackageException> { ExtensionPackages.discover(loader) }
                assertEquals("PACKAGE_DISCOVERY_FAILED", error.code)
                assertFalse(error.toString().contains("SECRET_CANARY"))
                assertNull(error.cause)
            }
            Files.writeString(service, ThrowingPackageProvider::class.java.name)
            URLClassLoader(arrayOf(directory.toUri().toURL()), ExtensionPackageProvider::class.java.classLoader).use { loader ->
                val error = assertFailsWith<ExtensionPackageException> { ExtensionPackages.discover(loader) }
                assertEquals("PACKAGE_DISCOVERY_FAILED", error.code)
                assertFalse(error.toString().contains("SECRET_CANARY")); assertNull(error.cause)
            }
            assertEquals("INVALID_PACKAGE", ExtensionPackageException("SECRET_CANARY").code)
        } finally { directory.toFile().deleteRecursively() }
    }
    @Test fun `Kotlin consumer receives stable invocation attempt deadline and restricted secret lookup`() {
        val calls = mutableListOf<String>()
        val context = object : ActionExecutionContext {
            override val invocationId = "b74a45ca-1971-4fa2-b69e-22c685ea5e10"
            override val attempt = 2
            override val deadline = Instant.parse("2026-12-02T12:00:30Z")
            override fun secret(configurationFieldId: String): String { calls.add(configurationFieldId); return "TEST_SECRET" }
        }
        val value = BigDecimal("0.1000000000000000001")
        val result = executor.execute(context, emptyMap(), mapOf("value" to value))
        assertEquals(context.invocationId, result["invocation-id"])
        assertSame(value, result["value"])
        assertEquals(2, context.attempt)
        assertEquals(Instant.parse("2026-12-02T12:00:30Z"), context.deadline)
        assertEquals("TEST_SECRET", context.secret("credential"))
        assertEquals(listOf("credential"), calls)
    }
    @Test fun `JSON validation preserves exact numbers falsy null and shared JSON structures`() {
        val decimal = BigDecimal("12345678901234567890.1000000000000000001")
        val integer = BigInteger("123456789012345678901234567890")
        val shared = listOf(null, false, 0, "", decimal, integer)
        val input = mapOf("left" to shared, "right" to shared)
        JsonValues.validate(input)
        assertSame(decimal, (input["left"] as List<*>)[4])
        assertSame(integer, (input["left"] as List<*>)[5])
    }
    @Test fun `JSON validation rejects cycles unsupported keys objects and nonfinite numbers safely`() {
        val cycle = arrayListOf<Any?>(); cycle.add(cycle)
        val map = linkedMapOf<String, Any?>(); map["cycle"] = map
        for (value in listOf(cycle, map, mapOf(1 to "SECRET_CANARY"), Double.NaN, Double.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Instant.EPOCH, byteArrayOf(1), arrayOf(1), object { override fun toString() = "SECRET_CANARY" })) {
            val error = assertFailsWith<JsonValueException> { JsonValues.validate(value) }
            assertEquals("INVALID_JSON_VALUE", error.code)
            assertFalse(error.toString().contains("SECRET_CANARY")); assertNull(error.cause)
        }
    }
    @Test fun `JSON nesting at sixteen passes and seventeen fails`() {
        var value: Any? = "leaf"
        repeat(16) { value = listOf(value) }
        JsonValues.validate(value)
        assertEquals("JSON_DEPTH_LIMIT", assertFailsWith<JsonValueException> { JsonValues.validate(listOf(value)) }.code)
        assertFailsWith<JsonValueException> { JsonValues.validate(value, 10000) }
    }
}

class ThrowingPackageProvider : ExtensionPackageProvider {
    override fun packages(): List<ExtensionPackage> = throw IllegalStateException("SECRET_CANARY_PROVIDER_FAILURE")
}
