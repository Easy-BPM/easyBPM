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
        failure("INVALID_CONFIGURATION") { contract.bounded(JsonNodeFactory.instance.numberNode(BigDecimal("1e131071")), 262_144) }
        failure("INVALID_CONFIGURATION") { contract.bounded(JsonNodeFactory.instance.numberNode(BigDecimal("1e-16384")), 262_144) }
        failure("INVALID_OUTPUT") { contract.validateOutputs(action, mapOf("customer" to Any(), "amount" to 0, "enabled" to false, "invocation-id" to "id")) }
        failure("INVALID_OUTPUT") { contract.validateOutputs(action, mapOf("customer" to null, "amount" to Double.NaN, "enabled" to false, "invocation-id" to "id")) }
    }
    @Test fun `PostgreSQL normalized numeric token length is bounded before inputs and outputs persist`() {
        val accepted = listOf("1e999", "-1e998", "1e-998", "-1e-997", "0e-998", "-0e-998", "0e1000", "-0e1000", "1.00e999")
        val rejected = listOf("1e1000", "-1e999", "1e-999", "-1e-998", "1.00e1000")
        for (literal in accepted) {
            contract.bounded(JsonNodeFactory.instance.numberNode(BigDecimal(literal)), 262_144)
            val result = contract.validateOutputs(action, mapOf("customer" to null, "amount" to BigDecimal(literal), "enabled" to false, "invocation-id" to "id"))
            assertEquals(0, BigDecimal(literal).compareTo(result.path("amount").decimalValue()))
        }
        for (literal in rejected) {
            failure("INVALID_CONFIGURATION") { contract.bounded(JsonNodeFactory.instance.numberNode(BigDecimal(literal)), 262_144) }
            failure("INVALID_OUTPUT") { contract.validateOutputs(action, mapOf("customer" to null, "amount" to BigDecimal(literal), "enabled" to false, "invocation-id" to "id")) }
        }
        // Tree conversion may normalize zero to scale zero. Validate the actual JSON node:
        // preserving a long zero fraction is rejected; normalization to numeric 0 is safe.
        for (literal in listOf("0e-999", "-0e-999")) {
            failure("INVALID_CONFIGURATION") { contract.bounded(JsonNodeFactory.instance.numberNode(BigDecimal(literal)), 262_144) }
            val result = contract.validateOutputs(action, mapOf("customer" to null, "amount" to BigDecimal(literal), "enabled" to false, "invocation-id" to "id"))
            assertEquals(0, result.path("amount").decimalValue().signum())
        }
        assertEquals(ExtensionJsonSupport.MAX_NORMALIZED_NUMBER_LENGTH, ExtensionJsonSupport.preciseMapper(mapper).factory.streamReadConstraints().maxNumberLength)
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
    @Test fun `numeric exponent array expansion uses the existing inclusive byte budgets`() {
        val values = mapper.createArrayNode().apply { repeat(261) { add(BigDecimal("1e999")) }; add("x".repeat(879)) }
        contract.bounded(values, 262_144)
        val over = values.deepCopy().also { it.set(261, JsonNodeFactory.instance.textNode("x".repeat(880))) }
        failure("PAYLOAD_LIMIT") { contract.bounded(over, 262_144) }
        val result = mapOf("customer" to List(261) { BigDecimal("1e999") } + listOf("x".repeat(880)), "amount" to 0, "enabled" to false, "invocation-id" to "id")
        failure("PAYLOAD_LIMIT") { contract.validateOutputs(action, result) }
        // Zero can shrink while another number expands; both compact and normalized
        // budgets are checked rather than adding only positive deltas.
        val mixed = mapper.createArrayNode().add(BigDecimal("0E+1000")).add(BigDecimal("1e999"))
        contract.bounded(mixed, 1004) // [0,<1000 digits>]
        failure("PAYLOAD_LIMIT") { contract.bounded(mixed, 1003) }
        contract.bounded(mapper.nodeFactory.numberNode(1.2f), 3)
        failure("PAYLOAD_LIMIT") { contract.bounded(mapper.nodeFactory.numberNode(1.2f), 2) }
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
    @Test fun `source variable references reject invalid Unicode but preserve exact valid names`() {
        for (name in listOf("bad\u0000name", "bad\ud800name", "bad\udfffname")) {
            failure("INVALID_CONFIGURATION") { contract.validateVariableReference(mapper.nodeFactory.textNode(name)) }
        }
        for (name in listOf("客户_é_😀'", " source variable ", "quoted'name", "x".repeat(255))) {
            contract.validateVariableReference(mapper.nodeFactory.textNode(name))
        }
        failure("INVALID_CONFIGURATION") { contract.validateVariableReference(mapper.nodeFactory.textNode("x".repeat(256))) }
        failure("INVALID_CONFIGURATION") { contract.validateVariableReference(mapper.nodeFactory.textNode(" ")) }
    }
}
