package com.easy.bpm.extensions.sdk

/** Version 1 describes HTTP authoring metadata; version 2 describes trusted JVM actions. No code or credential value is carried here. */
data class ExtensionDescriptor @JvmOverloads constructor(
    val schemaVersion: Int = 1,
    val id: String,
    val version: String,
    val name: String,
    val description: String? = null,
    val actions: List<ActionDescriptor> = emptyList()
)

data class ActionDescriptor @JvmOverloads constructor(
    val id: String,
    val name: String,
    val description: String? = null,
    val kind: String = "http",
    val configuration: List<FieldDescriptor> = emptyList(),
    val inputs: List<FieldDescriptor> = emptyList(),
    val outputs: List<FieldDescriptor> = emptyList()
)

data class FieldDescriptor @JvmOverloads constructor(
    val id: String,
    val label: String,
    val type: String,
    val required: Boolean = false,
    val help: String? = null
)

data class ValidationIssue(val path: String, val code: String, val message: String)
