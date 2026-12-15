package com.easy.bpm.service.process

import com.easy.bpm.service.process.tokens.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class InclusiveSplitTest {
    @Test fun `PostgreSQL incompatible identifiers reject but Unicode identifiers remain valid`() {
        for (invalid in listOf("bad\u0000name", "bad\uD800", "bad\uDC00")) {
            assertThrows(TokenLedgerException::class.java) { InclusiveSplit.select("g", listOf(InclusiveBranch(invalid, "g", "target"))) { true } }
        }
        assertEquals("客户😀", InclusiveSplit.select("g", listOf(InclusiveBranch("客户😀", "g", "target"))) { true }.single().id)
    }
    private val branches = listOf(InclusiveBranch("a", "g", "a", "yes"), InclusiveBranch("b", "g", "b", "no"), InclusiveBranch("d", "g", "d", "NEVER_EVALUATE"))
    @Test fun `one and all selected default ignored until no match`() {
        assertEquals(listOf("a"), InclusiveSplit.select("g", branches, "d") { it == "yes" }.map { it.id })
        assertEquals(listOf("a", "b"), InclusiveSplit.select("g", branches, "d") { true }.map { it.id })
        assertEquals(listOf("d"), InclusiveSplit.select("g", branches, "d") { assertNotEquals("NEVER_EVALUATE", it); false }.map { it.id })
        assertEquals(listOf("u"), InclusiveSplit.select("g", listOf(InclusiveBranch("u", "g", "u"))) { fail("Unconditional flow evaluated") }.map { it.id })
    }
    @Test fun `no route malformed graph and expression errors are controlled and atomic`() {
        assertEquals("NO_ROUTE", assertThrows(TokenLedgerException::class.java) { InclusiveSplit.select("g", branches) { false } }.code)
        assertEquals("INVALID_GRAPH", assertThrows(TokenLedgerException::class.java) { InclusiveSplit.select("g", branches, "missing") { true } }.code)
        val error = assertThrows(TokenLedgerException::class.java) { InclusiveSplit.select("g", branches) { if(it == "yes") true else throw IllegalArgumentException("SECRET_CANARY") } }
        assertEquals("CONDITION_FAILED", error.code); assertFalse(error.toString().contains("SECRET_CANARY")); assertNull(error.cause)
    }
}
