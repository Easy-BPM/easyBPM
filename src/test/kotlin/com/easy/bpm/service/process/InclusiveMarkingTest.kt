package com.easy.bpm.service.process

import com.easy.bpm.service.process.tokens.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class InclusiveMarkingTest {
    private val flows = listOf(ExecutionFlow("a-j", "a", "j"), ExecutionFlow("b-j", "b", "j"), ExecutionFlow("loop", "b", "b"), ExecutionFlow("elsewhere", "other", "unrelated"))
    private fun token(node: String, flow: String? = null) = ExecutionToken(UUID.randomUUID(), node, flow, "ACTIVE")
    @Test fun `join waits for reachable branch and wakes when it ends elsewhere`() {
        val arrived = token("j", "a-j")
        assertTrue(InclusiveMarking.consumable("j", flows, listOf(arrived, token("b"))).isEmpty())
        assertEquals(listOf(arrived.id), InclusiveMarking.consumable("j", flows, listOf(arrived, token("unrelated"))))
    }
    @Test fun `one occurrence per marked flow is consumed and surplus remains`() {
        val a = token("j", "a-j"); val surplus = token("j", "a-j"); val b = token("j", "b-j")
        val selected = InclusiveMarking.consumable("j", flows, listOf(a, surplus, b))
        assertEquals(2, selected.size); assertTrue(b.id in selected)
        assertEquals(1, selected.count { it in listOf(a.id, surplus.id) })
    }
    @Test fun `cycles terminate and cancelled tokens do not block`() {
        val arrived = token("j", "a-j")
        assertEquals(listOf(arrived.id), InclusiveMarking.consumable("j", flows, listOf(arrived, token("b").copy(status="CANCELLED"))))
        assertTrue(InclusiveMarking.consumable("j", flows, listOf(arrived, token("b"))).isEmpty())
    }
    @Test fun `unstructured upstream waiting path conservatively blocks until it moves elsewhere`() {
        val graph = flows + listOf(ExecutionFlow("nested-b", "nested", "b"), ExecutionFlow("nested-end", "nested", "end"))
        val arrived = token("j", "a-j")
        assertTrue(InclusiveMarking.consumable("j", graph, listOf(arrived, token("nested").copy(status="WAITING"))).isEmpty())
        assertEquals(listOf(arrived.id), InclusiveMarking.consumable("j", graph, listOf(arrived, token("end"))))
    }
    @Test fun `unknown positions flows and duplicate occurrence identities reject safely`() {
        val arrived = token("j", "a-j")
        assertThrows(TokenLedgerException::class.java) { InclusiveMarking.consumable("j", flows, listOf(arrived, token("unknown"))) }
        assertThrows(TokenLedgerException::class.java) { InclusiveMarking.consumable("j", flows, listOf(arrived.copy(incomingFlowId="absent"))) }
        assertThrows(TokenLedgerException::class.java) { InclusiveMarking.consumable("j", flows, listOf(arrived, arrived)) }
    }
}
