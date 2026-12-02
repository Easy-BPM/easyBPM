package com.easy.bpm.integration

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.extensions.runtime.*
import com.easy.bpm.messaging.RabbitPublisher
import com.easy.bpm.model.incident.IncidentStatus
import com.easy.bpm.repository.incident.IncidentRepository
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.service.process.ProcessService
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.web.server.ResponseStatusException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.*

@TestPropertySource(properties = ["easybpm.extensions.runtime.enabled=true", "easybpm.extensions.runtime.initial-delay-ms=86400000"])
class ExtensionInvocationIntegrationTest : IntegrationTestBase() {
    @MockitoBean lateinit var rabbit: RabbitPublisher
    @Autowired lateinit var service: ProcessService
    @Autowired lateinit var store: ExtensionInvocationStore
    @Autowired lateinit var apply: ExtensionResultApplicationService
    @Autowired lateinit var retry: ExtensionIncidentRetryService
    @Autowired lateinit var instances: ProcessInstanceRepository
    @Autowired lateinit var incidents: IncidentRepository
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var transactions: PlatformTransactionManager

    private fun xml(loop: Boolean = false, amount: String = "0.1000000000000000001", config: String = "{}"): String = """<?xml version="1.0"?><bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:easy="https://easybpm.local/bpmn/extensions"><bpmn:process id="jvm-${UUID.randomUUID()}">
      <bpmn:startEvent id="start"/><bpmn:serviceTask id="transform"><bpmn:extensionElements><easy:node><![CDATA[{"id":"transform","type":"ServiceTask","config":{"extensionInvocation":{"extensionId":"org.example.customer","extensionVersion":"1.0.0","actionId":"transform","configuration":$config,"inputs":[{"targetName":"customer","source":"static","value":{"name":"olá"}},{"targetName":"amount","source":"static","value":$amount},{"targetName":"enabled","source":"static","value":false}],"outputs":[{"sourceName":"amount","targetVariable":"resultAmount"},{"sourceName":"enabled","targetVariable":"resultEnabled"}],"timeoutSeconds":1}}}]]></easy:node></bpmn:extensionElements></bpmn:serviceTask><bpmn:endEvent id="end"/>
      <bpmn:sequenceFlow id="first" sourceRef="start" targetRef="transform"/><bpmn:sequenceFlow id="next" sourceRef="transform" targetRef="${if (loop) "transform" else "end"}"/>
      </bpmn:process></bpmn:definitions>"""
    private fun start(loop: Boolean = false): Pair<Long, ExtensionInvocation> {
        val definition = service.deployProcess(xml(loop))
        val process = service.startProcessInstance(definition.id)
        val value = jdbc.queryForObject("SELECT id FROM extension_invocation WHERE process_instance_id=? AND active=true", UUID::class.java, process.id)!!
        return process.id to store.get(value)!!
    }
    private fun outputs(value: ExtensionInvocation): JsonNode = mapper.createObjectNode().apply {
        set<JsonNode>("customer", mapper.createObjectNode().put("name", "olá")); put("amount", BigDecimal("0.1000000000000000001")); put("enabled", false); put("invocation-id", value.id.toString())
    }
    @Test fun `exact entry snapshot precision persisted success replay and loop reentry fence`() {
        val (process, first) = start(true)
        assertEquals(BigDecimal("0.1000000000000000001"), first.snapshot.path("inputs").path("amount").decimalValue())
        val claimed = store.claim(first.id, 1)!!
        assertNull(store.claim(first.id, 1))
        assertTrue(store.finish(first.id, 1, claimed.fence!!, outputs(first), null))
        assertFalse(store.finish(first.id, 1, claimed.fence!!, outputs(first), null))
        apply.apply(first.id)
        val secondId = jdbc.queryForObject("SELECT id FROM extension_invocation WHERE process_instance_id=? AND active=true", UUID::class.java, process)!!
        assertNotEquals(first.id, secondId)
        apply.apply(first.id)
        assertEquals(secondId, jdbc.queryForObject("SELECT id FROM extension_invocation WHERE process_instance_id=? AND active=true", UUID::class.java, process))
        assertTrue(store.get(first.id)!!.applied)
        assertEquals(BigDecimal("0.1000000000000000001"), BigDecimal(jdbc.queryForObject("SELECT value::text FROM process_variable WHERE process_instance_id=? AND name=?", String::class.java, process, "resultAmount")!!))
        val rebound = TransactionTemplate(transactions).execute { store.variableSnapshot(process).getValue("resultAmount").decimalValue() }
        assertEquals(BigDecimal("0.1000000000000000001"), rebound)
        service.stopProcessInstance(process)
    }
    @Test fun `two workers contend one claim and pending expiry results survive recovery`() {
        val (_, pending) = start()
        val pool = Executors.newFixedThreadPool(2); val gate = CountDownLatch(1)
        try {
            val contenders = (1..2).map { pool.submit<ExtensionInvocation?> { gate.await(); store.claim(pending.id, 1) } }
            gate.countDown(); val claims = contenders.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, claims.count { it != null })
            jdbc.update("UPDATE extension_invocation SET deadline=clock_timestamp()-INTERVAL '1 second' WHERE id=?", pending.id)
            assertFalse(store.finish(pending.id, 1, claims.filterNotNull().single().fence!!, outputs(pending), null))
            store.expire(); assertEquals("OUTCOME_UNKNOWN", store.get(pending.id)!!.state)
            apply.apply(pending.id)
            val incident = incidents.findByProcessInstanceId(pending.processInstanceId).single { it.externalReferenceId == "extension_invocation:${pending.id}" }
            assertEquals(IncidentStatus.OPEN, incident.status)
            assertTrue(incident.message.contains("OUTCOME_UNKNOWN"))
        } finally { pool.shutdownNow() }
    }
    @Test fun `manual retry is fenced pinned and concurrent requests produce one409`() {
        val (process, value) = start()
        val claimed = store.claim(value.id, 1)!!
        assertTrue(store.finish(value.id, 1, claimed.fence!!, null, "ACTION_FAILED")); apply.apply(value.id)
        val incident = incidents.findByProcessInstanceId(process).single { it.externalReferenceId == "extension_invocation:${value.id}" }
        val pool = Executors.newFixedThreadPool(2); val gate = CountDownLatch(1)
        try {
            val attempts = (1..2).map { pool.submit<Int> { gate.await(); try { retry.retry(incident.id, "admin"); 200 } catch (e: ResponseStatusException) { e.statusCode.value() } } }
            gate.countDown(); assertEquals(listOf(200, 409), attempts.map { it.get(10, TimeUnit.SECONDS) }.sorted())
        } finally { pool.shutdownNow() }
        assertEquals(2, store.get(value.id)!!.attempt); assertEquals(value.snapshot, store.get(value.id)!!.snapshot)
        assertFalse(store.finish(value.id, 1, claimed.fence!!, outputs(value), null))
        val next = store.claim(value.id, 2)!!; assertTrue(store.finish(value.id, 2, next.fence!!, outputs(value), null)); apply.apply(value.id)
        assertEquals(ProcessStatus.COMPLETED, instances.findById(process).orElseThrow().status)
        assertEquals(IncidentStatus.RESOLVED, incidents.findById(incident.id).orElseThrow().status)
    }
    @Test fun `rollback retains unapplied result and no partial variables then resumes once`() {
        val (process, value) = start(); val claimed = store.claim(value.id, 1)!!
        assertTrue(store.finish(value.id, 1, claimed.fence!!, outputs(value), null))
        TransactionTemplate(transactions).executeWithoutResult { tx -> apply.apply(value.id); tx.setRollbackOnly() }
        assertFalse(store.get(value.id)!!.applied)
        assertTrue(service.getProcessVariables(process).none { it.name == "resultAmount" })
        apply.apply(value.id); assertEquals(ProcessStatus.COMPLETED, instances.findById(process).orElseThrow().status)
    }
    @Test fun `manual move away and back cancels original UUID and stop deletion refuse stale claims`() {
        val (process, first) = start(); val old = store.claim(first.id, 1)!!
        service.moveProcessNode(process, "transform", "end")
        service.moveProcessNode(process, "end", "transform")
        val next = jdbc.queryForObject("SELECT id FROM extension_invocation WHERE process_instance_id=? AND active=true", UUID::class.java, process)!!
        assertNotEquals(first.id, next); assertFalse(store.finish(first.id, 1, old.fence!!, outputs(first), null))
        jdbc.update("UPDATE process_instance SET status='WAITING' WHERE id=?", process)
        service.stopProcessInstance(process); assertNull(store.claim(next, 1))
        assertEquals(ProcessStatus.CANCELLED, instances.findById(process).orElseThrow().status)
        service.deleteProcessInstance(process); assertNull(store.get(next)); assertNull(store.get(first.id))
    }
    @Test fun `unsafe deployment JSON produces422 before persistence rather than PostgreSQL failure`() {
        for (amount in listOf("1e131072", "1e-16384")) assertEquals(422, assertFailsWith<ResponseStatusException> { service.deployProcess(xml(amount = amount)) }.statusCode.value())
        assertEquals(422, assertFailsWith<ResponseStatusException> { service.deployProcess(xml(config = "{\"prefix\":\"\\u0000\"}")) }.statusCode.value())
        assertEquals(422, assertFailsWith<ResponseStatusException> { service.deployProcess(xml(config = "{\"credential\":\"PERSONAL_OR_LITERAL\"}")) }.statusCode.value())
    }
}
