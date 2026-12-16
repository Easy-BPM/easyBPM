package com.easy.bpm.worker

import com.easy.bpm.BpmApplication
import com.easy.bpm.ai.dto.AICredentialCreateRequestDto
import com.easy.bpm.ai.service.CredentialVault
import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.extensions.runtime.ExtensionActionRecoveryService
import com.easy.bpm.extensions.runtime.ExtensionInvocation
import com.easy.bpm.extensions.runtime.ExtensionInvocationStore
import com.easy.bpm.messaging.RabbitListenerService
import com.easy.bpm.repository.incident.IncidentRepository
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.service.process.ProcessService
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.containers.RabbitMQContainer
import org.testcontainers.utility.DockerImageName
import java.math.BigDecimal
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.jar.JarOutputStream
import java.util.jar.JarEntry
import javax.tools.ToolProvider
import com.easy.bpm.extensions.sdk.ExtensionPackageProvider

/** Real migrated PostgreSQL + RabbitMQ + installed ServiceLoader example + actual worker/backend lifecycle. */
@AutoConfigureMockMvc
@SpringBootTest(classes = [BpmApplication::class], properties = [
    "spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=none",
    "easybpm.security.enabled=false", "easybpm.test-data.enabled=false",
    "easybpm.extensions.runtime.enabled=true", "easybpm.extensions.runtime.concurrency=2", "easybpm.occurrences.admission-enabled=true",
    "easybpm.extensions.runtime.initial-delay-ms=86400000", "easybpm.sla.initial-delay-ms=86400000",
    "logging.level.root=WARN"
])
class JvmExtensionRuntimeIntegrationTest {
    companion object {
        private val directoryPack = directoryPack()
        private fun directoryPack(): Path {
            val root = Files.createTempDirectory("easybpm-worker-directory-pack-")
            val compilation = Files.createTempDirectory("easybpm-worker-pack-java-")
            try {
                val helper = compilation.resolve("Dependency.java")
                Files.writeString(helper, "package external.directory; public class Dependency { public static Object echo(Object value) { return value; } }")
                val provider = compilation.resolve("DirectoryProvider.java")
                Files.writeString(provider, """
                    package external.directory;
                    import java.util.*;
                    import com.easy.bpm.extensions.sdk.*;
                    public class DirectoryProvider implements ExtensionPackageProvider {
                        public List<ExtensionPackage> packages() {
                            var fields = List.of(new FieldDescriptor("value", "Value", "json", true));
                            var outputs = List.of(new FieldDescriptor("result", "Result", "json", true), new FieldDescriptor("external-key", "Invocation", "string", true));
                            var action = new ActionDescriptor("echo", "Directory echo", null, "jvm", List.of(), fields, outputs);
                            var descriptor = new ExtensionDescriptor(2, "org.example.directory", "1.0.0", "Directory fixture", null, List.of(action));
                            return List.of(new ExtensionPackage(1, descriptor, Map.of("echo", (context, config, input) -> Map.of("result", Dependency.echo(input.get("value")), "external-key", context.getInvocationId()))));
                        }
                    }
                """.trimIndent())
                val sdk = Path.of(ExtensionPackageProvider::class.java.protectionDomain.codeSource.location.toURI())
                val kotlin = Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI())
                val diagnostics = java.io.ByteArrayOutputStream()
                check(ToolProvider.getSystemJavaCompiler().run(null, diagnostics, diagnostics,
                    "-classpath", "$sdk${java.io.File.pathSeparator}$kotlin", "-d", compilation.toString(), helper.toString(), provider.toString()) == 0) {
                    "Directory fixture must compile: $diagnostics"
                }
                val pack = root.resolve("org.example.directory/1.0.0")
                Files.createDirectories(pack.resolve("lib"))
                fun jar(name: String, entries: Map<String, ByteArray>) {
                    JarOutputStream(Files.newOutputStream(pack.resolve("lib/$name"))).use { output ->
                        entries.forEach { (path, bytes) -> output.putNextEntry(JarEntry(path)); output.write(bytes); output.closeEntry() }
                    }
                }
                jar("provider.jar", mapOf("external/directory/DirectoryProvider.class" to Files.readAllBytes(compilation.resolve("external/directory/DirectoryProvider.class")),
                    "META-INF/services/${ExtensionPackageProvider::class.java.name}" to "external.directory.DirectoryProvider\n".toByteArray()))
                jar("dependency.jar", mapOf("external/directory/Dependency.class" to Files.readAllBytes(compilation.resolve("external/directory/Dependency.class"))))
                val manifest = buildString {
                    append("formatVersion=1\nid=org.example.directory\nversion=1.0.0\nruntimeApiVersion=1\njarCount=2\n")
                    listOf("provider.jar", "dependency.jar").forEachIndexed { index, name ->
                        val hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(pack.resolve("lib/$name"))).joinToString("") { "%02x".format(it) }
                        append("jar.${index + 1}.path=lib/$name\njar.${index + 1}.sha256=$hash\n")
                    }
                }
                Files.writeString(pack.resolve("action-pack.properties"), manifest)
                return root
            } finally { compilation.toFile().deleteRecursively() }
        }
        @JvmStatic @AfterAll fun cleanupDirectoryPack() { directoryPack.toFile().deleteRecursively() }
        private val postgres = PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("jvm_extension_test").withUsername("test").withPassword("test").apply { start() }
        private val rabbit = RabbitMQContainer(DockerImageName.parse("rabbitmq:3.13-alpine"))
            .withAdminPassword("test").apply { start() }
        @JvmStatic @DynamicPropertySource fun dependencies(registry: DynamicPropertyRegistry) {
            registry.add("easybpm.extensions.directory") { directoryPack.toString() }
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("spring.rabbitmq.host", rabbit::getHost)
            registry.add("spring.rabbitmq.port", rabbit::getAmqpPort)
            registry.add("spring.rabbitmq.username", rabbit::getAdminUsername)
            registry.add("spring.rabbitmq.password", rabbit::getAdminPassword)
        }
    }
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var processes: ProcessService
    @Autowired lateinit var instances: ProcessInstanceRepository
    @Autowired lateinit var incidents: IncidentRepository
    @Autowired lateinit var store: ExtensionInvocationStore
    @Autowired lateinit var recovery: ExtensionActionRecoveryService
    @Autowired lateinit var transport: RabbitTemplate
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var vault: CredentialVault
    @Autowired lateinit var legacyCallbacks: RabbitListenerService

    @BeforeEach fun reset() { RuntimeTestPackageProvider.reset() }

    private fun xml(config: Map<String, Any?>, boundary: Boolean = false): Pair<String, String> {
        val process = "runtime_${UUID.randomUUID().toString().replace("-", "")}"
        val node = mapper.writeValueAsString(mapOf("id" to "action", "type" to "ServiceTask", "config" to mapOf("extensionInvocation" to config)))
        val recoveryNodes = if (boundary) """<bpmn:boundaryEvent id="boundary" attachedToRef="action"><bpmn:extensionElements><easy:node><![CDATA[{"id":"boundary","type":"ErrorBoundaryEvent","attachedTo":"action","config":{"exceptionVariable":"caughtError"}}]]></easy:node></bpmn:extensionElements><bpmn:errorEventDefinition/></bpmn:boundaryEvent><bpmn:endEvent id="recovered"/><bpmn:sequenceFlow id="recover-flow" sourceRef="boundary" targetRef="recovered"/>""" else ""
        return process to """<?xml version="1.0" encoding="UTF-8"?><bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:easy="https://easybpm.local/bpmn/extensions"><bpmn:process id="$process" isExecutable="true"><bpmn:startEvent id="start"/><bpmn:serviceTask id="action"><bpmn:extensionElements><easy:node><![CDATA[$node]]></easy:node></bpmn:extensionElements></bpmn:serviceTask><bpmn:endEvent id="end"/><bpmn:sequenceFlow id="first" sourceRef="start" targetRef="action"/><bpmn:sequenceFlow id="last" sourceRef="action" targetRef="end"/>$recoveryNodes</bpmn:process></bpmn:definitions>"""
    }
    private fun start(config: Map<String, Any?>, variables: Map<String, Any?> = emptyMap(), boundary: Boolean = false): Long {
        val (key, xml) = xml(config, boundary)
        mvc.perform(post("/processes").contentType(MediaType.APPLICATION_XML).content(xml)).andExpect(status().isOk)
        val response = mvc.perform(post("/processes/$key/start").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(mapOf("variables" to variables))))
            .andExpect(status().isOk).andReturn()
        return mapper.readTree(response.response.contentAsString).path("id").asLong().also { assertTrue(it > 0) }
    }
    private fun exercise(mode: String = "echo", value: Any? = mapOf("zero" to 0, "off" to false, "empty" to "", "nothing" to null), credential: String? = null, timeout: Int = 30) = mapOf(
        "extensionId" to "org.example.runtime-test", "extensionVersion" to "1.0.0", "actionId" to "exercise",
        "configuration" to if (credential == null) emptyMap<String, Any>() else mapOf("credential" to credential),
        "inputs" to listOf(mapOf("targetName" to "mode", "source" to "static", "value" to mode), mapOf("targetName" to "value", "source" to "static", "value" to value)),
        "outputs" to listOf(mapOf("sourceName" to "result", "targetVariable" to "result")), "timeoutSeconds" to timeout)
    private fun invocation(process: Long): ExtensionInvocation {
        val id = jdbc.queryForObject("SELECT id FROM extension_invocation WHERE process_instance_id=? ORDER BY created_at DESC LIMIT 1", UUID::class.java, process)!!
        return store.get(id)!!
    }
    private fun notification(value: ExtensionInvocation) = mapOf("protocolVersion" to 1, "invocationId" to value.id.toString(), "attempt" to value.attempt)
    private fun publish(value: ExtensionInvocation) = transport.convertAndSend("bpm.exchange", "extension.action.request", notification(value))
    private fun await(message: String, seconds: Long = 12, condition: () -> Boolean) {
        val end = System.nanoTime() + Duration.ofSeconds(seconds).toNanos()
        while (System.nanoTime() < end) {
            recovery.scan()
            if (condition()) return
            Thread.sleep(30)
        }
        fail<Unit>(message)
    }
    private fun values(process: Long) = processes.getProcessVariables(process).associate { it.name to it.value }

    @Test fun `directory installed pack dependency executes through real process ledger broker and worker`() {
        val payload = mapOf("nested" to listOf(0, false, null, "text"))
        val config = mapOf("extensionId" to "org.example.directory", "extensionVersion" to "1.0.0", "actionId" to "echo",
            "configuration" to emptyMap<String, Any>(),
            "inputs" to listOf(mapOf("targetName" to "value", "source" to "static", "value" to payload)),
            "outputs" to listOf(mapOf("sourceName" to "result", "targetVariable" to "directory-result"), mapOf("sourceName" to "external-key", "targetVariable" to "directory-key")))
        val id = start(config)
        await("Directory-loaded Action should finish") { instances.findById(id).orElseThrow().status == ProcessStatus.COMPLETED }
        assertEquals(mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(payload), values(id).getValue("directory-result"))
        val completed = invocation(id)
        assertEquals(completed.id.toString(), values(id).getValue("directory-key").asText())
        assertTrue(completed.applied)
        assertEquals("org.example.directory", completed.extensionId)
    }

    @Test fun `installed independent example executes through real process API broker worker and typed atomic outputs`() {
        val config = mapOf("extensionId" to "org.example.customer", "extensionVersion" to "1.0.0", "actionId" to "transform",
            "configuration" to mapOf("prefix" to "Customer: "),
            "inputs" to listOf(mapOf("targetName" to "customer", "source" to "variable", "value" to "customer"), mapOf("targetName" to "amount", "source" to "static", "value" to BigDecimal("1234567890.123456789012345678")), mapOf("targetName" to "enabled", "source" to "static", "value" to false)),
            "outputs" to listOf(mapOf("sourceName" to "customer", "targetVariable" to "transformed"), mapOf("sourceName" to "amount", "targetVariable" to "amount"), mapOf("sourceName" to "enabled", "targetVariable" to "enabled"), mapOf("sourceName" to "invocation-id", "targetVariable" to "external-key")))
        val id = start(config, mapOf("customer" to mapOf("name" to "João", "items" to listOf(0, false, null))))
        await("Example process should finish") { instances.findById(id).orElseThrow().status == ProcessStatus.COMPLETED }
        val result = values(id)
        assertEquals("Customer: João", result.getValue("transformed").path("display-label").asText())
        assertEquals(mapper.readTree("[0,false,null]"), result.getValue("transformed").path("items"))
        val preciseAmount = BigDecimal(jdbc.queryForObject("SELECT value::text FROM historic_process_variable WHERE process_instance_id=? AND name=?", String::class.java, id, "amount")!!)
        val invocationAmount = invocation(id).snapshot.path("inputs").path("amount").decimalValue()
        assertEquals(0, BigDecimal("1234567890.123456789012345678").compareTo(preciseAmount), "Archived amount was $preciseAmount; invocation input was $invocationAmount")
        assertFalse(result.getValue("enabled").asBoolean())
        val completed = invocation(id)
        assertEquals(completed.id.toString(), result.getValue("external-key").asText())
        assertTrue(completed.applied)
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM worker_request WHERE process_instance_id=?", Long::class.java, id)!!)
    }

    @Test fun `documented customer BPMN executes through real API and installed external provider`() {
        val root = java.io.File(System.getProperty("easybpm.test.repository-root"))
        val document = java.io.File(root, "docs/examples/jvm-extension-customer.bpmn").readText()
        mvc.perform(post("/processes").contentType(MediaType.APPLICATION_XML).content(document)).andExpect(status().isOk)
        val response = mvc.perform(post("/processes/extension-customer-example/start").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isOk).andReturn()
        val id = mapper.readTree(response.response.contentAsString).path("id").asLong()
        await("Documented example should finish") { instances.findById(id).orElseThrow().status == ProcessStatus.COMPLETED }
        val outputs = values(id)
        assertEquals("Customer: Ana", outputs.getValue("transformedCustomer").path("display-label").asText())
        assertFalse(outputs.getValue("enabled").asBoolean())
        assertEquals(invocation(id).id.toString(), outputs.getValue("externalIdempotencyKey").asText())
    }

    @Test fun `duplicate broker delivery claims once and completed replay preserves real output`() {
        val id = start(exercise("block", mapOf("items" to listOf(0, false, null))))
        val value = invocation(id)
        repeat(8) { publish(value) }
        assertTrue(RuntimeTestPackageProvider.entered.await(5, TimeUnit.SECONDS))
        assertEquals(1, RuntimeTestPackageProvider.calls.get())
        // Legacy callbacks cannot spoof completion or failure of a custom action.
        legacyCallbacks.onServiceTaskCompleted(mapOf("processInstanceId" to id, "nodeId" to "action", "outputs" to mapOf("result" to "spoof")))
        assertTrue(values(id)["result"] == null)
        RuntimeTestPackageProvider.release.countDown()
        await("Blocked action should finish once") { instances.findById(id).orElseThrow().status == ProcessStatus.COMPLETED }
        repeat(4) { publish(value) }; Thread.sleep(150); recovery.scan()
        assertEquals(1, RuntimeTestPackageProvider.calls.get())
        assertEquals(mapper.readTree("""{"items":[0,false,null]}"""), values(id).getValue("result"))
    }

    @Test fun `executor exception and invalid output produce bounded incidents without partial variables`() {
        for ((mode, expected) in listOf("throw" to "ACTION_FAILED", "invalid" to "INVALID_OUTPUT", "oversize" to "PAYLOAD_LIMIT")) {
            val id = start(exercise(mode))
            await("Failure should reach backend") { instances.findById(id).orElseThrow().status == ProcessStatus.FAILED }
            val value = invocation(id)
            assertEquals(expected, value.failureCode)
            assertNull(value.result)
            assertNull(values(id)["result"])
            assertEquals(1L, incidents.countByProcessInstanceId(id))
            assertFalse(instances.findById(id).orElseThrow().errorMessage.orEmpty().contains("canary"))
        }
    }

    @Test fun `resolved workspace secrets cannot appear in durable outputs and invalid field requests are denied`() {
        val secretName = "Runtime_${UUID.randomUUID().toString().replace("-", "")}"
        val canary = "runtime-secret-canary-${UUID.randomUUID()}"
        vault.storeWorkspaceSecret(AICredentialCreateRequestDto(name = secretName, providerId = "runtime-test", credentialType = "API_KEY", token = canary))
        for ((mode, expected) in listOf("leak" to "INVALID_OUTPUT", "illegal-secret" to "SECRET_UNAVAILABLE")) {
            val id = start(exercise(mode, credential = "@secret:$secretName"))
            await("Secret misuse must fail safely") { instances.findById(id).orElseThrow().status == ProcessStatus.FAILED }
            val value = invocation(id)
            assertEquals(expected, value.failureCode); assertNull(value.result)
            assertFalse(value.snapshot.toString().contains(canary))
            assertFalse(jdbc.queryForObject("SELECT CAST(snapshot AS text)||COALESCE(CAST(result AS text),'')||COALESCE(failure_code,'') FROM extension_invocation WHERE id=?", String::class.java, value.id)!!.contains(canary))
        }
        val success = start(exercise("secret", credential = "@secret:$secretName"))
        await("Allowed workspace secret should resolve") { instances.findById(success).orElseThrow().status == ProcessStatus.COMPLETED }
        assertTrue(values(success).getValue("result").asBoolean())
        val privateName = "Private_${UUID.randomUUID().toString().replace("-", "")}"
        vault.storeCredential("personal-owner", AICredentialCreateRequestDto(name = privateName, providerId = "runtime-test", credentialType = "API_KEY", token = "private-runtime-canary"))
        val inactiveName = "Inactive_${UUID.randomUUID().toString().replace("-", "")}"
        val inactive = vault.storeWorkspaceSecret(AICredentialCreateRequestDto(name = inactiveName, providerId = "runtime-test", credentialType = "API_KEY", token = "inactive-runtime-canary"))
        vault.deleteWorkspaceSecret(inactive.id)
        for (reference in listOf("@secret:$privateName", "@secret:$inactiveName", null)) {
            val denied = start(exercise("secret", credential = reference))
            await("Private, inactive or absent secrets must fail") { instances.findById(denied).orElseThrow().status == ProcessStatus.FAILED }
            assertEquals("SECRET_UNAVAILABLE", invocation(denied).failureCode)
            assertNull(invocation(denied).result)
        }
    }

    @Test fun `late executor ignoring interruption cannot commit after deadline or auto rerun`() {
        val id = start(exercise("late", timeout = 1))
        await("Expired execution should fail as unknown") { instances.findById(id).orElseThrow().status == ProcessStatus.FAILED }
        val value = invocation(id)
        assertEquals("OUTCOME_UNKNOWN", value.failureCode)
        assertNull(value.result)
        Thread.sleep(350)
        publish(value); recovery.scan(); Thread.sleep(100)
        assertEquals(1, RuntimeTestPackageProvider.calls.get())
        assertNull(values(id)["result"])
    }

    @Test fun `actual executor failure follows attached error boundary once with safe metadata`() {
        val id = start(exercise("throw"), boundary = true)
        await("Attached error boundary should complete the recovery branch") { instances.findById(id).orElseThrow().status == ProcessStatus.COMPLETED }
        val value = invocation(id)
        assertTrue(value.applied)
        assertFalse(value.active)
        assertEquals(0L, incidents.countByProcessInstanceId(id), incidents.findByProcessInstanceId(id).joinToString { "${it.message} | ${it.technicalDetails}" })
        assertNull(values(id)["result"])
        assertEquals("ACTION_FAILED", values(id).getValue("caughtError").path("code").asText())
        assertFalse(values(id).getValue("caughtError").toString().contains("canary"))
        publish(value); Thread.sleep(120); recovery.scan()
        assertEquals(1, RuntimeTestPackageProvider.calls.get())
    }
}
