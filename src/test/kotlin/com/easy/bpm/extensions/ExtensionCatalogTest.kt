package com.easy.bpm.extensions

import com.easy.bpm.extensions.sdk.*
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*
import kotlin.test.*

class ExtensionCatalogTest {
    private val mapper = ObjectMapper()
    private fun descriptor(version: String = "1.0.0", id: String = "org.example.test") = ExtensionDescriptor(id = id, version = version, name = "Example", actions = listOf(ActionDescriptor("request", "Request")))
    private fun catalog(vararg descriptors: ExtensionDescriptor) = ExtensionCatalog(listOf(ExtensionDescriptorProvider { descriptors.toList() }), mapper)

    @Test fun `all registration rejected atomically for duplicates invalid and capacity`() {
        assertFailsWith<IllegalArgumentException> { catalog(descriptor(), descriptor()) }
        val error = assertFailsWith<IllegalArgumentException> { catalog(descriptor().copy(name = "CANARY".repeat(100))) }
        assertFalse(error.message!!.contains("CANARY"))
        assertFailsWith<IllegalArgumentException> { catalog(*(1..101).map { descriptor("$it.0.0") }.toTypedArray()) }
        assertEquals(100, catalog(*(1..100).map { descriptor("$it.0.0") }.toTypedArray()).list().extensions.size)
    }
    @Test fun `descriptor byte limit counts UTF8 at inclusive boundary`() {
        val base = descriptor().copy(actions = (1..6).map { n -> ActionDescriptor("action-$n", "Action", configuration = (1..100).map { FieldDescriptor("field-$it", "Field", "string", help = "") }) })
        fun sized(target: Int): ExtensionDescriptor {
            var remaining = target - mapper.writeValueAsBytes(base).size
            val result = base.copy(actions = base.actions.map { action -> action.copy(configuration = action.configuration.map { field ->
                val bytes = minOf(2000, remaining)
                remaining -= bytes
                // Include multibyte UTF-8 while filling an exact serialized byte budget.
                field.copy(help = "é".repeat(bytes / 2) + if (bytes % 2 == 1) "a" else "")
            }) })
            assertEquals(0, remaining)
            assertEquals(target, mapper.writeValueAsBytes(result).size)
            return result
        }
        assertNotNull(catalog(sized(1_048_576)).find("org.example.test", "1.0.0"))
        val error = assertFailsWith<IllegalArgumentException> { catalog(sized(1_048_577)) }
        assertEquals("Extension descriptor size exceeded", error.message)
    }
    @Test fun `sort numerical versions and preserve action order`() {
        val c = catalog(descriptor("1.2.0"), descriptor("1.10.0"), descriptor("2.0.0"), descriptor(id = "aaa.example"))
        assertEquals(listOf("aaa.example", "org.example.test", "org.example.test", "org.example.test"), c.list().extensions.map { it.id })
        assertEquals(listOf("2.0.0", "1.10.0", "1.2.0"), c.list().extensions.drop(1).map { it.version })
        assertNull(c.find("org.example.test", "1.0.0"))
        val ordered = descriptor().copy(actions = listOf(ActionDescriptor("z-last", "Z"), ActionDescriptor("a-first", "A")))
        assertEquals(listOf("z-last", "a-first"), catalog(ordered).find(ordered.id, ordered.version)!!.actions.map { it.id })
    }
    @Test fun `catalog snapshots nested input collections and refuses mutable exposure`() {
        val fields = mutableListOf(FieldDescriptor("endpoint", "Endpoint", "string"))
        val actions = mutableListOf(ActionDescriptor("request", "Request", configuration = fields))
        val c = catalog(descriptor().copy(actions = actions))
        fields.clear(); actions.clear()
        val found = c.find("org.example.test", "1.0.0")!!
        assertEquals(1, found.actions.single().configuration.size)
        assertFailsWith<UnsupportedOperationException> { (found.actions as MutableList).clear() }
        assertFailsWith<UnsupportedOperationException> { (found.actions.single().configuration as MutableList).clear() }
        assertEquals(1, c.list().extensions.single().actionCount)
    }
    @Test fun `API serializes bundled fields and safe exact lookup failures`() {
        val c = ExtensionCatalog(listOf(ExtensionCatalogConfiguration().bundledHttpExtension()), mapper)
        val mvc = MockMvcBuilders.standaloneSetup(ExtensionController(c)).build()
        mvc.perform(get("/extensions")).andExpect(status().isOk).andExpect(jsonPath("$.extensions[0].id").value("net.easybpm.http"))
        mvc.perform(get("/extensions/net.easybpm.http/versions/1.0.0")).andExpect(status().isOk)
            .andExpect(jsonPath("$.actions[0].configuration[2].type").value("secret-reference"))
            .andExpect(jsonPath("$.actions[0].inputs").isEmpty)
        mvc.perform(get("/extensions/net.easybpm.http/versions/2.0.0")).andExpect(status().isNotFound).andExpect(jsonPath("$.code").value("EXTENSION_NOT_FOUND"))
        mvc.perform(get("/extensions/INVALID/versions/latest")).andExpect(status().isBadRequest).andExpect(jsonPath("$.code").value("INVALID_EXTENSION_REFERENCE"))
    }
}
