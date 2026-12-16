package com.easy.bpm.extensions.runtime

import com.fasterxml.jackson.databind.JsonNode
import com.vladmihalcea.hibernate.type.json.JsonBinaryType
import jakarta.persistence.*
import org.hibernate.annotations.Type
import java.time.Instant
import java.util.UUID

/** JPA schema mapping also supports existing Hibernate-only test environments; writes use explicit fenced SQL. */
@Entity @Table(name = "extension_invocation")
class ExtensionInvocation(
    @Id val id: UUID = UUID.randomUUID(),
    val processInstanceId: Long = 0,
    val nodeId: String = "",
    val extensionId: String = "",
    val extensionVersion: String = "",
    val actionId: String = "",
    val fingerprint: String = "",
    @Type(JsonBinaryType::class) @Column(columnDefinition = "jsonb") val snapshot: JsonNode = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode(),
    val attempt: Int = 1,
    val state: String = "PENDING",
    val fence: UUID? = null,
    val deadline: Instant? = null,
    @Type(JsonBinaryType::class) @Column(columnDefinition = "jsonb") val result: JsonNode? = null,
    val failureCode: String? = null,
    val active: Boolean = true,
    val applied: Boolean = false,
    val queuedAt: Instant = Instant.now(),
    val createdAt: Instant = Instant.now(),
    val updatedAt: Instant = Instant.now(),
    @get:com.fasterxml.jackson.annotation.JsonIgnore
    @Column(name = "execution_token_id") val executionTokenId: UUID? = null
)

@Entity @Table(name = "extension_invocation_attempt")
@IdClass(ExtensionAttemptKey::class)
class ExtensionInvocationAttempt(
    @Id val invocationId: UUID = UUID.randomUUID(), @Id val attempt: Int = 1,
    val state: String = "PENDING", val reason: String? = null, val updatedAt: Instant = Instant.now()
)
data class ExtensionAttemptKey(val invocationId: UUID = UUID.randomUUID(), val attempt: Int = 1) : java.io.Serializable
