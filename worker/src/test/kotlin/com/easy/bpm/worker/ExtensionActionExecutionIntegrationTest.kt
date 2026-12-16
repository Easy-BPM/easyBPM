package com.easy.bpm.worker

import com.easy.bpm.BpmApplication
import com.easy.bpm.ai.dto.AICredentialCreateRequestDto
import com.easy.bpm.ai.service.CredentialVault
import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.messaging.AmqpConfig
import com.easy.bpm.messaging.RabbitListenerService
import com.easy.bpm.model.worker.WorkerRequestStatus
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.repository.worker.WorkerRequestRepository
import com.easy.bpm.service.process.ProcessService
import com.easy.bpm.util.BpmnXmlCodec
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.xml.sax.InputSource

/**
 * Actual PostgreSQL/backend resolver -> actual WorkerListener HTTP -> actual backend callback/mapping.
 * Only the RabbitTemplate transport is intercepted; neither request resolution, HTTP execution nor
 * completion payloads are fabricated. This deliberately requires Docker and never silently skips.
 */
@SpringBootTest(classes = [BpmApplication::class], properties = [
    "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration",
    "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=update",
    "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
    "easybpm.security.enabled=false", "easybpm.test-data.enabled=false",
    "easybpm.sla.initial-delay-ms=86400000", "easybpm.occurrences.admission-enabled=false", "logging.level.root=WARN"
])
class ExtensionActionExecutionIntegrationTest {
    companion object {
        private val postgres = PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("action_execution_test").withUsername("test").withPassword("test")
            .apply { start() }

        @JvmStatic @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
        }
    }

    @MockitoBean lateinit var transport: RabbitTemplate
    @Autowired lateinit var processes: ProcessService
    @Autowired lateinit var worker: WorkerListener
    @Autowired lateinit var callbacks: RabbitListenerService
    @Autowired lateinit var instances: ProcessInstanceRepository
    @Autowired lateinit var requests: WorkerRequestRepository
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var vault: CredentialVault

    private val published = CopyOnWriteArrayList<Pair<String, Map<String, Any>>>()

    @BeforeEach fun captureTransport() {
        published.clear()
        doAnswer { invocation ->
            assertEquals(AmqpConfig.EXCHANGE, invocation.getArgument<String>(0))
            @Suppress("UNCHECKED_CAST")
            val payload = mapper.convertValue(invocation.getArgument<Any>(2), Map::class.java) as Map<String, Any>
            published.add(invocation.getArgument<String>(1) to payload)
            null
        }.`when`(transport).convertAndSend(anyString(), anyString(), any(Any::class.java))
    }

    private fun fixture(): String = File(
        System.getProperty("easybpm.test.repository-root"), "docs/examples/extension-http-action.bpmn"
    ).readText()

    private fun request() = published.single { it.first == AmqpConfig.REQUEST_ROUTING_KEY }.second

    private fun editedFixture(edit: (ObjectNode) -> Unit): String {
        val document = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(InputSource(StringReader(fixture())))
        val entries = document.getElementsByTagNameNS("https://easybpm.local/bpmn/extensions", "node")
        for (index in 0 until entries.length) {
            val entry = entries.item(index)
            val node = mapper.readTree(entry.textContent) as ObjectNode
            if (node.path("id").asText() == "action-http") {
                edit(node.path("properties") as ObjectNode)
                entry.textContent = mapper.writeValueAsString(node)
            }
        }
        return StringWriter().also { TransformerFactory.newInstance().newTransformer().transform(DOMSource(document), StreamResult(it)) }.toString()
    }

    private data class ObservedHttp(val body: String, val contentType: String?, val authorization: String?, val apiKey: String?, val query: String?)

    private fun withHttpStub(run: (String, AtomicReference<ObservedHttp>) -> Unit) {
        val observed = AtomicReference<ObservedHttp>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/action") { exchange ->
            observed.set(ObservedHttp(exchange.requestBody.readAllBytes().toString(StandardCharsets.UTF_8),
                exchange.requestHeaders.getFirst("Content-Type"), exchange.requestHeaders.getFirst("Authorization"),
                exchange.requestHeaders.getFirst("X-Action-Key"), exchange.requestURI.rawQuery))
            val bytes = "{}".toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try { run("http://127.0.0.1:${server.address.port}/action", observed) }
        finally { server.stop(0) }
    }

    private fun executeVariant(endpoint: String, variable: Any? = "runtime", edit: (ObjectNode) -> Unit): Long {
        published.clear()
        val definition = processes.deployProcess(editedFixture { config ->
            config.put("url", endpoint)
            config.put("method", "POST")
            config.put("bodyEncoding", "json")
            edit(config)
        })
        val started = processes.startProcessInstance(definition.key, mapOf("current" to variable))
        worker.onRequest(request())
        return started.id
    }

    @Test fun `Modeler action fixture executes typed request and maps actual worker response`() {
        val received = AtomicReference<JsonNode>()
        val receivedMethod = AtomicReference<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/action") { exchange ->
            receivedMethod.set(exchange.requestMethod)
            val body = mapper.readTree(exchange.requestBody)
            received.set(body)
            val response = mapper.createObjectNode().apply {
                put("count", 0); put("enabled", false); put("empty", "")
                putNull("nothing"); set<JsonNode>("nested", body.path("nested"))
                set<JsonNode>("current", body.path("current"))
            }
            val bytes = mapper.writeValueAsBytes(response)
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val xml = fixture().replace("http://127.0.0.1:18089/action", "http://127.0.0.1:${server.address.port}/action")
            assertFalse(xml.contains("127.0.0.1:18089"), "Only the fixture local stub endpoint is rebound")
            val api = BpmnXmlCodec.xmlToInternalJson(xml, mapper).path("nodes").single { it.path("id").asText() == "action-http" }
            assertEquals("APITask", api.path("type").asText())
            assertEquals("net.easybpm.http", api.path("extensionAction").path("extensionId").asText())
            assertEquals("1.0.0", api.path("extensionAction").path("extensionVersion").asText())
            assertEquals("request", api.path("extensionAction").path("actionId").asText())
            val definition = processes.deployProcess(xml)
            val started = processes.startProcessInstance(definition.id, mapOf("current" to "runtime value é"))
            val job = request()
            assertEquals(started.id, (job["processInstanceId"] as Number).toLong())
            assertFalse(mapper.writeValueAsString(job["properties"]).contains("{{"), "Backend must resolve variable tokens before publication")
            assertFalse(mapper.valueToTree<JsonNode>(job["properties"]).has("extensionAction"), "Provenance is not a new worker instruction")
            assertEquals(ProcessStatus.ACTIVE, instances.findById(started.id).orElseThrow().status)

            // Invokes the real worker, which calls the local HTTP server and constructs its own completion.
            worker.onRequest(job)
            assertEquals("POST", receivedMethod.get())
            assertEquals(mapper.readTree("""{"zero":0,"off":false,"empty":"","nothing":null,"nested":{"items":[0,false,null]},"current":"runtime value é"}"""), received.get())
            assertEquals(WorkerRequestStatus.COMPLETED, requests.findByProcessInstanceId(started.id).single().status)
            val completion = published.single { it.first == AmqpConfig.COMPLETION_ROUTING_KEY }.second
            assertTrue((completion["outputs"] as Map<*, *>).containsKey("__response"))
            callbacks.onServiceTaskCompleted(completion)
            assertEquals(ProcessStatus.COMPLETED, instances.findById(started.id).orElseThrow().status)

            val values = processes.getProcessVariables(started.id).associate { it.name to it.value }
            assertTrue(values.getValue("responseCount").isNumber); assertEquals(0, values.getValue("responseCount").asInt())
            assertTrue(values.getValue("responseEnabled").isBoolean); assertFalse(values.getValue("responseEnabled").asBoolean())
            assertEquals("", values.getValue("responseEmpty").asText())
            assertTrue(values.getValue("responseNull").isNull)
            assertEquals(mapper.readTree("""{"items":[0,false,null]}"""), values.getValue("responseNested"))
            assertEquals("runtime value é", values.getValue("responseCurrent").asText())
        } finally { server.stop(0) }
    }

    @Test fun `missing runtime binding fails safely before any unresolved work is published`() {
        val xml = fixture().replace("{{current}}", "{{missing-runtime-variable}}")
        val definition = processes.deployProcess(xml)
        val started = processes.startProcessInstance(definition.id)
        assertEquals(ProcessStatus.FAILED, instances.findById(started.id).orElseThrow().status)
        assertTrue(published.none { it.first == AmqpConfig.REQUEST_ROUTING_KEY })
        assertEquals(0L, requests.countByProcessInstanceId(started.id))
        val error = instances.findById(started.id).orElseThrow().errorMessage.orEmpty()
        assertFalse(error.contains("design-default"))
    }

    @Test fun `marked JSON whole bindings preserve root null string empty number boolean and arrays over actual HTTP`() {
        for (value in listOf(null, "hello é", "", 0, false, emptyList<Any>(), listOf(0, false, null))) {
            withHttpStub { endpoint, observed ->
                val id = executeVariant(endpoint, value) { it.put("body", "{{current}}") }
                val observation = observed.get()
                assertNotNull(observation)
                assertEquals(mapper.valueToTree<JsonNode>(value), mapper.readTree(observation.body))
                assertTrue(observation.contentType.orEmpty().startsWith("application/json"))
                assertEquals(WorkerRequestStatus.COMPLETED, requests.findByProcessInstanceId(id).single().status)
            }
        }
    }

    @Test fun `unmarked legacy raw strings and default missing body keep existing behavior`() {
        withHttpStub { endpoint, observed ->
            executeVariant(endpoint) { config -> config.remove("bodyEncoding"); config.put("body", "legacy raw body") }
            assertEquals("legacy raw body", observed.get().body)
            assertTrue(observed.get().contentType.orEmpty().startsWith("text/plain"))
        }
        withHttpStub { endpoint, observed ->
            executeVariant(endpoint) { config -> config.remove("bodyEncoding"); config.remove("body") }
            assertEquals(mapper.readTree("{}"), mapper.readTree(observed.get().body))
        }
    }

    @Test fun `workspace vault and explicit environment references authorize actual HTTP`() {
        val name = "action_${UUID.randomUUID().toString().replace("-", "")}"
        vault.storeWorkspaceSecret(AICredentialCreateRequestDto(name = name, providerId = "action-test", credentialType = "API_KEY", token = "workspace-test-token"))
        for ((auth, expectedHeader) in listOf(
            mapper.readTree("""{"type":"bearer","ref":"@secret:$name"}""") to "Bearer workspace-test-token",
            mapper.readTree("""{"type":"bearer","ref":"${'$'}TEST_ACTION_TOKEN"}""") to "Bearer test-action-token",
            mapper.readTree("""{"type":"basic","ref":"${'$'}TEST_ACTION_BASIC"}""") to "Basic ${Base64.getEncoder().encodeToString("action-user:action-password".toByteArray())}"
        )) {
            withHttpStub { endpoint, observed ->
                val id = executeVariant(endpoint) { config -> config.set<JsonNode>("auth", auth) }
                assertEquals(expectedHeader, observed.get().authorization)
                assertEquals(WorkerRequestStatus.COMPLETED, requests.findByProcessInstanceId(id).single().status)
            }
        }
        for (reference in listOf("@secret:$name", "${'$'}TEST_ACTION_TOKEN")) {
            withHttpStub { endpoint, observed ->
                executeVariant(endpoint) { config -> config.set<JsonNode>("auth", mapper.valueToTree(mapOf("type" to "apikey", "ref" to reference, "key" to "X-Action-Key", "in" to "header"))) }
                assertEquals(if (reference.startsWith("@")) "workspace-test-token" else "test-action-token", observed.get().apiKey)
            }
        }
        withHttpStub { endpoint, observed ->
            executeVariant(endpoint) { config -> config.set<JsonNode>("auth", mapper.valueToTree(mapOf("type" to "apikey", "ref" to "${'$'}TEST_ACTION_TOKEN", "key" to "access_key", "in" to "query"))) }
            assertEquals("access_key=test-action-token", observed.get().query)
        }
    }

    @Test fun `private vault basic vault missing env and literal credentials fail before outbound HTTP with safe diagnostics`() {
        val privateName = "private_${UUID.randomUUID().toString().replace("-", "")}"
        vault.storeCredential("private-user", AICredentialCreateRequestDto(name = privateName, providerId = "action-test", credentialType = "API_KEY", token = "private-token-canary"))
        val workspaceName = "basic_${UUID.randomUUID().toString().replace("-", "")}"
        vault.storeWorkspaceSecret(AICredentialCreateRequestDto(name = workspaceName, providerId = "action-test", credentialType = "BASIC_AUTH", token = "must-not-be-used"))
        for ((type, reference) in listOf("bearer" to "@secret:$privateName", "basic" to "@secret:$workspaceName", "bearer" to "${'$'}TEST_ACTION_MISSING_ENV", "bearer" to "literal-token-canary")) {
            withHttpStub { endpoint, observed ->
                val id = executeVariant(endpoint) { config -> config.set<JsonNode>("auth", mapper.valueToTree(mapOf("type" to type, "ref" to reference))) }
                assertNull(observed.get())
                assertTrue(published.none { it.first == AmqpConfig.COMPLETION_ROUTING_KEY })
                val request = requests.findByProcessInstanceId(id).single()
                assertEquals(WorkerRequestStatus.PENDING, request.status)
                assertEquals("API action request failed", request.lastError)
                assertFalse(request.lastError.orEmpty().contains(reference))
            }
        }
    }

    @Test fun `marked action HTTP failures do not persist sensitive response body or endpoint`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/action") { exchange ->
            exchange.requestBody.close()
            val bytes = "sensitive-response-canary".toByteArray()
            exchange.sendResponseHeaders(500, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val id = executeVariant("http://127.0.0.1:${server.address.port}/action?private=endpoint-canary") { }
            val request = requests.findByProcessInstanceId(id).single()
            assertEquals(WorkerRequestStatus.PENDING, request.status)
            assertEquals("API action request failed", request.lastError)
            assertTrue(published.none { it.first == AmqpConfig.COMPLETION_ROUTING_KEY })
        } finally { server.stop(0) }
    }
}
