package com.easy.bpm.service.process.tokens

import java.util.UUID

data class ExecutionToken(val id: UUID, val nodeId: String, val incomingFlowId: String?, val status: String)
data class ExecutionFlow(val id: String, val source: String, val target: String)

internal fun validTokenIdentifier(value: String): Boolean {
    if (value.isBlank() || value.length > 255) return false
    return validPostgresText(value)
}

internal fun validPostgresText(value: String): Boolean {
    var index = 0
    while (index < value.length) {
        val char = value[index]
        if (char == '\u0000') return false
        if (Character.isHighSurrogate(char)) {
            if (index + 1 == value.length || !Character.isLowSurrogate(value[index + 1])) return false
            index++
        } else if (Character.isLowSurrogate(char)) return false
        index++
    }
    return true
}

/** Pure nonlocal join decision. The caller supplies one process scope's durable live marking. */
object InclusiveMarking {
    fun consumable(join: String, flows: List<ExecutionFlow>, tokens: List<ExecutionToken>): List<UUID> {
        if (!validTokenIdentifier(join) || flows.any { !validTokenIdentifier(it.id) || !validTokenIdentifier(it.source) || !validTokenIdentifier(it.target) } || flows.map { it.id }.toSet().size != flows.size)
            throw TokenLedgerException("INVALID_GRAPH")
        val nodes = flows.flatMap { listOf(it.source, it.target) }.toSet()
        if (join !in nodes || tokens.map { it.id }.toSet().size != tokens.size || tokens.any { it.nodeId !in nodes || it.status !in setOf("ACTIVE", "WAITING", "CONSUMED", "CANCELLED") })
            throw TokenLedgerException("INVALID_MARKING")
        if (tokens.any { token -> token.incomingFlowId != null && flows.none { it.id == token.incomingFlowId && it.target == token.nodeId } })
            throw TokenLedgerException("INVALID_ARRIVAL")
        val incoming = flows.filter { it.target == join }
        val arrivals = tokens.filter { it.nodeId == join && it.status in setOf("ACTIVE", "WAITING") }
        if (arrivals.any { token -> incoming.none { it.id == token.incomingFlowId } }) throw TokenLedgerException("INVALID_ARRIVAL")
        if (arrivals.isEmpty()) return emptyList()
        val selected = incoming.mapNotNull { flow -> arrivals.filter { it.incomingFlowId == flow.id }.minByOrNull { it.id.toString() } }
        if (selected.isEmpty()) return emptyList()
        val marked = selected.map { it.incomingFlowId }.toSet()
        val missingSources = incoming.filter { it.id !in marked }.map { it.source }.toSet()
        val outgoing = flows.groupBy { it.source }
        for (token in tokens.filter { it.nodeId != join && it.status in setOf("ACTIVE", "WAITING") }) {
            val pending = ArrayDeque<String>(); pending.add(token.nodeId)
            val visited = HashSet<String>()
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                if (node == join || !visited.add(node)) continue
                if (node in missingSources) return emptyList()
                outgoing[node].orEmpty().forEach { pending.add(it.target) }
            }
        }
        return selected.map { it.id }
    }
}
