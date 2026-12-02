package com.easy.bpm.extensions.runtime

import com.easy.bpm.extensions.sdk.*
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.vladmihalcea.hibernate.type.json.JsonBinaryType
import jakarta.persistence.*
import org.hibernate.annotations.Type
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

@Entity @Table(name = "extension_definition_binding") @IdClass(ExtensionBindingKey::class)
class ExtensionDefinitionBinding(@Id val processDefinitionId: Long = 0, @Id val nodeId: String = "",
    @Type(JsonBinaryType::class) @Column(columnDefinition = "jsonb") val descriptor: JsonNode = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode(), val fingerprint: String = "")
data class ExtensionBindingKey(val processDefinitionId: Long = 0, val nodeId: String = "") : java.io.Serializable
data class PinnedExtensionDescriptor(val descriptor: ExtensionDescriptor, val fingerprint: String)

/** Server-owned deployment metadata, never trusted from uploaded BPMN. Allows exact remediation after package removal. */
@Component
class ExtensionDefinitionBindings(private val jdbc: JdbcTemplate, private val entityManager: EntityManager, private val installed: InstalledExtensionPackages, private val mapper: ObjectMapper) {
    fun capture(id: Long, definition: JsonNode) {
        entityManager.flush()
        definition.path("nodes").filter { it.path("config").has("extensionInvocation") }.forEach { node ->
            val reference = node.path("config").path("extensionInvocation")
            val descriptor = installed.find(reference.path("extensionId").asText(), reference.path("extensionVersion").asText())?.descriptor ?: throw ExtensionRuntimeException("PACKAGE_UNAVAILABLE")
            ExtensionJsonSupport.validate(mapper.valueToTree(descriptor), 1_048_576, mapper)
            jdbc.update("INSERT INTO extension_definition_binding(process_definition_id,node_id,descriptor,fingerprint) VALUES(?,?,CAST(? AS jsonb),?)", id, node.path("id").asText(), mapper.writeValueAsString(descriptor), installed.fingerprint(descriptor))
        }
    }
    fun get(id: Long, node: String): PinnedExtensionDescriptor? = jdbc.query("SELECT descriptor,fingerprint FROM extension_definition_binding WHERE process_definition_id=? AND node_id=?", { row, _ ->
        val d = mapper.readTree(row.getString("descriptor"))
        fun fields(values: JsonNode) = values.map { f -> FieldDescriptor(f.path("id").asText(), f.path("label").asText(), f.path("type").asText(), f.path("required").asBoolean(), f.get("help")?.takeUnless { it.isNull }?.asText()) }
        PinnedExtensionDescriptor(ExtensionDescriptor(d.path("schemaVersion").asInt(), d.path("id").asText(), d.path("version").asText(), d.path("name").asText(), d.get("description")?.takeUnless { it.isNull }?.asText(),
            d.path("actions").map { a -> ActionDescriptor(a.path("id").asText(), a.path("name").asText(), a.get("description")?.takeUnless { it.isNull }?.asText(), a.path("kind").asText(), fields(a.path("configuration")), fields(a.path("inputs")), fields(a.path("outputs"))) }), row.getString("fingerprint"))
    }, id, node).firstOrNull()
}
