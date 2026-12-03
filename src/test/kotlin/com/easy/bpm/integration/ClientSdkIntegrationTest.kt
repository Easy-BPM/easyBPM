package com.easy.bpm.integration

import com.easy.bpm.messaging.RabbitPublisher
import com.easy.bpm.model.process.ProcessDefinition
import com.easy.bpm.repository.process.ProcessDefinitionRepository
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.MediaType
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.io.File
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Opt-in: requires Node 22 and a built client-sdk. Real HTTP, PostgreSQL and authentication. */
@EnabledIfEnvironmentVariable(named = "EASYBPM_SDK_INTEGRATION", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@TestPropertySource(properties = ["easybpm.security.enabled=true", "logging.level.org.hibernate=ERROR", "spring.jpa.show-sql=false"])
class ClientSdkIntegrationTest : IntegrationTestBase() {
    @MockitoBean lateinit var publisher: RabbitPublisher
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var definitions: ProcessDefinitionRepository
    @LocalServerPort var port: Int = 0

    @Test fun `published SDK journey respects real API scopes and task visibility`() {
        val login = mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
            .content("""{"username":"admin","password":"admin"}"""))
            .andExpect(status().isOk).andReturn().response.contentAsString
        val admin = mapper.readTree(login).path("token").asText()
        fun credential(scopes: List<String>): Pair<String, String> {
            val result = mvc.perform(post("/admin/api-clients").header("Authorization", "Bearer $admin")
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(mapOf(
                    "name" to "SDK fixture ${UUID.randomUUID()}", "scopes" to scopes,
                    "expiresAt" to LocalDateTime.now().plusDays(1).withNano(0).toString()))))
                .andExpect(status().isCreated).andReturn().response.contentAsString
            val json = mapper.readTree(result)
            return json.path("credential").asText() to "api-client:${json.path("client").path("id").asText()}"
        }
        val (token, principal) = credential(listOf("processes:read", "processes:write", "tasks:read", "tasks:write", "messages:publish"))
        val (otherToken, _) = credential(listOf("processes:read", "tasks:read", "tasks:write"))
        val key = "sdk_${UUID.randomUUID()}"
        val definition = mapper.readTree("""{"processId":"$key","variables":[{"name":"caseId","initialValue":"$key"}],"nodes":[{"id":"start","type":"StartEvent","next":["review"]},{"id":"review","type":"UserTask","config":{"assignee":"$principal","name":"Review"},"next":["wait"]},{"id":"wait","type":"MessageIntermediateCatchEvent","message":{"name":"$key","correlationKeys":["caseId"],"payload":[]},"next":["end"]},{"id":"end","type":"EndEvent"}],"flows":[{"from":"start","to":"review"},{"from":"review","to":"wait"},{"from":"wait","to":"end"}]}""")
        definitions.saveAndFlush(ProcessDefinition(key=key, definitionJson=legacyJsonFixtureToBpmnXml(definition)))
        val script = File("client-sdk/examples/integration.mjs").absoluteFile
        assertTrue(script.isFile, "SDK integration example must exist")
        val child = ProcessBuilder("node", script.path).directory(File(".")).redirectErrorStream(true).start()
        child.outputStream.bufferedWriter().use { it.write(mapper.writeValueAsString(mapOf(
            "baseUrl" to "http://127.0.0.1:$port", "token" to token, "otherToken" to otherToken, "principal" to principal, "key" to key))) }
        try {
            assertTrue(child.waitFor(90, TimeUnit.SECONDS), "SDK integration timed out")
            // Child prints fixed diagnostics only, never request/response or credential data.
            val output = child.inputStream.bufferedReader().readText()
            assertEquals(0, child.exitValue(), output)
            assertTrue(output.contains("SDK_INTEGRATION_PASS"), output)
        } finally { if (child.isAlive) child.destroyForcibly() }
    }
}
