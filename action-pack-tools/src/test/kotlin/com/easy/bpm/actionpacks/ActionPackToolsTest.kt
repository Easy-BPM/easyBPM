package com.easy.bpm.actionpacks

import com.easy.bpm.extensions.sdk.ActionPacks
import com.easy.bpm.extensions.sdk.ActionExecutionContext
import com.easy.bpm.extensions.sdk.ExtensionPackages
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipFile
import java.time.Instant
import javax.tools.ToolProvider
import kotlin.test.*

class ActionPackToolsTest {
    @TempDir lateinit var root: Path
    private val distribution get() = Path.of(System.getProperty("action.pack.tools.home"))

    @Test fun `standalone generated Java starter builds tests packs and executes through the public SDK`() {
        val project = root.resolve("independent starter")
        StarterProject.create(project, "org.example.starter", "1.2.3", distribution)
        // An actual separately compiled dependency must be packaged and resolved by the installed Action.
        val dependency = root.resolve("dependency"); Files.createDirectories(dependency.resolve("thirdparty"))
        val source = dependency.resolve("thirdparty/Helper.java")
        Files.writeString(source, "package thirdparty; public final class Helper { public static Object identity(Object value) { return value; } }")
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", dependency.toString(), source.toString()))
        Files.createDirectories(project.resolve("third-party"))
        JarOutputStream(Files.newOutputStream(project.resolve("third-party/helper.jar"))).use { jar ->
            jar.putNextEntry(JarEntry("thirdparty/Helper.class")); Files.copy(dependency.resolve("thirdparty/Helper.class"), jar); jar.closeEntry()
        }
        Files.writeString(project.resolve("build.gradle.kts"), "\ndependencies { implementation(files(\"third-party/helper.jar\")) }\n", java.nio.file.StandardOpenOption.APPEND)
        val action = project.resolve("src/main/java/com/example/actionpack/Action.java")
        Files.writeString(action, Files.readString(action).replace("inputs.get(\"payload\")", "thirdparty.Helper.identity(inputs.get(\"payload\"))"))
        val windows = System.getProperty("os.name").lowercase().contains("win")
        val command = if (windows) listOf("cmd.exe", "/c", "gradlew.bat", "test", "actionPack", "--no-daemon", "--console=plain")
            else listOf("sh", "./gradlew", "test", "actionPack", "--no-daemon", "--console=plain")
        val output = root.resolve("standalone-build.log")
        val builder = ProcessBuilder(command).directory(project.toFile()).redirectErrorStream(true).redirectOutput(output.toFile())
        // Do not inherit task-specific Gradle/JVM options into the independent consumer build.
        builder.environment().remove("GRADLE_OPTS")
        val process = builder.start()
        try {
            assertTrue(process.waitFor(180, TimeUnit.SECONDS), "Independent starter build timed out")
            assertEquals(0, process.exitValue(), Files.readString(output))
        } finally { if (process.isAlive) process.destroyForcibly() }
        assertTrue(Files.readString(output).contains("ACTION_PACK_STARTER_TEST_PASS"))
        val pack = project.resolve("build/action-packs/org.example.starter/1.2.3")
        val info = ActionPacks.verifyPack(pack)
        assertEquals("org.example.starter", info.id)
        assertEquals("1.2.3", info.version)
        assertEquals(2, info.jarCount)
        val zip = project.resolve("build/action-packs/org.example.starter-1.2.3.zip")
        ZipFile(zip.toFile()).use { archive ->
            val names = archive.entries().asSequence().map { it.name }.toList()
            assertTrue("org.example.starter/1.2.3/action-pack.properties" in names)
            assertEquals(3, names.size)
        }
        val jar = Files.list(pack.resolve("lib")).use { files -> files.filter { it.fileName.toString() != "helper.jar" }.toList().single() }
        ZipFile(jar.toFile()).use { archive ->
            val entries = archive.entries().asSequence().map { it.name }.toList()
            assertTrue("META-INF/services/com.easy.bpm.extensions.sdk.ExtensionPackageProvider" in entries)
            assertFalse(entries.any { it.startsWith("com/easy/bpm/") || it.startsWith("kotlin/") })
        }
        val installationRoot = project.resolve("build/action-packs")
        // Only versioned directories belong in the installation root; transfer ZIP remains outside it.
        Files.delete(zip)
        ActionPacks.open(installationRoot).use { installation ->
            val packages = installation.packages()
            assertEquals("org.example.starter", ExtensionPackages.validate(packages).single().descriptor.id)
            val context = object : ActionExecutionContext {
                override val invocationId = "installed-starter-test"
                override val attempt = 1
                override val deadline = Instant.now().plusSeconds(30)
                override fun secret(configurationFieldId: String): String = error("No secret field declared")
            }
            val payload = mapOf("nested" to listOf(false, null, 2))
            val result = packages.single().executors.getValue("execute").execute(context, emptyMap(), mapOf("payload" to payload))
            assertEquals(payload, result["result"])
        }
        assertFailsWith<Exception> { PackBuilder.build(project.resolve("build/action-pack-input"), project.resolve("build/action-packs"), "org.example.starter", "1.2.3") }
        Files.write(jar, byteArrayOf(1, 2, 3))
        assertFailsWith<Exception> { ActionPacks.verifyPack(pack) }
    }

    @Test fun `installed CLI initializes a project and emits safe fixed errors`() {
        val javaExe = Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").lowercase().contains("win")) "java.exe" else "java")
        val jars = Files.list(distribution.resolve("lib")).use { files -> files.filter { it.fileName.toString().endsWith(".jar") }.toList() }
        val classpath = jars.joinToString(java.io.File.pathSeparator) { it.toString() }
        fun run(vararg args: String): Pair<Int, String> {
            val child = ProcessBuilder(listOf(javaExe.toString(), "-cp", classpath, "com.easy.bpm.actionpacks.ToolKt") + args).redirectErrorStream(true).start()
            try {
                assertTrue(child.waitFor(20, TimeUnit.SECONDS))
                return child.exitValue() to child.inputStream.bufferedReader().readText()
            } finally { if (child.isAlive) child.destroyForcibly() }
        }
        val target = root.resolve("CLI project")
        val created = run("init", target.toString(), "--id", "org.example.cli", "--version", "1.0.0")
        assertEquals(0, created.first, created.second)
        assertEquals("ACTION_PACK_STARTER_CREATED", created.second.trim())
        assertTrue(Files.isRegularFile(target.resolve("gradlew.bat")))
        val invalid = run("verify", root.resolve("SECRET_CANARY").toString())
        assertEquals(2, invalid.first)
        assertFalse(invalid.second.contains("SECRET_CANARY"))
        assertTrue(invalid.second.trim().matches(Regex("Action Pack command failed: [A-Z_]+")))
        assertEquals(2, run("init", "--id").first)
        assertTrue(run("--help").second.contains("verify <extension-id/version-directory>"))
    }

    @Test fun `starter refuses invalid identities and existing target without replacing contents`() {
        val target = root.resolve("existing")
        Files.createDirectories(target)
        Files.writeString(target.resolve("keep.txt"), "keep")
        assertEquals("TARGET_EXISTS", assertFailsWith<ToolFailure> { StarterProject.create(target, "org.example.valid", "1.0.0", distribution) }.code)
        assertEquals("keep", Files.readString(target.resolve("keep.txt")))
        for ((id, version) in listOf("../escape" to "1.0.0", "org.example.valid" to "1.0.0-beta", "org.example.valid" to "../escape")) {
            assertEquals("INVALID_IDENTITY", assertFailsWith<ToolFailure> { StarterProject.create(root.resolve("bad"), id, version, distribution) }.code)
        }
    }

    @Test fun `builder rejects loose inputs case collisions and invalid names before output`() {
        val input = root.resolve("input"); Files.createDirectories(input)
        Files.writeString(input.resolve("note.txt"), "not an artifact")
        assertEquals("INVALID_INVENTORY", assertFailsWith<ToolFailure> { PackBuilder.build(input, root.resolve("output"), "org.example.valid", "1.0.0") }.code)
        Files.delete(input.resolve("note.txt"))
        Files.write(input.resolve("valid.jar"), byteArrayOf(1))
        Files.write(input.resolve("bad name.jar"), byteArrayOf(1))
        assertEquals("INVALID_INVENTORY", assertFailsWith<ToolFailure> { PackBuilder.build(input, root.resolve("output"), "org.example.valid", "1.0.0") }.code)
        assertFalse(Files.exists(root.resolve("output")))
    }

    @Test fun `junction or symlink ancestors cannot redirect generated output or cleanup`() {
        val real = root.resolve("real"); Files.createDirectories(real)
        val sentinel = real.resolve("keep.txt"); Files.writeString(sentinel, "keep")
        val alias = root.resolve("alias")
        if (System.getProperty("os.name").lowercase().contains("win")) {
            val command = ProcessBuilder("cmd.exe", "/c", "mklink", "/J", alias.toString(), real.toString()).redirectErrorStream(true).start()
            val done = command.waitFor(10, TimeUnit.SECONDS)
            org.junit.jupiter.api.Assumptions.assumeTrue(done && command.exitValue() == 0, "Host cannot create a directory junction")
        } else {
            try { Files.createSymbolicLink(alias, real) }
            catch (_: Exception) { org.junit.jupiter.api.Assumptions.assumeTrue(false, "Host cannot create directory symlinks") }
        }
        try {
            assertEquals("INVALID_PATH", assertFailsWith<ToolFailure> { StarterProject.create(alias.resolve("new-starter"), "org.example.valid", "1.0.0", distribution) }.code)
            assertFalse(Files.exists(real.resolve("new-starter")))
            val input = root.resolve("jars"); Files.createDirectories(input); Files.write(input.resolve("test.jar"), byteArrayOf(1))
            assertEquals("INVALID_PATH", assertFailsWith<ToolFailure> { PackBuilder.build(input, alias.resolve("packs"), "org.example.valid", "1.0.0") }.code)
            assertFalse(Files.exists(real.resolve("packs")))
            assertEquals("INVALID_PATH", assertFailsWith<ToolFailure> { StarterProject.create(root.resolve("from-junction"), "org.example.valid", "1.0.0", alias) }.code)
            deleteOwned(alias)
            assertEquals("keep", Files.readString(sentinel))
        } finally { Files.deleteIfExists(alias) }
    }
}
