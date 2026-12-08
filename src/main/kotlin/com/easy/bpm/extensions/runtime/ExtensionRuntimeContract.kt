package com.easy.bpm.extensions.runtime

import com.easy.bpm.extensions.sdk.*
import com.fasterxml.jackson.databind.*
import com.fasterxml.jackson.databind.node.ObjectNode
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import jakarta.annotation.PreDestroy

class ExtensionRuntimeException(val code: String) : RuntimeException("Extension action failed: $code")

@Component
class ExtensionRuntimeProperties(
    @Value("\${easybpm.extensions.runtime.enabled:false}") val enabled: Boolean = false,
    @Value("\${easybpm.extensions.runtime.concurrency:4}") val concurrency: Int = 4,
    @Value("\${easybpm.extensions.runtime.admission-wait-seconds:120}") val admissionWaitSeconds: Int = 120
) { init { require(concurrency in 1..32 && admissionWaitSeconds in 1..600) { "Invalid extension runtime capacity configuration" } } }

@Component
class InstalledExtensionPackages(private val mapper: ObjectMapper,
    @Value("\${easybpm.extensions.directory:}") directory: String = "") {
    private val actionPacks = try {
        val root = Path.of(directory.ifEmpty { "./extensions" })
        if (directory.isNotEmpty() && !Files.exists(root, NOFOLLOW_LINKS)) throw ActionPackException("PACK_DIRECTORY_INVALID")
        ActionPacks.open(root)
    } catch (error: ActionPackException) { throw error }
        catch (_: Exception) { throw ActionPackException("PACK_DIRECTORY_INVALID") }
    private val installed = try {
        ExtensionPackages.validate(ExtensionPackages.discover() + actionPacks.packages()).also { packages ->
            packages.filter { it.descriptor.schemaVersion == 2 }.forEach {
                ExtensionJsonSupport.validate(mapper.valueToTree(it.descriptor), 1_048_576, mapper)
            }
        }
    } catch (error: Throwable) { actionPacks.close(); throw error }
    @PreDestroy fun close() = actionPacks.close()
    fun packages(): List<ExtensionPackage> = installed
    fun find(id: String, version: String): ExtensionPackage? = installed.firstOrNull { it.descriptor.id == id && it.descriptor.version == version }
    fun fingerprint(descriptor: ExtensionDescriptor): String {
        fun canonical(node: JsonNode): JsonNode = when {
            node.isObject -> mapper.createObjectNode().also { target -> node.fieldNames().asSequence().sorted().forEach { target.set<JsonNode>(it, canonical(node[it])) } }
            node.isArray -> mapper.createArrayNode().also { target -> node.forEach { target.add(canonical(it)) } }
            else -> node
        }
        return MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(canonical(mapper.valueToTree(descriptor)))).joinToString("") { "%02x".format(it) }
    }
}

/** All validation errors are predefined codes; payloads and executor exceptions are never diagnostic data. */
@Component
class ExtensionRuntimeContract(private val installed: InstalledExtensionPackages, private val mapper: ObjectMapper, private val properties: ExtensionRuntimeProperties) {
    private fun fail(code: String = "INVALID_CONFIGURATION"): Nothing = throw ExtensionRuntimeException(code)
    private fun keys(node: JsonNode, allowed: Set<String>) { if (!node.isObject || node.fieldNames().asSequence().any { it !in allowed }) fail() }
    private fun array(node: JsonNode): JsonNode { if (!node.isArray || node.size() > 100) fail(); return node }
    fun action(config: JsonNode): Pair<ExtensionPackage, ActionDescriptor> {
        if (!properties.enabled) fail("RUNTIME_DISABLED")
        val id = config.path("extensionId")
        val version = config.path("extensionVersion")
        val action = config.path("actionId")
        if (!id.isTextual || !ExtensionValidator.isExtensionId(id.asText()) || !version.isTextual || ExtensionValidator.versionParts(version.asText()) == null || !action.isTextual) fail()
        val pack = installed.find(id.asText(), version.asText()) ?: fail("PACKAGE_UNAVAILABLE")
        val descriptor = pack.descriptor
        if (descriptor.schemaVersion != 2) fail()
        val entry = descriptor.actions.singleOrNull { it.id == action.asText() && it.kind == "jvm" } ?: fail("PACKAGE_UNAVAILABLE")
        return pack to entry
    }
    fun validateDeployment(node: JsonNode) {
        val config = node.path("config")
        if (!config.has("extensionInvocation")) return
        if (node.path("type").asText() != "ServiceTask" || config.size() != 1) fail()
        snapshot(config["extensionInvocation"], null)
    }
    /** With variables=null variable references are structurally checked, but values bind at actual entry. */
    fun snapshot(config: JsonNode, variables: Map<String, JsonNode>?, pinnedAction: ActionDescriptor? = null): ObjectNode {
        keys(config, setOf("extensionId", "extensionVersion", "actionId", "configuration", "inputs", "outputs", "timeoutSeconds"))
        val action = pinnedAction ?: action(config).second
        val timeout = config.get("timeoutSeconds")
        if (timeout != null && (!timeout.isIntegralNumber || !timeout.canConvertToInt() || timeout.asInt() !in 1..120)) fail()
        val configuration = config.get("configuration") ?: mapper.createObjectNode()
        validateTyped(action.configuration, configuration)
        val inputs = mapper.createObjectNode()
        val bindings = config.get("inputs") ?: mapper.createArrayNode()
        val seen = HashSet<String>()
        for (binding in array(bindings)) {
            keys(binding, setOf("targetName", "source", "value"))
            val target = binding.path("targetName")
            if (!target.isTextual || !seen.add(target.asText())) fail()
            val field = action.inputs.singleOrNull { it.id == target.asText() } ?: fail()
            val value = when (binding.path("source").asText()) {
                "static" -> binding.get("value") ?: fail()
                "variable" -> {
                    validateVariableReference(binding.path("value"))
                    if (variables == null) null else variables[binding.path("value").asText()] ?: fail()
                }
                else -> fail()
            }
            if (value != null) { validateValue(field, value); inputs.set<JsonNode>(field.id, value) }
        }
        if (action.inputs.any { it.required && it.id !in seen }) fail()
        val outputs = config.get("outputs") ?: mapper.createArrayNode()
        val targets = HashSet<String>(); val sources = HashSet<String>()
        for (binding in array(outputs)) {
            keys(binding, setOf("sourceName", "targetVariable"))
            if (!binding.path("sourceName").isTextual || !binding.path("targetVariable").isTextual) fail()
            val source = binding.path("sourceName").asText(); val target = binding.path("targetVariable").asText()
            if (target.isBlank() || target.length > 255 || !targets.add(target) || !sources.add(source) || action.outputs.none { it.id == source }) fail()
        }
        val snapshot = mapper.createObjectNode().apply {
            set<JsonNode>("configuration", configuration); set<JsonNode>("inputs", inputs); set<JsonNode>("outputs", outputs)
            set<JsonNode>("outputSchema", mapper.valueToTree(action.outputs))
            put("timeoutSeconds", timeout?.asInt() ?: 30)
        }
        bounded(snapshot, 1_048_576)
        return snapshot
    }
    /** Source names become JDBC parameters and are not retained in the materialized input map. */
    fun validateVariableReference(value: JsonNode) {
        if (!value.isTextual || value.asText().isBlank() || value.asText().length > 255) fail()
        bounded(value, 262_144)
    }
    fun validateTyped(fields: List<FieldDescriptor>, values: JsonNode, output: Boolean = false) {
        if (!values.isObject || values.size() > 100 || values.fieldNames().asSequence().any { name -> fields.none { it.id == name } }) fail(if (output) "INVALID_OUTPUT" else "INVALID_CONFIGURATION")
        for (field in fields) {
            val value = values.get(field.id)
            if (value == null) { if (field.required) fail(if (output) "INVALID_OUTPUT" else "INVALID_CONFIGURATION") }
            else try { validateValue(field, value) } catch (error: ExtensionRuntimeException) { if (error.code == "PAYLOAD_LIMIT") throw error else fail(if (output) "INVALID_OUTPUT" else "INVALID_CONFIGURATION") }
        }
    }
    private fun validateValue(field: FieldDescriptor, value: JsonNode) {
        val valid = when (field.type) {
            "string" -> value.isTextual
            "number" -> value.isNumber && value.asText() !in setOf("NaN", "Infinity", "-Infinity")
            "boolean" -> value.isBoolean
            "json" -> true
            "secret-reference" -> value.isTextual && value.asText().matches(Regex("@secret:[A-Za-z][A-Za-z0-9_-]{1,99}"))
            else -> false
        }
        if (!valid) fail()
        bounded(value, 262_144)
    }
    fun validateOutputs(action: ActionDescriptor, result: Map<String, Any?>): JsonNode {
        try { JsonValues.validate(result) } catch (error: JsonValueException) { fail(if (error.code == "JSON_DEPTH_LIMIT") "PAYLOAD_LIMIT" else "INVALID_OUTPUT") }
        val node = try { mapper.valueToTree<JsonNode>(result) } catch (_: Exception) { fail("INVALID_OUTPUT") }
        validateTyped(action.outputs, node, true)
        bounded(node, 524_288)
        return node
    }
    fun bounded(value: JsonNode, maxBytes: Int) {
        ExtensionJsonSupport.validate(value, maxBytes, mapper)
    }
}

/** JSONB compatibility is checked before JDBC casts, including descriptor metadata and object keys. */
object ExtensionJsonSupport {
    /** Matches the bounded JSON readers used after PostgreSQL expands exponent notation. */
    const val MAX_NORMALIZED_NUMBER_LENGTH = 1000

    fun preciseMapper(source: ObjectMapper): ObjectMapper = source.copy().apply {
        enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
        factory.setStreamReadConstraints(factory.streamReadConstraints().rebuild().maxNumberLength(MAX_NORMALIZED_NUMBER_LENGTH).build())
    }

    fun validate(value: JsonNode, maxBytes: Int, mapper: ObjectMapper) {
        fun fail(code: String = "INVALID_CONFIGURATION"): Nothing = throw ExtensionRuntimeException(code)
        var normalizationDelta = 0L
        fun text(value: String) {
            var i = 0
            while (i < value.length) {
                val c = value[i]
                if (c == '\u0000') fail()
                if (Character.isHighSurrogate(c)) { if (++i >= value.length || !Character.isLowSurrogate(value[i])) fail() }
                else if (Character.isLowSurrogate(c)) fail()
                i++
            }
        }
        fun depth(node: JsonNode, level: Int) {
            if (level > 16 || node.isPojo || node.isBinary || node.isMissingNode) fail("PAYLOAD_LIMIT")
            if (node.isTextual) text(node.asText())
            if (node.isObject) node.fieldNames().forEachRemaining(::text)
            if (node.isNumber) {
                // Match the numeric literal actually sent to JSONB; FloatNode.decimalValue()
                // can expose binary floating digits absent from its serialized JSON literal.
                val literal = try { mapper.writeValueAsString(node) } catch (_: Exception) { fail() }
                val number = try { java.math.BigDecimal(literal) } catch (_: Exception) { fail() }
                if (number.precision().toLong() - number.scale().toLong() > 131072 || number.scale() > 16383) fail()
                // JSONB writes numbers in plain notation. Validate that representation without
                // allocating an expanded string (e.g. 1E+1000 would become 1001 digits).
                // Zero with negative scale normalizes to one digit; positive scale is retained.
                val integerDigits = if (number.signum() == 0) 1L else maxOf(1L, number.precision().toLong() - number.scale().toLong())
                val fractionCharacters = if (number.scale() > 0) 1L + number.scale().toLong() else 0L
                val signCharacters = if (number.signum() < 0) 1L else 0L
                val normalizedLength = integerDigits + fractionCharacters + signCharacters
                if (normalizedLength > MAX_NORMALIZED_NUMBER_LENGTH) fail()
                normalizationDelta += normalizedLength - literal.length.toLong()
            }
            node.elements().forEachRemaining { depth(it, level + 1) }
        }
        depth(value, 0)
        val compactBytes = mapper.writeValueAsBytes(value).size.toLong()
        // Bound the normalized representation too: many short exponent tokens must not
        // expand into an oversized JSONB record even though each token is readable.
        if (compactBytes > maxBytes || compactBytes + normalizationDelta > maxBytes) fail("PAYLOAD_LIMIT")
    }
}
