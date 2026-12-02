package org.example.easybpm

import com.easy.bpm.extensions.sdk.*

/** Standalone approved example. No Spring/backend dependency and no per-package core code edit. */
class CustomerExtensionProvider : ExtensionPackageProvider {
    override fun packages() = listOf(ExtensionPackage(descriptor = ExtensionDescriptor(
        schemaVersion = 2, id = "org.example.customer", version = "1.0.0", name = "Customer example",
        description = "Typed customer transform example for local runtime validation.",
        actions = listOf(ActionDescriptor(
            id = "transform", name = "Transform customer", kind = "jvm",
            configuration = listOf(FieldDescriptor("prefix", "Display prefix", "string"), FieldDescriptor("credential", "Optional workspace credential", "secret-reference")),
            inputs = listOf(FieldDescriptor("customer", "Customer", "json", true), FieldDescriptor("amount", "Amount", "number", true), FieldDescriptor("enabled", "Enabled", "boolean", true)),
            outputs = listOf(FieldDescriptor("customer", "Customer", "json", true), FieldDescriptor("amount", "Amount", "number", true), FieldDescriptor("enabled", "Enabled", "boolean", true), FieldDescriptor("invocation-id", "Invocation ID", "string", true))
        ))
    ), executors = mapOf("transform" to CustomerTransformExecutor())))
}

class CustomerTransformExecutor : ActionExecutor {
    override fun execute(context: ActionExecutionContext, configuration: Map<String, Any?>, inputs: Map<String, Any?>): Map<String, Any?> {
        JsonValues.validate(configuration)
        JsonValues.validate(inputs)
        // A reference remains a reference in configuration. Only the restricted context resolves its declared field.
        if (configuration.containsKey("credential")) context.secret("credential")
        val customer = inputs["customer"]
        val transformed: Any? = if (customer is Map<*, *>) {
            val copy = LinkedHashMap<String, Any?>()
            customer.forEach { (key, value) -> copy[key as String] = value }
            val prefix = configuration["prefix"] as? String
            if (prefix != null) copy["display-label"] = prefix + (customer["name"] as? String ?: "")
            copy
        } else customer
        return linkedMapOf("customer" to transformed, "amount" to inputs["amount"], "enabled" to inputs["enabled"], "invocation-id" to context.invocationId)
    }
}
