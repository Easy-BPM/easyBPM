package com.easy.bpm.service.process.tokens

import com.easy.bpm.enum.NodeType
import com.fasterxml.jackson.databind.JsonNode
import com.easy.bpm.service.process.EventBasedGatewayGraphValidator

/** Fails before model-2 admission when a process contains an executable node without an occurrence adapter. */
object OccurrenceGraphSupport {
    private val supportedTypes = setOf(
        NodeType.StartEvent, NodeType.MessageStartEvent, NodeType.EndEvent,
        NodeType.UserTask, NodeType.InclusiveGateway, NodeType.ExclusiveGateway, NodeType.ParallelGateway, NodeType.EventBasedGateway,
        NodeType.APITask, NodeType.ServiceTask, NodeType.AiTask, NodeType.AgentProcessCall, NodeType.CodeTask,
        NodeType.BusinessRuleTask, NodeType.TimerEvent, NodeType.MessageEvent,
        NodeType.MessageIntermediateCatchEvent, NodeType.MessageIntermediateThrowEvent,
        NodeType.ErrorBoundaryEvent, NodeType.CallActivity
    )

    fun requireSupported(definition: JsonNode) {
        try { EventBasedGatewayGraphValidator.validate(definition) }
        catch (error: IllegalArgumentException) { throw IllegalArgumentException("Invalid event-based gateway: ${error.message}") }
        val nodes = definition.path("nodes")
        if (!nodes.isArray || nodes.size() > 10000) throw IllegalArgumentException("Invalid process graph for occurrence execution")
        val unsupported = nodes.mapNotNull { node ->
            val raw = node.path("type").asText().take(64).ifBlank { "unknown" }
            val type = try { NodeType.fromString(raw) } catch (_: IllegalArgumentException) { null }
            if (type == null || type !in supportedTypes) type?.typeName ?: raw else null
        }
            .distinct().sorted()
        if (unsupported.isNotEmpty()) {
            throw IllegalArgumentException("Occurrence execution is unavailable for process node type(s): ${unsupported.joinToString(", ")}")
        }
    }
}
