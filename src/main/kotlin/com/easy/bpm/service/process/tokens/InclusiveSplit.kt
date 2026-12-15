package com.easy.bpm.service.process.tokens

data class InclusiveBranch(val id: String, val source: String, val target: String, val condition: String? = null)

/** Pure selection; the runtime owns expression evaluation and commits only the complete result. */
object InclusiveSplit {
    fun select(gateway: String, branches: List<InclusiveBranch>, defaultFlow: String? = null, evaluate: (String) -> Boolean): List<InclusiveBranch> {
        if (!validTokenIdentifier(gateway) || branches.isEmpty() || branches.size > 1000 || branches.map { it.id }.toSet().size != branches.size ||
            branches.any { !validTokenIdentifier(it.id) || !validTokenIdentifier(it.target) || it.source != gateway } ||
            (defaultFlow != null && branches.none { it.id == defaultFlow })) throw TokenLedgerException("INVALID_GRAPH")
        val selected = try { branches.filter { it.id != defaultFlow && (it.condition.isNullOrBlank() || evaluate(it.condition)) } }
        catch (_: Exception) { throw TokenLedgerException("CONDITION_FAILED") }
        if (selected.isNotEmpty()) return selected
        return defaultFlow?.let { id -> listOf(branches.single { it.id == id }) } ?: throw TokenLedgerException("NO_ROUTE")
    }
}
