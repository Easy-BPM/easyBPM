package com.easy.bpm.extensions.runtime

import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.ObjectProvider
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.UUID

/** PENDING notifications and persisted outcomes recover after broker/backend/worker restarts. */
@Component
class ExtensionActionRecoveryService(private val store: ExtensionInvocationStore, private val application: ExtensionResultApplicationService,
    private val properties: ExtensionRuntimeProperties, private val rabbit: ObjectProvider<RabbitTemplate>) {
    @Scheduled(fixedDelayString = "\${easybpm.extensions.runtime.scan-delay-ms:1000}", initialDelayString = "\${easybpm.extensions.runtime.initial-delay-ms:1000}")
    fun scan() {
        if (!properties.enabled) return
        store.expire()
        for (value in store.recoverable()) {
            try { if (value.state == "PENDING") dispatch(value.id, value.attempt) else application.apply(value.id) }
            catch (_: Exception) { /* Durable row remains eligible; no arbitrary exception payload is logged. */ }
        }
    }
    fun dispatch(id: UUID, attempt: Int) {
        if (!properties.enabled) return
        val value = store.get(id) ?: return
        if (!value.active || value.state != "PENDING" || value.attempt != attempt) return
        try {
            rabbit.ifAvailable { it.convertAndSend("bpm.exchange", "extension.action.request", mapOf("protocolVersion" to 1, "invocationId" to id.toString(), "attempt" to attempt)) }
            store.dispatched(id, attempt)
        } catch (_: Exception) { /* Broker failure cannot erase the committed pending invocation. */ }
    }
}
