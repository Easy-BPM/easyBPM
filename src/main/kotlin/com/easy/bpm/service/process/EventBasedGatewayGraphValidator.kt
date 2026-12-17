package com.easy.bpm.service.process

import com.fasterxml.jackson.databind.JsonNode

/** Structural subset supported by EasyBPM's exclusive, non-instantiating event race. */
object EventBasedGatewayGraphValidator {
    private val catchTypes = setOf("MessageIntermediateCatchEvent", "TimerEvent")

    fun validate(definition: JsonNode) {
        val nodes = definition.path("nodes")
        val flows = definition.path("flows")
        if (!nodes.isArray || !flows.isArray) return
        val byId = nodes.associateBy { it.path("id").asText() }
        val typedFlows = flows.map { flow ->
            Flow(flow.path("id").asText(), (flow.get("from") ?: flow.path("source")).asText(),
                (flow.get("to") ?: flow.path("target")).asText(), flow.get("condition"))
        }

        nodes.filter { it.path("type").asText() == "EventBasedGateway" }.forEach { gateway ->
            val id = gateway.path("id").asText()
            require(gateway.path("eventGatewayType").asText("Exclusive") == "Exclusive") {
                "Event-based gateway $id supports only Exclusive mode"
            }
            require(!gateway.path("instantiate").asBoolean(false)) {
                "Event-based gateway $id does not support process instantiation"
            }
            require(!gateway.hasNonNull("defaultFlowId")) {
                "Event-based gateway $id cannot define a default flow"
            }
            val incoming = typedFlows.filter { it.target == id }
            val outgoing = typedFlows.filter { it.source == id }
            require(incoming.size == 1) { "Event-based gateway $id must have exactly one incoming flow" }
            require(outgoing.size >= 2) { "Event-based gateway $id requires at least two outgoing event flows" }
            require(outgoing.map { it.target }.toSet().size == outgoing.size) {
                "Event-based gateway $id cannot target the same catch event more than once"
            }
            outgoing.forEach { flow ->
                require(flow.condition == null || flow.condition.isNull) {
                    "Event-based gateway $id outgoing flow ${flow.id} cannot have a condition"
                }
                val target = byId[flow.target]
                    ?: throw IllegalArgumentException("Event-based gateway $id flow ${flow.id} targets a missing node")
                val type = target.path("type").asText()
                require(type in catchTypes) {
                    "Event-based gateway $id flow ${flow.id} must target a message-catch or timer-catch event"
                }
                val targetIncoming = typedFlows.filter { it.target == flow.target }
                require(targetIncoming.size == 1 && targetIncoming.single().id == flow.id) {
                    "Event catch event ${flow.target} must have only the incoming flow from gateway $id"
                }
                require(typedFlows.count { it.source == flow.target } == 1) {
                    "Event catch event ${flow.target} must have exactly one outgoing flow"
                }
                validateCatch(target, id)
            }
        }
    }

    private fun validateCatch(node: JsonNode, gatewayId: String) {
        val id = node.path("id").asText()
        when (node.path("type").asText()) {
            "TimerEvent" -> {
                val timeout = node.path("properties").path("timeoutSeconds")
                require(timeout.isIntegralNumber && timeout.canConvertToLong() && timeout.asLong() > 0) {
                    "Timer catch event $id after event-based gateway $gatewayId requires a positive timeoutSeconds value"
                }
            }
            "MessageIntermediateCatchEvent" -> {
                val message = node.path("message")
                require(message.path("name").isTextual && message.path("name").asText().isNotBlank()) {
                    "Message catch event $id after event-based gateway $gatewayId requires a message name"
                }
                val keys = message.path("correlationKeys")
                require(keys.isArray && keys.size() > 0 && keys[0].isTextual && keys[0].asText().isNotBlank()) {
                    "Message catch event $id after event-based gateway $gatewayId requires a correlation key"
                }
            }
        }
    }

    private data class Flow(val id: String, val source: String, val target: String, val condition: JsonNode?)
}
