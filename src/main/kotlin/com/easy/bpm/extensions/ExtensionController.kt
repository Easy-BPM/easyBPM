package com.easy.bpm.extensions

import com.easy.bpm.extensions.sdk.ExtensionValidator
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/extensions")
class ExtensionController(private val catalog: ExtensionCatalog) {
    @GetMapping fun list() = catalog.list()
    @GetMapping("/{id}/versions/{version}")
    fun version(@PathVariable id: String, @PathVariable version: String): ResponseEntity<*> {
        if (!ExtensionValidator.isExtensionId(id) || ExtensionValidator.versionParts(version) == null) {
            return ResponseEntity.badRequest().body(mapOf("code" to "INVALID_EXTENSION_REFERENCE", "message" to "Invalid extension reference"))
        }
        val descriptor = catalog.find(id, version)
            ?: return ResponseEntity.status(404).body(mapOf("code" to "EXTENSION_NOT_FOUND", "message" to "Extension version not found"))
        return ResponseEntity.ok(descriptor)
    }
}
