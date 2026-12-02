package com.easy.bpm.extensions

import com.easy.bpm.extensions.sdk.*
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.Collections

/** An operator supplies providers as application beans at deployment, never through an HTTP install API. */
fun interface ExtensionDescriptorProvider { fun descriptors(): List<ExtensionDescriptor> }

data class ExtensionSummary(val id: String, val version: String, val name: String, val description: String?, val actionCount: Int)
data class ExtensionList(val extensions: List<ExtensionSummary>)

class ExtensionCatalog(providers: List<ExtensionDescriptorProvider>, mapper: ObjectMapper) {
    private val descriptors: List<ExtensionDescriptor>
    init {
        val registered = ArrayList<ExtensionDescriptor>()
        val keys = HashSet<Pair<String, String>>()
        for (provider in providers) {
            val supplied = provider.descriptors()
            require(supplied.size <= 100 && registered.size + supplied.size <= 100) { "Extension catalog capacity exceeded" }
            for (descriptor in supplied) {
                val issues = ExtensionValidator.validate(descriptor)
                require(issues.isEmpty()) { "Invalid extension descriptor: ${issues.take(10).joinToString { "${it.path}:${it.code}" }}" }
                require(keys.add(descriptor.id to descriptor.version)) { "Duplicate extension registration" }
                require(mapper.writeValueAsBytes(descriptor).size <= 1_048_576) { "Extension descriptor size exceeded" }
                registered.add(snapshot(descriptor))
            }
        }
        descriptors = Collections.unmodifiableList(registered.sortedWith { left, right ->
            val identity = left.id.compareTo(right.id)
            if (identity != 0) identity else {
                val l = ExtensionValidator.versionParts(left.version)!!
                val r = ExtensionValidator.versionParts(right.version)!!
                (0..2).asSequence().map { r[it].compareTo(l[it]) }.firstOrNull { it != 0 } ?: 0
            }
        })
    }
    fun list() = ExtensionList(descriptors.map { ExtensionSummary(it.id, it.version, it.name, it.description, it.actions.size) })
    fun find(id: String, version: String) = descriptors.firstOrNull { it.id == id && it.version == version }

    private fun snapshot(d: ExtensionDescriptor): ExtensionDescriptor = d.copy(actions = freeze(d.actions.map { a ->
        a.copy(configuration = freeze(a.configuration), inputs = freeze(a.inputs), outputs = freeze(a.outputs))
    }))
    private fun <T> freeze(values: List<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
}

@Configuration
class ExtensionCatalogConfiguration {
    @Bean fun bundledHttpExtension() = ExtensionDescriptorProvider { listOf(
        ExtensionDescriptor(id = "net.easybpm.http", version = "1.0.0", name = "HTTP", actions = listOf(
            ActionDescriptor(id = "request", name = "HTTP request", configuration = listOf(
                FieldDescriptor("endpoint", "Endpoint", "string", true),
                FieldDescriptor("method", "Method", "string", true, "GET, POST, PUT or DELETE"),
                FieldDescriptor("auth-reference", "Authentication reference", "secret-reference"),
                FieldDescriptor("body", "Body", "json")
            ))
        ))
    ) }
    @Bean fun extensionCatalog(providers: List<ExtensionDescriptorProvider>, mapper: ObjectMapper, installed: com.easy.bpm.extensions.runtime.InstalledExtensionPackages) =
        ExtensionCatalog(providers + ExtensionDescriptorProvider { installed.packages().map { it.descriptor } }, mapper)
}
