package com.easy.bpm.extensions

import com.easy.bpm.extensions.runtime.*
import com.easy.bpm.extensions.sdk.*
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.*

class ExtensionRuntimeContractTest {
    private val mapper = ObjectMapper()
    private val packages = InstalledExtensionPackages(mapper)
    private val contract = ExtensionRuntimeContract(packages, mapper, ExtensionRuntimeProperties(true))
    private val action = packages.find("org.example.customer", "1.0.0")!!.descriptor.actions.single()
    private fun failure(expected: String, operation: () -> Unit) = assertEquals(expected, assertFailsWith<ExtensionRuntimeException> { operation() }.code)

    @Test fun `strict typed config outputs and PostgreSQL compatible JSON validation`() {
        contract.validateTyped(listOf(FieldDescriptor("v", "Value", "json", true)), mapper.readTree("""{"v":{"zero":0,"off":false,"empty":"","null":null,"text":"olá"}}"""))
        failure("INVALID_CONFIGURATION") { contract.validateTyped(listOf(FieldDescriptor("v", "Value", "number", true)), mapper.readTree("""{"v":"0"}""")) }
        failure("INVALID_OUTPUT") { contract.validateOutputs(action, mapOf("customer" to mapOf("text" to "x\u0000y"), "amount" to 0, "enabled" to false, "invocation-id" to "id")) }
        failure("INVALID_OUTPUT") { contract.validateOutputs(action, mapOf("customer" to mapOf("text" to "\ud800"), "amount" to 0, "enabled" to false, "invocation-id" to "id")) }
        failure("INVALID_OUTPUT") { contract.validateOutputs(action, mapOf("customer" to null, "amount" to BigDecimal("1e131072"), "enabled" to false, "invocation-id" to "id")) }
        contract.bounded(JsonNodeFactory.instance.numberNode(BigDecimal("1e131071")), 262_144)
        failure("INVALID_CONFIGURATION") { contract.bounded(JsonNodeFactory.instance.numberNode(BigDecimal("1e-16384")), 262_144) }
        failure("INVALID_OUTPUT") { contract.validateOutputs(action, mapOf("customer" to Any(), "amount" to 0, "enabled" to false, "invocation-id" to "id")) }
        failure("INVALID_OUTPUT") { contract.validateOutputs(action, mapOf("customer" to null, "amount" to Double.NaN, "enabled" to false, "invocation-id" to "id")) }
    }
    @Test fun `inclusive byte depth and output map limits without truncation`() {
        val fields = listOf(FieldDescriptor("v", "Value", "string", true))
        contract.validateTyped(fields, mapper.createObjectNode().put("v", "é".repeat(131071))) // 262144 UTF8 bytes including JSON quotes.
        failure("PAYLOAD_LIMIT") { contract.validateTyped(fields, mapper.createObjectNode().put("v", "é".repeat(131071) + "a")) }
        var value: com.fasterxml.jackson.databind.JsonNode = mapper.nullNode()
        repeat(16) { value = mapper.createArrayNode().add(value) }
        contract.bounded(value, 262_144)
        failure("PAYLOAD_LIMIT") { contract.bounded(mapper.createArrayNode().add(value), 262_144) }
        val cycle = arrayListOf<Any?>(); cycle.add(cycle)
        failure("INVALID_OUTPUT") { contract.validateOutputs(action, mapOf("customer" to cycle, "amount" to 0, "enabled" to false, "invocation-id" to "id")) }
    }
    @Test fun `schema2 discovered but runtime disabled and malformed deployment configurations rejected safely`() {
        val disabled = ExtensionRuntimeContract(packages, mapper, ExtensionRuntimeProperties(false))
        failure("RUNTIME_DISABLED") { disabled.action(mapper.readTree("""{"extensionId":"org.example.customer","extensionVersion":"1.0.0","actionId":"transform"}""")) }
        failure("INVALID_CONFIGURATION") { contract.snapshot(mapper.readTree("""{"extensionId":"org.example.customer","extensionVersion":"1.0.0","actionId":"transform","configuration":{"credential":"literal-secret"}}"""), emptyMap()) }
        failure("PACKAGE_UNAVAILABLE") { contract.action(mapper.readTree("""{"extensionId":"org.missing","extensionVersion":"1.0.0","actionId":"transform"}""")) }
        val original = packages.find("org.example.customer", "1.0.0")!!.descriptor
        assertEquals(packages.fingerprint(original), packages.fingerprint(original.copy()))
        assertNotEquals(packages.fingerprint(original), packages.fingerprint(original.copy(name = "Changed")))
    }
}
