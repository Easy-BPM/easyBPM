package org.example.easybpm

import com.easy.bpm.extensions.sdk.*
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URLClassLoader
import java.time.Instant
import kotlin.test.*

class CustomerExtensionPackageTest {
    /** Provider class is loaded from the actual built JAR, not from test/main output folders. */
    @Test fun `separate JAR discovered through service loader executes typed action`() {
        val jar = java.io.File(System.getProperty("extension.example.jar"))
        assertTrue(jar.isFile)
        val sdkLoader = ExtensionPackageProvider::class.java.classLoader
        val isolated = object : URLClassLoader(arrayOf(jar.toURI().toURL()), sdkLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (!name.startsWith("org.example.easybpm.")) return super.loadClass(name, resolve)
                synchronized(getClassLoadingLock(name)) {
                    val type = findLoadedClass(name) ?: findClass(name)
                    if (resolve) resolveClass(type)
                    return type
                }
            }
            override fun getResources(name: String): java.util.Enumeration<java.net.URL> =
                if (name == "META-INF/services/${ExtensionPackageProvider::class.java.name}") findResources(name) else super.getResources(name)
        }
        isolated.use { loader ->
            val providers = java.util.ServiceLoader.load(ExtensionPackageProvider::class.java, loader).toList()
            assertEquals(1, providers.size)
            assertSame(loader, providers.single().javaClass.classLoader)
            val installed = ExtensionPackages.discover(loader).single()
            assertEquals("org.example.customer", installed.descriptor.id)
            assertEquals("1.0.0", installed.descriptor.version)
            assertEquals(2, installed.descriptor.schemaVersion)
            assertEquals(setOf("transform"), installed.executors.keys)
            val secretCalls = mutableListOf<String>()
            val context = object : ActionExecutionContext {
                override val invocationId = "same-stable-invocation"
                override val attempt = 2
                override val deadline = Instant.parse("2026-12-02T12:00:30Z")
                override fun secret(configurationFieldId: String): String { secretCalls.add(configurationFieldId); return "SECRET_CANARY" }
            }
            val amount = BigDecimal("12345678901234567890.1000000000000000001")
            val customer = mapOf("name" to "Ana", "empty" to "", "nested" to listOf(null, false, 0, BigInteger("123456789012345678901234567890")))
            val result = installed.executors.getValue("transform").execute(context, mapOf("prefix" to "Customer: ", "credential" to "@secret:DEMO"), mapOf("customer" to customer, "amount" to amount, "enabled" to false))
            JsonValues.validate(result)
            assertSame(amount, result["amount"])
            assertEquals(false, result["enabled"])
            assertEquals("same-stable-invocation", result["invocation-id"])
            assertEquals(customer + ("display-label" to "Customer: Ana"), result["customer"])
            assertEquals(listOf("credential"), secretCalls)
            assertFalse(result.toString().contains("SECRET_CANARY"))
            val noSecret = installed.executors.getValue("transform").execute(context, emptyMap(), mapOf("customer" to null, "amount" to 0, "enabled" to true))
            assertNull(noSecret["customer"]); assertEquals(0, noSecret["amount"]); assertEquals(true, noSecret["enabled"])
            assertEquals(listOf("credential"), secretCalls)
        }
    }
}
