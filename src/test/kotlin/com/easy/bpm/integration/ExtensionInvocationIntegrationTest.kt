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
    @Autowired lateinit var contract: ExtensionRuntimeContract
    @Autowired lateinit var installed: InstalledExtensionPackages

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
    @Test fun `numeric normalized token boundary survives actual PostgreSQL snapshot result and replay reads`() {
        val action = installed.find("org.example.customer", "1.0.0")!!.descriptor.actions.single()
        val accepted = listOf("1e999", "-1e998", "1e-998", "-1e-997", "0e-998", "-0e-998", "0e1000", "-0e1000", "1.00e999")
        for (literal in accepted) {
            val definition = service.deployProcess(xml(amount = literal))
            val process = service.startProcessInstance(definition.id)
            val id = jdbc.queryForObject("SELECT id FROM extension_invocation WHERE process_instance_id=?", UUID::class.java, process.id)!!
            // A new query reads PostgreSQL's normalized text, not the original in-memory snapshot.
            val reloaded = store.get(id)!!
            assertEquals(0, BigDecimal(literal).compareTo(reloaded.snapshot.path("inputs").path("amount").decimalValue()))
            val normalizedInput = jdbc.queryForObject("SELECT snapshot->'inputs'->>'amount' FROM extension_invocation WHERE id=?", String::class.java, id)!!
            assertTrue(normalizedInput.length <= ExtensionJsonSupport.MAX_NORMALIZED_NUMBER_LENGTH, literal)
            val current = store.claim(id, 1)!!
            val output = contract.validateOutputs(action, mapOf("customer" to null, "amount" to BigDecimal(literal), "enabled" to false, "invocation-id" to id.toString()))
            assertTrue(store.finish(id, 1, current.fence!!, output, null))
            assertEquals("SUCCEEDED", store.get(id)!!.state)
            assertEquals(0, BigDecimal(literal).compareTo(store.get(id)!!.result!!.path("amount").decimalValue()))
            // Recovery-style lookup has to remain readable before and after application.
            assertTrue(store.recoverable().any { it.id == id })
            apply.apply(id)
            assertTrue(store.get(id)!!.applied)
            assertEquals(ProcessStatus.COMPLETED, instances.findById(process.id).orElseThrow().status)
        }
    }
    @Test fun `overlong normalized numbers reject safely before deployment and output persistence`() {
        val action = installed.find("org.example.customer", "1.0.0")!!.descriptor.actions.single()
        val rejected = listOf("1e1000", "-1e999", "1e-999", "-1e-998", "1.00e1000")
        for (literal in rejected) {
            val before = jdbc.queryForObject("SELECT count(*) FROM extension_invocation", Long::class.java)
            val error = assertFailsWith<ResponseStatusException> { service.deployProcess(xml(amount = literal)) }
            assertEquals(422, error.statusCode.value())
            assertEquals(before, jdbc.queryForObject("SELECT count(*) FROM extension_invocation", Long::class.java))
            val outputError = assertFailsWith<ExtensionRuntimeException> { contract.validateOutputs(action, mapOf("customer" to null, "amount" to BigDecimal(literal), "enabled" to false, "invocation-id" to "id")) }
            assertEquals("INVALID_OUTPUT", outputError.code)
        }
        val rawNumeric = "1" + "0".repeat(1000)
        assertEquals(422, assertFailsWith<ResponseStatusException> { service.deployProcess(xml(amount = rawNumeric)) }.statusCode.value())
        // A legacy value outside the new runtime policy is a controlled configuration error,
        // not an unhandled Jackson exception when binding process-variable JSONB.
        val (process, pending) = start()
        jdbc.update("INSERT INTO process_variable(process_instance_id,name,value) VALUES(?,?,CAST(? AS jsonb))", process, "legacy-large-number", "1e1000")
        val bindingError = assertFailsWith<ExtensionRuntimeException> { TransactionTemplate(transactions).execute { store.variableSnapshot(process) } }
        assertEquals("INVALID_CONFIGURATION", bindingError.code)
        service.moveProcessNode(process, "transform", "end")
        service.moveProcessNode(process, "end", "transform")
        val newId = jdbc.queryForObject("SELECT id FROM extension_invocation WHERE process_instance_id=? AND active=true", UUID::class.java, process)!!
        assertEquals("PENDING", store.get(newId)!!.state, "Unrelated legacy numeric data must not prevent a static Action entry")
        jdbc.update("DELETE FROM process_variable WHERE process_instance_id=? AND name=?", process, "legacy-large-number")
        service.stopProcessInstance(process)
        assertEquals("CANCELLED", store.get(pending.id)!!.state)
        val boundXml = xml().replace("\"targetName\":\"amount\",\"source\":\"static\",\"value\":0.1000000000000000001", "\"targetName\":\"amount\",\"source\":\"variable\",\"value\":\"legacyAmount\"")
        val definition = service.deployProcess(boundXml)
        val boundProcess = service.startProcessInstance(definition.id, mapOf("legacyAmount" to BigDecimal("1e1000")))
        val failedId = jdbc.queryForObject("SELECT id FROM extension_invocation WHERE process_instance_id=?", UUID::class.java, boundProcess.id)!!
        assertEquals("FAILED", store.get(failedId)!!.state)
        assertEquals("INVALID_CONFIGURATION", store.get(failedId)!!.failureCode)
    }
    @Test fun `numeric array normalization byte boundary persists without SQL constraint bypass`() {
        val values = mapper.createArrayNode().apply { repeat(261) { add(BigDecimal("1e999")) }; add("x".repeat(879)) }
        val body = xml().replace("{\"name\":\"olá\"}", mapper.writeValueAsString(values))
        val definition = service.deployProcess(body)
        val process = service.startProcessInstance(definition.id)
        val id = jdbc.queryForObject("SELECT id FROM extension_invocation WHERE process_instance_id=?", UUID::class.java, process.id)!!
        val saved = store.get(id)!!
        assertEquals(262, saved.snapshot.path("inputs").path("customer").size())
        val normalizedText = jdbc.queryForObject("SELECT (snapshot->'inputs'->'customer')::text FROM extension_invocation WHERE id=?", String::class.java, id)!!
        assertEquals(262_144 + 261, normalizedText.length) // JSONB adds a space after each comma.
        val tooLarge = values.deepCopy().also { it.set(261, mapper.nodeFactory.textNode("x".repeat(880))) }
        val badBody = xml().replace("{\"name\":\"olá\"}", mapper.writeValueAsString(tooLarge))
        val deploymentError = assertFailsWith<ResponseStatusException> { service.deployProcess(badBody) }
        assertEquals(422, deploymentError.statusCode.value())
        assertTrue(deploymentError.reason.orEmpty().contains("PAYLOAD_LIMIT"))
        val action = installed.find("org.example.customer", "1.0.0")!!.descriptor.actions.single()
        val result = contract.validateOutputs(action, mapOf("customer" to List(261) { BigDecimal("1e999") } + listOf("x".repeat(879)), "amount" to 0, "enabled" to false, "invocation-id" to id.toString()))
        val claimed = store.claim(id, 1)!!
        assertTrue(store.finish(id, 1, claimed.fence!!, result, null))
        assertEquals(262, store.get(id)!!.result!!.path("customer").size())
        apply.apply(id)
        assertTrue(store.get(id)!!.applied)
        val error = assertFailsWith<ExtensionRuntimeException> { contract.validateOutputs(action, mapOf("customer" to List(261) { BigDecimal("1e999") } + listOf("x".repeat(880)), "amount" to 0, "enabled" to false, "invocation-id" to "id")) }
        assertEquals("PAYLOAD_LIMIT", error.code)
    }
    @Test fun `invalid Unicode source names reject at deployment and fail old definitions before JDBC binding`() {
        fun withSource(jsonName: String): String = xml().replace("\"targetName\":\"amount\",\"source\":\"static\",\"value\":0.1000000000000000001", "\"targetName\":\"amount\",\"source\":\"variable\",\"value\":$jsonName")
        for (jsonName in listOf("\"bad\\u0000name\"", "\"bad\\ud800name\"", "\"bad\\udfffname\"")) {
            val error = assertFailsWith<ResponseStatusException> { service.deployProcess(withSource(jsonName)) }
            assertEquals(422, error.statusCode.value())
            assertTrue(error.reason.orEmpty().contains("INVALID_CONFIGURATION"))
            // Simulate a definition already persisted by the previous binary. The
            // operator-owned descriptor binding stays valid; only its source name is old.
            val definition = service.deployProcess(withSource("\"validSource\""))
            jdbc.update("UPDATE process_definition SET definition_json=? WHERE id=?", withSource(jsonName), definition.id)
            val process = service.startProcessInstance(definition.id)
            val id = jdbc.queryForObject("SELECT id FROM extension_invocation WHERE process_instance_id=?", UUID::class.java, process.id)!!
            assertEquals("FAILED", store.get(id)!!.state)
            assertEquals("INVALID_CONFIGURATION", store.get(id)!!.failureCode)
            apply.apply(id)
            assertEquals(ProcessStatus.FAILED, instances.findById(process.id).orElseThrow().status)
            assertTrue(incidents.findByProcessInstanceId(process.id).single().message.contains("INVALID_CONFIGURATION"))
        }
        // Also protect a direct/internal caller, without classifying database outages as bad configuration.
        for (name in listOf("bad\u0000name", "bad\ud800name", "bad\udfffname")) {
            val error = assertFailsWith<ExtensionRuntimeException> { TransactionTemplate(transactions).execute { store.variableSnapshot(0, setOf(name)) } }
            assertEquals("INVALID_CONFIGURATION", error.code)
        }
    }
    @Test fun `valid Unicode source variable names bind exactly through PostgreSQL`() {
        val name = "客户_é_😀'"
        val source = xml().replace("\"targetName\":\"amount\",\"source\":\"static\",\"value\":0.1000000000000000001", "\"targetName\":\"amount\",\"source\":\"variable\",\"value\":${mapper.writeValueAsString(name)}")
        val definition = service.deployProcess(source)
        val process = service.startProcessInstance(definition.id, mapOf(name to BigDecimal("42.125")))
        val id = jdbc.queryForObject("SELECT id FROM extension_invocation WHERE process_instance_id=?", UUID::class.java, process.id)!!
        val invocation = store.get(id)!!
        assertEquals("PENDING", invocation.state)
        assertEquals(0, BigDecimal("42.125").compareTo(invocation.snapshot.path("inputs").path("amount").decimalValue()))
        val selected = TransactionTemplate(transactions).execute { store.variableSnapshot(process.id, setOf(name)) }!!
        assertEquals(setOf(name), selected.keys)
        assertEquals(0, BigDecimal("42.125").compareTo(selected.getValue(name).decimalValue()))
        service.stopProcessInstance(process.id)
    }
}
