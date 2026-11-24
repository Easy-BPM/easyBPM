package com.easy.bpm.extensions.sdk

import kotlin.test.*

class ExtensionValidatorTest {
    private fun descriptor() = ExtensionDescriptor(id = "org.example.crm", version = "1.0.0", name = "CRM", actions = listOf(ActionDescriptor("lookup", "Lookup")))
    private fun codes(d: ExtensionDescriptor) = ExtensionValidator.validate(d).map { it.code }

    @Test fun `valid consumer with every supported field type`() {
        val fields = listOf("string", "number", "boolean", "json", "secret-reference").mapIndexed { i, type -> FieldDescriptor("field-$i", "Field", type) }
        assertTrue(ExtensionValidator.validate(descriptor().copy(actions = listOf(ActionDescriptor("lookup", "Lookup", configuration = fields)))).isEmpty())
    }
    @Test fun `release versions reject aliases leading zero overflow and qualifiers`() {
        listOf("latest", "1", "01.0.0", "1.0.0-beta", "1.0.0+build", "2147483648.0.0", "1.-1.0").forEach {
            assertContains(codes(descriptor().copy(version = it)), "INVALID_VERSION")
        }
        assertTrue(codes(descriptor().copy(version = "2147483647.2147483647.2147483647")).isEmpty())
    }
    @Test fun `identity and metadata inclusive boundaries`() {
        val exactId = "a." + "b".repeat(126)
        assertTrue(codes(descriptor().copy(id = exactId, name = "n".repeat(120), description = "d".repeat(2000))).isEmpty())
        assertContains(codes(descriptor().copy(id = exactId + "b")), "INVALID_ID")
        assertContains(codes(descriptor().copy(name = "n".repeat(121))), "LIMIT_EXCEEDED")
        assertContains(codes(descriptor().copy(description = "d".repeat(2001))), "LIMIT_EXCEEDED")
        listOf("a", "Org.example", "org..example", "../secret", "é.example").forEach { assertContains(codes(descriptor().copy(id = it)), "INVALID_ID") }
        assertContains(codes(descriptor().copy(name = " ")), "REQUIRED_FIELD")
        assertContains(codes(descriptor().copy(schemaVersion = 2)), "INVALID_SCHEMA_VERSION")
    }
    @Test fun `actions fields and diagnostics are bounded and duplicate identities rejected`() {
        val action = ActionDescriptor("lookup", "Lookup")
        assertContains(codes(descriptor().copy(actions = emptyList())), "REQUIRED_FIELD")
        assertContains(codes(descriptor().copy(actions = listOf(action, action))), "DUPLICATE_ID")
        val hundred = (1..100).map { ActionDescriptor("action-$it", "Action") }
        assertTrue(codes(descriptor().copy(actions = hundred)).isEmpty())
        assertContains(codes(descriptor().copy(actions = hundred + action)), "LIMIT_EXCEEDED")
        val fields = (1..100).map { FieldDescriptor("field-$it", "Label", "string") }
        assertTrue(codes(descriptor().copy(actions = listOf(action.copy(configuration = fields)))).isEmpty())
        assertContains(codes(descriptor().copy(actions = listOf(action.copy(configuration = fields + fields.first())))), "LIMIT_EXCEEDED")
        assertContains(codes(descriptor().copy(actions = listOf(action.copy(inputs = listOf(fields.first(), fields.first()))))), "DUPLICATE_ID")
        assertTrue(ExtensionValidator.validate(descriptor().copy(actions = List(1000) { action.copy(id = "!", name = "") })).size <= 100)
    }
    @Test fun `field and action constraints have deterministic paths and safe errors`() {
        val field = FieldDescriptor("x".repeat(64), "L".repeat(120), "string", help = "h".repeat(2000))
        val action = ActionDescriptor("a".repeat(64), "A".repeat(120), "d".repeat(2000), configuration = listOf(field))
        assertTrue(codes(descriptor().copy(actions = listOf(action))).isEmpty())
        assertContains(codes(descriptor().copy(actions = listOf(action.copy(id = action.id + "a")))), "INVALID_ID")
        listOf(
            action.copy(name = "A".repeat(121)), action.copy(description = "d".repeat(2001)),
            action.copy(configuration = listOf(field.copy(id = field.id + "x"))),
            action.copy(configuration = listOf(field.copy(label = "L".repeat(121)))),
            action.copy(configuration = listOf(field.copy(help = "h".repeat(2001))))
        ).forEach { assertTrue(codes(descriptor().copy(actions = listOf(it))).isNotEmpty()) }
        val invalid = descriptor().copy(actions = listOf(action.copy(kind = "SECRET-CANARY", inputs = listOf(field.copy(id = "!", label = "", type = "secret-reference", help = "h".repeat(2001))))))
        val issues = ExtensionValidator.validate(invalid)
        assertContains(issues.map { it.code }, "INVALID_ACTION_KIND")
        assertContains(issues.map { it.code }, "SECRET_REFERENCE_NOT_ALLOWED")
        assertContains(issues.map { it.path }, "actions[0].inputs[0].id")
        assertEquals(issues, ExtensionValidator.validate(invalid))
        assertFalse(issues.toString().contains("SECRET-CANARY"))
        assertContains(codes(descriptor().copy(actions = listOf(action.copy(outputs = listOf(field.copy(type = "unknown")))))), "INVALID_FIELD_TYPE")
        assertContains(codes(descriptor().copy(actions = listOf(action.copy(outputs = listOf(field.copy(type = "secret-reference")))))), "SECRET_REFERENCE_NOT_ALLOWED")
    }
}
