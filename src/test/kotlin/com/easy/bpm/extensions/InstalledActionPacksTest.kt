package com.easy.bpm.extensions

import com.easy.bpm.extensions.runtime.InstalledExtensionPackages
import com.easy.bpm.extensions.sdk.ActionPackException
import com.easy.bpm.extensions.sdk.ExtensionPackageException
import com.easy.bpm.extensions.sdk.ExtensionPackageProvider
import com.fasterxml.jackson.databind.ObjectMapper
import org.example.easybpm.CustomerExtensionProvider
import org.example.easybpm.CustomerTransformExecutor
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.*

class InstalledActionPacksTest {
    @Test fun `explicit missing root fails rather than silently omitting an intended installation`() {
        val workspace = Files.createTempDirectory("easybpm-installed-pack-test-")
        try {
            val error = assertFailsWith<ActionPackException> { InstalledExtensionPackages(ObjectMapper(), workspace.resolve("missing").toString()) }
            assertEquals("PACK_DIRECTORY_INVALID", error.code)
            assertContains(error.message.orEmpty(), "PACK_DIRECTORY_INVALID")
        } finally { workspace.toFile().deleteRecursively() }
    }

    @Test fun `empty directory retains legacy classpath catalog and explicit duplicate identity fails`() {
        val root = Files.createTempDirectory("easybpm-installed-pack-test-")
        try {
            val legacy = InstalledExtensionPackages(ObjectMapper(), root.toString())
            try { assertNotNull(legacy.find("org.example.customer", "1.0.0")) }
            finally { legacy.close() }
            val directory = Files.createDirectories(root.resolve("org.example.customer/1.0.0/lib"))
            val jar = directory.resolve("customer.jar")
            JarOutputStream(Files.newOutputStream(jar)).use { output ->
                for (type in listOf(CustomerExtensionProvider::class.java, CustomerTransformExecutor::class.java)) {
                    val resource = type.name.replace('.', '/') + ".class"
                    output.putNextEntry(JarEntry(resource))
                    type.classLoader.getResourceAsStream(resource)!!.use { it.copyTo(output) }
                    output.closeEntry()
                }
                output.putNextEntry(JarEntry("META-INF/services/${ExtensionPackageProvider::class.java.name}"))
                output.write("${CustomerExtensionProvider::class.java.name}\n".toByteArray())
                output.closeEntry()
            }
            val hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)).joinToString("") { "%02x".format(it) }
            Files.writeString(directory.parent.resolve("action-pack.properties"),
                "formatVersion=1\nid=org.example.customer\nversion=1.0.0\nruntimeApiVersion=1\njarCount=1\njar.1.path=lib/customer.jar\njar.1.sha256=$hash\n")
            val error = assertFailsWith<ExtensionPackageException> { InstalledExtensionPackages(ObjectMapper(), root.toString()) }
            assertEquals("DUPLICATE_PACKAGE", error.code)
        } finally { root.toFile().deleteRecursively() }
    }
}
