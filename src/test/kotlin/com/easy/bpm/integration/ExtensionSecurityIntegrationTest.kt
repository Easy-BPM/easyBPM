package com.easy.bpm.integration

import com.easy.bpm.messaging.RabbitPublisher
import com.easy.bpm.security.AppPermissions
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*

@AutoConfigureMockMvc
@TestPropertySource(properties = ["easybpm.security.enabled=true"])
class ExtensionSecurityIntegrationTest : IntegrationTestBase() {
    @MockitoBean lateinit var rabbit: RabbitPublisher
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var mapper: ObjectMapper

    @Test fun `configured filter chain protects catalog and exact descriptor`() {
        for (path in listOf("/extensions", "/extensions/net.easybpm.http/versions/1.0.0")) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized)
            for (authority in listOf(AppPermissions.ACCESS_PROCESS_PORTAL, "SCOPE_PROCESSES_READ", "other")) {
                mvc.perform(get(path).with(user("reader").authorities(SimpleGrantedAuthority(authority)))).andExpect(status().isForbidden)
            }
            for (authority in listOf(AppPermissions.ACCESS_BPM_MODELER, AppPermissions.ACCESS_BPM_ADMIN)) {
                mvc.perform(get(path).with(user("author").authorities(SimpleGrantedAuthority(authority)))).andExpect(status().isOk)
            }
        }
    }
    @Test fun `real native bearer stays outside extension author surface`() {
        val login = mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"admin\",\"password\":\"admin\"}")).andExpect(status().isOk).andReturn()
        val token = mapper.readTree(login.response.contentAsString).path("token").asText()
        val body = mapper.writeValueAsString(mapOf("name" to "Extension test ${java.util.UUID.randomUUID()}", "scopes" to listOf("processes:read"), "expiresAt" to java.time.LocalDateTime.now().plusDays(1).withNano(0).toString()))
        val created = mvc.perform(post("/admin/api-clients").header("Authorization", "Bearer $token").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated).andReturn()
        val credential = mapper.readTree(created.response.contentAsString).path("credential").asText()
        for (path in listOf("/extensions", "/extensions/net.easybpm.http/versions/1.0.0")) {
            mvc.perform(get(path).header("Authorization", "Bearer $credential")).andExpect(status().isForbidden)
        }
    }
}
