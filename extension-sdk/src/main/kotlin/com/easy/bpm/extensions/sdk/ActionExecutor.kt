package com.easy.bpm.extensions.sdk

import java.time.Instant

/** Stable external idempotency key and attempt context. This is not a security sandbox. */
interface ActionExecutionContext {
    val invocationId: String
    val attempt: Int
    val deadline: Instant

    /** Resolve only a declared configuration secret-reference field; never log or return the resolved value. */
    fun secret(configurationFieldId: String): String
}

fun interface ActionExecutor {
    fun execute(context: ActionExecutionContext, configuration: Map<String, Any?>, inputs: Map<String, Any?>): Map<String, Any?>
}

interface ExtensionPackageProvider {
    fun packages(): List<ExtensionPackage>
}

data class ExtensionPackage @JvmOverloads constructor(
    val runtimeApiVersion: Int = 1,
    val descriptor: ExtensionDescriptor,
    val executors: Map<String, ActionExecutor>
)
