package com.easy.bpm.extensions.sdk

/** Deterministic validation, capped at 100 diagnostics and 100 entries per collection. */
object ExtensionValidator {
    private val extensionId = Regex("[a-z][a-z0-9]*(?:[.-][a-z0-9]+)+")
    private val localId = Regex("[a-z][a-z0-9]*(?:[-_][a-z0-9]+)*")
    private val versionPattern = Regex("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)")
    private val types = setOf("string", "number", "boolean", "json", "secret-reference")

    @JvmStatic fun isExtensionId(value: String) = value.length <= 128 && extensionId.matches(value)
    @JvmStatic fun versionParts(value: String): List<Int>? {
        if (value.length > 32 || !versionPattern.matches(value)) return null
        return value.split('.').map { it.toIntOrNull() ?: return null }
    }

    @JvmStatic fun validate(descriptor: ExtensionDescriptor): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        fun issue(path: String, code: String) {
            if (issues.size < 100) issues.add(ValidationIssue(path, code, "Descriptor constraint violated"))
        }
        fun text(value: String?, path: String, max: Int, required: Boolean = false) {
            if (required && value.isNullOrBlank()) issue(path, "REQUIRED_FIELD")
            if (value != null && value.length > max) issue(path, "LIMIT_EXCEEDED")
        }
        fun id(value: String, path: String) {
            if (value.length > 64 || !localId.matches(value)) issue(path, "INVALID_ID")
        }
        fun fields(fields: List<FieldDescriptor>, path: String, secretsAllowed: Boolean) {
            if (fields.size > 100) issue(path, "LIMIT_EXCEEDED")
            val seen = mutableSetOf<String>()
            fields.take(100).forEachIndexed { index, field ->
                val at = "$path[$index]"
                id(field.id, "$at.id")
                if (!seen.add(field.id)) issue("$at.id", "DUPLICATE_ID")
                text(field.label, "$at.label", 120, true)
                text(field.help, "$at.help", 2000)
                if (field.type !in types) issue("$at.type", "INVALID_FIELD_TYPE")
                if (field.type == "secret-reference" && !secretsAllowed) issue("$at.type", "SECRET_REFERENCE_NOT_ALLOWED")
            }
        }
        if (descriptor.schemaVersion !in 1..2) issue("schemaVersion", "INVALID_SCHEMA_VERSION")
        if (!isExtensionId(descriptor.id)) issue("id", "INVALID_ID")
        if (versionParts(descriptor.version) == null) issue("version", "INVALID_VERSION")
        text(descriptor.name, "name", 120, true)
        text(descriptor.description, "description", 2000)
        if (descriptor.actions.isEmpty()) issue("actions", "REQUIRED_FIELD")
        if (descriptor.actions.size > 100) issue("actions", "LIMIT_EXCEEDED")
        val seen = mutableSetOf<String>()
        descriptor.actions.take(100).forEachIndexed { index, action ->
            val at = "actions[$index]"
            id(action.id, "$at.id")
            if (!seen.add(action.id)) issue("$at.id", "DUPLICATE_ID")
            text(action.name, "$at.name", 120, true)
            text(action.description, "$at.description", 2000)
            val expectedKind = if (descriptor.schemaVersion == 2) "jvm" else "http"
            if (action.kind != expectedKind) issue("$at.kind", "INVALID_ACTION_KIND")
            fields(action.configuration, "$at.configuration", true)
            fields(action.inputs, "$at.inputs", false)
            fields(action.outputs, "$at.outputs", false)
        }
        return issues.toList()
    }
}
