package com.easy.bpm.extensions.runtime

import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.repository.variable.ProcessVariableRepository
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

@Component
class ExtensionEntryService(private val contract: ExtensionRuntimeContract, private val installed: InstalledExtensionPackages,
    private val store: ExtensionInvocationStore, private val variables: ProcessVariableRepository, private val mapper: ObjectMapper,
    private val recovery: ObjectProvider<ExtensionActionRecoveryService>, private val properties: ExtensionRuntimeProperties,
    private val bindings: ExtensionDefinitionBindings) {
    fun enter(instance: ProcessInstance, node: JsonNode) {
        enter(instance, node, null, null)
    }

    fun enter(instance: ProcessInstance, node: JsonNode, token: UUID?, operation: UUID?) {
        val config = node.path("config").path("extensionInvocation")
        if (!properties.enabled) throw ExtensionRuntimeException("RUNTIME_DISABLED")
        var failure: String? = null
        var fingerprint = "unavailable"
        val snapshot = try {
            val pinned = bindings.get(instance.processDefinition.id, node.path("id").asText()) ?: throw ExtensionRuntimeException("INVALID_CONFIGURATION")
            fingerprint = pinned.fingerprint
            val action = pinned.descriptor.actions.singleOrNull { it.id == config.path("actionId").asText() } ?: throw ExtensionRuntimeException("INVALID_CONFIGURATION")
            // Validate/bound bindings before building a query, and read only variables this
            // invocation actually binds. Unrelated legacy values retain their existing policy.
            contract.snapshot(config, null, action)
            val names = config.path("inputs").filter { it.path("source").asText() == "variable" }.map { it.path("value").asText() }.toSet()
            val snapshot = contract.snapshot(config, store.variableSnapshot(instance.id, names), action)
            val current = installed.find(config.path("extensionId").asText(), config.path("extensionVersion").asText())
            if (current == null) failure = "PACKAGE_UNAVAILABLE"
            else if (installed.fingerprint(current.descriptor) != fingerprint) failure = "PACKAGE_MISMATCH"
            snapshot
        } catch (error: ExtensionRuntimeException) {
            failure = error.code
            mapper.createObjectNode().put("timeoutSeconds", 30)
        }
        val value = store.create(instance.id, node.path("id").asText(), config, snapshot, fingerprint, failure, token, operation)
        if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() { recovery.ifAvailable { it.dispatch(value.id, value.attempt) } }
        })
    }
}
