package com.easy.bpm.extensions.sdk

import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.tools.ToolProvider
import kotlin.test.*

class ActionPacksTest {
    private val workspace = Files.createTempDirectory("action-pack-test-")
    private val root = Files.createDirectory(workspace.resolve("extensions"))
    private val canary = "easybpm.action.pack.test.canary"
    private val service = "META-INF/services/${ExtensionPackageProvider::class.java.name}"

    @BeforeTest fun reset() { System.clearProperty(canary) }
    @AfterTest fun cleanup() { System.clearProperty(canary); workspace.toFile().deleteRecursively() }
    private fun rejected(code: String, action: () -> Unit) {
        val error = assertFailsWith<ActionPackException>(block = action)
        assertEquals(code, error.code); assertContains(error.message.orEmpty(), code); assertNull(error.cause); assertFalse(error.toString().contains("SECRET_CANARY"))
    }

    @Test fun `missing and empty roots preserve no-pack installations and invalid roots fail`() {
        assertEquals("Action Pack rejected: PACK_MANIFEST_INVALID", ActionPackException("SECRET_CANARY").message)
        ActionPacks.open(workspace.resolve("missing")).use { assertTrue(it.packages().isEmpty()) }
        ActionPacks.open(root).use { assertTrue(it.packages().isEmpty()) }
        val file = Files.writeString(workspace.resolve("not-a-directory"), "SECRET_CANARY")
        rejected("PACK_DIRECTORY_INVALID") { ActionPacks.open(file) }
    }

    @Test fun `real Java providers dependencies exact versions and immutable lazy snapshots work`() {
        val first = pack(version = "1.0.0", value = "first")
        pack(version = "2.0.0", value = "second")
        assertEquals(ActionPackInfo("org.example.packed", "1.0.0", 1, 2), ActionPacks.verifyPack(first))
        assertNull(System.getProperty(canary), "Static verifier cannot initialize a provider")
        var snapshots = emptyList<Path>()
        ActionPacks.open(root).use { installation ->
            assertEquals(listOf("1.0.0", "2.0.0"), installation.packages().map { it.descriptor.version })
            // Dependencies have not been referenced yet. Original files cannot affect lazy loading.
            first.resolve("lib/helper.jar").toFile().writeBytes(byteArrayOf(0))
            val values = installation.packages().map { it.executors.getValue("run").execute(context(), emptyMap(), emptyMap())["value"] }
            assertEquals(listOf("first", "second"), values)
            snapshots = installation.packages().flatMap { (it.executors.getValue("run").javaClass.classLoader as URLClassLoader).urLs.map { url -> Path.of(url.toURI()) } }
            assertTrue(snapshots.all { Files.exists(it) })
            assertFailsWith<UnsupportedOperationException> { (installation.packages() as MutableList).clear() }
        }
        assertTrue(snapshots.all { Files.notExists(it) }, "Closing an installation removes its private JAR snapshots")
    }

    @Test fun `every pack preflight completes before any provider can initialize`() {
        pack(id = "org.example.a")
        val later = pack(id = "org.example.z")
        Files.writeString(later.resolve("lib/helper.jar"), "SECRET_CANARY")
        rejected("PACK_CHECKSUM_MISMATCH") { ActionPacks.open(root) }
        assertNull(System.getProperty(canary))
    }

    @Test fun `parent ServiceLoader registration resources are never rediscovered`() {
        pack()
        val parentServices = Files.createDirectory(workspace.resolve("parent-services"))
        val descriptor = parentServices.resolve(service)
        Files.createDirectories(descriptor.parent)
        Files.writeString(descriptor, "SECRET_CANARY.ParentProvider")
        URLClassLoader(arrayOf(parentServices.toUri().toURL()), ExtensionPackageProvider::class.java.classLoader).use { parent ->
            ActionPacks.open(root, parent).use { assertEquals("org.example.packed", it.packages().single().descriptor.id) }
        }
    }

    @Test fun `unsupported API malformed duplicate unknown manifest keys and path escapes reject before code`() {
        val directory = pack()
        val manifest = directory.resolve(ActionPacks.MANIFEST)
        val original = Files.readString(manifest)
        for ((value, code) in listOf(
            original.replace("runtimeApiVersion=1", "runtimeApiVersion=2") to "PACK_API_UNSUPPORTED",
            "$original\nid=org.example.packed\n" to "PACK_MANIFEST_INVALID",
            "$original\nunknown=SECRET_CANARY\n" to "PACK_MANIFEST_INVALID",
            original.replace("lib/provider.jar", "../provider.jar") to "PACK_MANIFEST_INVALID",
            original.replace("id=org.example.packed", "id=org.example.other") to "PACK_IDENTITY_MISMATCH",
            original.replace("jarCount=2", "jarCount=33") to "PACK_LIMIT"
        )) {
            Files.writeString(manifest, value)
            rejected(code) { ActionPacks.open(root) }
            assertNull(System.getProperty(canary))
        }
    }

    @Test fun `manifest exact size accepted and one byte over rejected without provider initialization`() {
        val directory = pack()
        val manifest = directory.resolve(ActionPacks.MANIFEST)
        val original = Files.readString(manifest)
        val atLimit = original + "#" + "x".repeat(65_536 - original.toByteArray().size - 1)
        Files.writeString(manifest, atLimit)
        assertEquals(2, ActionPacks.verifyPack(directory).jarCount)
        Files.writeString(manifest, atLimit + "x")
        rejected("PACK_LIMIT") { ActionPacks.open(root) }
        assertNull(System.getProperty(canary))
    }

    @Test fun `unlisted jars and portable case collisions reject`() {
        val directory = pack()
        Files.copy(directory.resolve("lib/helper.jar"), directory.resolve("lib/unlisted.jar"))
        rejected("PACK_LAYOUT_INVALID") { ActionPacks.open(root) }
        Files.delete(directory.resolve("lib/unlisted.jar"))
        val manifest = directory.resolve(ActionPacks.MANIFEST)
        Files.writeString(manifest, Files.readString(manifest).replace("lib/helper.jar", "lib/PROVIDER.jar"))
        rejected("PACK_MANIFEST_INVALID") { ActionPacks.open(root) }
        assertNull(System.getProperty(canary))
    }

    @Test fun `bundled SDK platform and multi release protected classes reject before discovery`() {
        for (entry in listOf("com/easy/bpm/extensions/sdk/ActionExecutor.class", "org/springframework/Injected.class", "META-INF/versions/21/kotlin/Injected.class")) {
            val directory = pack(id = "org.example.blocked${root.toFile().listFiles()!!.size}")
            val jar = directory.resolve("lib/helper.jar")
            jar(jar, mapOf(entry to byteArrayOf(0)))
            writeManifest(directory)
            rejected("PACK_PROTECTED_CLASSES") { ActionPacks.verifyPack(directory) }
        }
        assertNull(System.getProperty(canary))
    }

    @Test fun `manifest class path jar index and ambiguous dependency classes cannot expand inventory`() {
        val directory = pack()
        val helper = directory.resolve("lib/helper.jar")
        jar(helper, mapOf("safe.txt" to byteArrayOf()), "https://SECRET_CANARY/unverified.jar")
        writeManifest(directory)
        rejected("PACK_JAR_INVALID") { ActionPacks.verifyPack(directory) }
        jar(helper, mapOf("META-INF/INDEX.LIST" to byteArrayOf()))
        writeManifest(directory)
        rejected("PACK_JAR_INVALID") { ActionPacks.verifyPack(directory) }
        val provider = directory.resolve("lib/provider.jar")
        Files.copy(provider, helper, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        writeManifest(directory)
        rejected("PACK_JAR_INVALID") { ActionPacks.verifyPack(directory) }
        assertNull(System.getProperty(canary))
    }

    @Test fun `BUG-PACK-3 duplicate and malformed jar manifests reject without JVM output or provider initialization`() {
        val directory = pack()
        val provider = directory.resolve("lib/provider.jar")
        val invalid = listOf(
            "Manifest-Version: 1.0\r\nSECRET_CANARY: one\r\nsecret_canary: two\r\n\r\n".toByteArray(),
            "Manifest-Version: 1.0\r\nSECRET_CANARY: one\r\n folded\r\nSECRET_CANARY: two\r\n\r\n".toByteArray(),
            "Manifest-Version: 1.0\r\n\r\nName: sample.txt\r\nSECRET_CANARY: one\r\nSecret_Canary: two\r\n\r\n".toByteArray(),
            "Manifest-Version: 1.0\r\n\r\nName: sample.txt\r\nSECRET_CANARY: one\r\n\r\nName: sample.txt\r\nSECRET_CANARY: two\r\n\r\n".toByteArray(),
            "Manifest-Version: 1.0\r\n\r\n orphan-SECRET_CANARY\r\n".toByteArray(),
            "Manifest-Version: 1.0\r\nSECRET_CANARY:value\r\n\r\n".toByteArray(),
            "Manifest-Version: 1.0\r\nSECRET_CANARY: ".toByteArray() + byteArrayOf(0xc3.toByte(), 0x28) + "\r\n\r\n".toByteArray()
        )
        for (bytes in invalid) {
            rawJarManifest(provider, bytes)
            writeManifest(directory)
            for (mode in listOf("verify", "open")) {
                val (stdout, stderr) = manifestProbe(directory, mode)
                assertEquals("PACK_REJECTED_PACK_JAR_INVALID", stdout.trim())
                assertTrue(stderr.isBlank(), "Rejected manifests cannot write to JVM stderr")
                assertFalse((stdout + stderr).contains("SECRET_CANARY"))
            }
        }
        assertNull(System.getProperty(canary))
    }

    @Test fun `valid folded Unicode main and named section manifest values retain JDK loading compatibility`() {
        val directory = pack()
        val provider = directory.resolve("lib/provider.jar")
        // A physical fold is permitted to split a UTF-8 code point. Decode only after unfolding bytes.
        val unicode = "Manifest-Version: 1.0\r\nTitle: ".toByteArray() + byteArrayOf(0xc3.toByte()) +
            "\r\n ".toByteArray() + byteArrayOf(0xa9.toByte()) +
            "\r\nClass-Path: \r\n \r\n\r\nName: sample-é.txt\r\nSHA-256-Digest: abc\r\n def\r\n\r\n".toByteArray()
        rawJarManifest(provider, unicode)
        writeManifest(directory)
        val (verified, verifyErrors) = manifestProbe(directory, "verify")
        assertEquals("PACK_ACCEPTED", verified.trim()); assertTrue(verifyErrors.isBlank())
        val (loaded, loadErrors) = manifestProbe(directory, "open")
        assertEquals("PACK_ACCEPTED\nPROVIDER_INITIALIZED", loaded.trim().replace("\r\n", "\n")); assertTrue(loadErrors.isBlank())
        rawJarManifest(provider, "Manifest-Version: 1.0\r\nClass-Path: \r\n SECRET_CANARY.jar\r\n\r\n".toByteArray())
        writeManifest(directory)
        val (denied, deniedErrors) = manifestProbe(directory, "open")
        assertEquals("PACK_REJECTED_PACK_JAR_INVALID", denied.trim()); assertTrue(deniedErrors.isBlank())
        assertFalse((denied + deniedErrors).contains("SECRET_CANARY"))
    }

    @Test fun `BUG-PACK-3 signed jar control loads but duplicate signature manifest attributes reject before JVM verification`() {
        val directory = pack()
        val provider = directory.resolve("lib/provider.jar")
        val keystore = workspace.resolve("fixture-signing.p12")
        jdkTool("keytool", "-genkeypair", "-alias", "fixture", "-keyalg", "RSA", "-keysize", "2048",
            "-keystore", keystore.toString(), "-storetype", "PKCS12", "-storepass", "fixture-password",
            "-keypass", "fixture-password", "-dname", "CN=Action Pack Test", "-validity", "1", "-noprompt")
        jdkTool("jarsigner", "-keystore", keystore.toString(), "-storepass", "fixture-password", "-keypass", "fixture-password",
            "-digestalg", "SHA-256", "-sigalg", "SHA256withRSA", "-sigfile", "QA", provider.toString(), "fixture")
        jdkTool("jarsigner", "-keystore", keystore.toString(), "-storepass", "fixture-password", "-keypass", "fixture-password",
            "-digestalg", "SHA-256", "-sigalg", "SHA256withRSA", "-sigfile", "QA", directory.resolve("lib/helper.jar").toString(), "fixture")
        writeManifest(directory)
        val (accepted, acceptedErrors) = manifestProbe(directory, "execute")
        assertEquals("PACK_ACCEPTED\nPROVIDER_INITIALIZED", accepted.trim().replace("\r\n", "\n"))
        assertTrue(acceptedErrors.isBlank(), "A valid signed provider must still load normally")
        val entries = rawJarEntries(provider)
        val signatureName = entries.keys.single { it.equals("META-INF/QA.SF", true) }
        val signature = entries.getValue(signatureName).toString(Charsets.UTF_8)
        val sectionEnd = signature.indexOf("\r\n\r\n")
        assertTrue(sectionEnd >= 0)
        val tampered = (signature.substring(0, sectionEnd + 2) + "SECRET_CANARY: one\r\nsecret_canary: two\r\n" + signature.substring(sectionEnd + 2)).toByteArray()
        for (name in listOf("META-INF/QA.SF", "meta-inf/qa.sf")) {
            val changed = entries.entries.associate { (key, value) -> if (key == signatureName) name to tampered else key to value }
            writeRawJar(provider, changed)
            writeManifest(directory)
            for (mode in listOf("verify", "open")) {
                val (stdout, stderr) = manifestProbe(directory, mode)
                assertEquals("PACK_REJECTED_PACK_JAR_INVALID", stdout.trim())
                assertTrue(stderr.isBlank(), "Signature manifest rejection cannot write raw JDK warnings")
                assertFalse((stdout + stderr).contains("SECRET_CANARY"))
            }
        }
        assertNull(System.getProperty(canary))
    }

    @Test fun `signature manifest metadata has the same inclusive 64 KiB preflight bound`() {
        val directory = pack()
        val provider = directory.resolve("lib/provider.jar")
        val entries = rawJarEntries(provider)
        val prefix = "Signature-Version: 1.0\n\n"
        val atLimit = (prefix + "\n".repeat(65_536 - prefix.length)).toByteArray()
        writeRawJar(provider, entries + ("meta-inf/qa.sf" to atLimit))
        writeManifest(directory)
        assertEquals(2, ActionPacks.verifyPack(directory).jarCount)
        writeRawJar(provider, entries + ("meta-inf/qa.sf" to atLimit + byteArrayOf(10)))
        writeManifest(directory)
        rejected("PACK_LIMIT") { ActionPacks.verifyPack(directory) }
        assertNull(System.getProperty(canary))
    }

    @Test fun `standard detached EC signatures retain normal Action loading`() {
        standardSignedPack("EC", "SHA256withECDSA", listOf("-groupname", "secp256r1"))
    }

    @Test fun `standard detached DSA signatures retain normal Action loading`() {
        standardSignedPack("DSA", "SHA256withDSA", listOf("-keysize", "2048"))
    }

    @Test fun `untouched jarsigner internal signature content is outside the detached only pack profile`() {
        val directory = pack()
        val provider = directory.resolve("lib/provider.jar")
        val keystore = signingKey("RSA", listOf("-keysize", "2048"))
        jdkTool("jarsigner", "-keystore", keystore.toString(), "-storepass", "fixture-password", "-keypass", "fixture-password",
            "-digestalg", "SHA-256", "-sigalg", "SHA256withRSA", "-internalsf", "-sigfile", "QA", provider.toString(), "fixture")
        // The signer-produced JAR is untouched and cryptographically verifiable; only its format is unsupported.
        jdkTool("jarsigner", "-verify", provider.toString())
        writeManifest(directory)
        for (mode in listOf("verify", "open")) {
            val (stdout, stderr) = manifestProbe(directory, mode)
            assertEquals("PACK_REJECTED_PACK_JAR_INVALID", stdout.trim())
            assertTrue(stderr.isBlank(), "Embedded signature content must reject before JDK parsing or provider initialization")
        }
        assertNull(System.getProperty(canary))
    }

    @Test fun `directory entries cannot hide compressed bytes and modular dependency descriptors are not classes`() {
        val directory = pack()
        val helper = directory.resolve("lib/helper.jar")
        jar(helper, mapOf("hidden/" to "SECRET_CANARY".toByteArray()))
        writeManifest(directory)
        rejected("PACK_JAR_INVALID") { ActionPacks.verifyPack(directory) }
        val provider = directory.resolve("lib/provider.jar")
        val bytes = providerBytes(provider)
        jar(provider, mapOf("example/pack/Provider.class" to bytes, service to "example.pack.Provider\n".toByteArray(), "module-info.class" to byteArrayOf(0)))
        jar(helper, mapOf("module-info.class" to byteArrayOf(0)))
        writeManifest(directory)
        assertEquals(2, ActionPacks.verifyPack(directory).jarCount)
        assertNull(System.getProperty(canary))
    }

    @Test fun `symlink roots and declared jar targets are not followed`() {
        val directory = pack()
        val link = workspace.resolve("linked-root")
        try { Files.createSymbolicLink(link, root) }
        catch (_: UnsupportedOperationException) { org.junit.jupiter.api.Assumptions.assumeTrue(false, "Host cannot create symlinks") }
        catch (_: java.nio.file.FileSystemException) { org.junit.jupiter.api.Assumptions.assumeTrue(false, "Host does not allow symlink creation") }
        rejected("PACK_DIRECTORY_INVALID") { ActionPacks.open(link) }
        val helper = directory.resolve("lib/helper.jar")
        val outside = workspace.resolve("outside.jar")
        Files.move(helper, outside)
        Files.createSymbolicLink(helper, outside)
        rejected("PACK_LAYOUT_INVALID") { ActionPacks.open(root) }
        assertNull(System.getProperty(canary))
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    fun `Windows junction directory reparse points are rejected`() {
        val script = workspace.resolve("create-junction.ps1")
        Files.writeString(script, "param([string]\$Link,[string]\$Target)\nNew-Item -ItemType Junction -Path \$Link -Target \$Target -ErrorAction Stop | Out-Null")
        val link = workspace.resolve("junction")
        val process = ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script.toString(), link.toString(), root.toString()).redirectErrorStream(true).start()
        assertTrue(process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS), "Junction fixture must finish")
        assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().readText())
        rejected("PACK_DIRECTORY_INVALID") { ActionPacks.open(link) }
        Files.delete(link)
        val pack = pack()
        val outside = workspace.resolve("outside-lib")
        Files.move(pack.resolve("lib"), outside)
        val libJunction = ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script.toString(), pack.resolve("lib").toString(), outside.toString()).redirectErrorStream(true).start()
        assertTrue(libJunction.waitFor(20, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(0, libJunction.exitValue(), libJunction.inputStream.bufferedReader().readText())
        rejected("PACK_LAYOUT_INVALID") { ActionPacks.verifyPack(pack) }
        Files.delete(pack.resolve("lib"))
    }

    @Test fun `service exact byte boundary accepted and one over rejected`() {
        val directory = pack()
        val provider = directory.resolve("lib/provider.jar")
        val providerClass = providerBytes(provider)
        val registration = "example.pack.Provider\n#"
        fun size(bytes: Int) {
            jar(provider, mapOf("example/pack/Provider.class" to providerClass, service to (registration + "x".repeat(bytes - registration.length)).toByteArray()))
            writeManifest(directory)
        }
        size(65_536); assertEquals(2, ActionPacks.verifyPack(directory).jarCount)
        size(65_537); rejected("PACK_LIMIT") { ActionPacks.verifyPack(directory) }
        assertNull(System.getProperty(canary))
    }

    @Test fun `expanded resource exact bound accepted and compressed bomb one over rejected`() {
        val directory = pack()
        val helper = directory.resolve("lib/helper.jar")
        fun resource(bytes: Long) {
            JarOutputStream(Files.newOutputStream(helper)).use { output ->
                output.putNextEntry(JarEntry("resource.bin"))
                val buffer = ByteArray(16_384)
                var remaining = bytes
                while (remaining > 0) { val count = minOf(buffer.size.toLong(), remaining).toInt(); output.write(buffer, 0, count); remaining -= count }
                output.closeEntry()
            }
            writeManifest(directory)
        }
        resource(67_108_864); ActionPacks.verifyPack(directory)
        resource(67_108_865); rejected("PACK_LIMIT") { ActionPacks.verifyPack(directory) }
        assertNull(System.getProperty(canary))
    }

    @Test fun `aggregate expanded byte bound includes every jar at exact limit and one over`() {
        val directory = pack()
        val provider = directory.resolve("lib/provider.jar")
        val helper = directory.resolve("lib/helper.jar")
        fun expanded(path: Path) = java.util.jar.JarFile(path.toFile()).use { jar -> jar.entries().asSequence().filter { !it.isDirectory }.sumOf { it.size } }
        jar(helper, emptyMap())
        val payload = 268_435_456L - expanded(provider) - expanded(helper)
        fun resources(extra: Boolean) {
            val manifest = Manifest().apply { mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0" }
            JarOutputStream(Files.newOutputStream(helper), manifest).use { output ->
                var remaining = payload
                val buffer = ByteArray(16_384)
                repeat(4) { index ->
                    output.putNextEntry(JarEntry("resource-$index.bin"))
                    var size = minOf(67_108_864L, remaining)
                    remaining -= size
                    while (size > 0) { val count = minOf(size, buffer.size.toLong()).toInt(); output.write(buffer, 0, count); size -= count }
                    output.closeEntry()
                }
                if (extra) { output.putNextEntry(JarEntry("one-more.bin")); output.write(0); output.closeEntry() }
            }
            writeManifest(directory)
        }
        resources(false); assertEquals(2, ActionPacks.verifyPack(directory).jarCount)
        resources(true); rejected("PACK_LIMIT") { ActionPacks.open(root) }
        assertNull(System.getProperty(canary))
    }

    private fun pack(id: String = "org.example.packed", version: String = "1.0.0", value: String = "ok"): Path {
        val source = Files.createTempDirectory(workspace, "java-")
        val classes = Files.createDirectory(source.resolve("classes"))
        val helper = source.resolve("Value.java")
        Files.writeString(helper, "package example.privateapi; public class Value { public static String value() { return \"$value\"; } }")
        val provider = source.resolve("Provider.java")
        Files.writeString(provider, """
            package example.pack;
            import java.util.*;
            import com.easy.bpm.extensions.sdk.*;
            public class Provider implements ExtensionPackageProvider {
                static { System.setProperty("$canary", "initialized"); }
                public List<ExtensionPackage> packages() {
                    ActionDescriptor action = new ActionDescriptor("run", "Run", null, "jvm", List.of(), List.of(), List.of(new FieldDescriptor("value", "Value", "string", true)));
                    ExtensionDescriptor descriptor = new ExtensionDescriptor(2, "$id", "$version", "Pack", null, List.of(action));
                    return List.of(new ExtensionPackage(1, descriptor, Map.of("run", (context, config, input) -> Map.of("value", example.privateapi.Value.value()))));
                }
            }
        """.trimIndent())
        val sdk = Path.of(ExtensionPackageProvider::class.java.protectionDomain.codeSource.location.toURI())
        val kotlin = Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI())
        val compiler = ToolProvider.getSystemJavaCompiler() ?: error("Java 21 compiler required")
        val diagnostics = java.io.ByteArrayOutputStream()
        assertEquals(0, compiler.run(null, diagnostics, diagnostics, "-classpath", "$sdk${java.io.File.pathSeparator}$kotlin", "-d", classes.toString(), helper.toString(), provider.toString()), diagnostics.toString())
        val directory = root.resolve(id).resolve(version)
        Files.createDirectories(directory.resolve("lib"))
        jar(directory.resolve("lib/provider.jar"), mapOf("example/pack/Provider.class" to Files.readAllBytes(classes.resolve("example/pack/Provider.class")), service to "example.pack.Provider\n".toByteArray()))
        jar(directory.resolve("lib/helper.jar"), mapOf("example/privateapi/Value.class" to Files.readAllBytes(classes.resolve("example/privateapi/Value.class"))))
        writeManifest(directory)
        return directory
    }
    private fun writeManifest(directory: Path) {
        val jars = Files.list(directory.resolve("lib")).use { it.sorted().toList() }
        val text = buildString {
            append("formatVersion=1\nid=${directory.parent.fileName}\nversion=${directory.fileName}\nruntimeApiVersion=1\njarCount=${jars.size}\n")
            jars.forEachIndexed { index, path ->
                val hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)).joinToString("") { "%02x".format(it) }
                append("jar.${index + 1}.path=lib/${path.fileName}\njar.${index + 1}.sha256=$hash\n")
            }
        }
        Files.writeString(directory.resolve(ActionPacks.MANIFEST), text)
    }
    private fun jar(path: Path, contents: Map<String, ByteArray>, classPath: String? = null) {
        val manifest = Manifest().apply { mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"; if (classPath != null) mainAttributes[Attributes.Name.CLASS_PATH] = classPath }
        JarOutputStream(Files.newOutputStream(path), manifest).use { output ->
            contents.forEach { (name, bytes) -> output.putNextEntry(JarEntry(name)); output.write(bytes); output.closeEntry() }
        }
    }
    private fun providerBytes(path: Path) = java.util.jar.JarFile(path.toFile()).use { jar -> jar.getInputStream(jar.getJarEntry("example/pack/Provider.class")).use { it.readAllBytes() } }
    private fun rawJarManifest(path: Path, manifest: ByteArray) {
        val contents = rawJarEntries(path).filterKeys { !it.equals("META-INF/MANIFEST.MF", true) }
        writeRawJar(path, linkedMapOf("META-INF/MANIFEST.MF" to manifest).apply { putAll(contents) })
    }
    private fun rawJarEntries(path: Path): Map<String, ByteArray> = java.util.zip.ZipFile(path.toFile()).use { zip -> zip.entries().asSequence()
        .filter { !it.isDirectory }.associate { entry -> entry.name to zip.getInputStream(entry).use { it.readAllBytes() } } }
    private fun writeRawJar(path: Path, contents: Map<String, ByteArray>) {
        JarOutputStream(Files.newOutputStream(path)).use { output ->
            contents.forEach { (name, bytes) -> output.putNextEntry(JarEntry(name)); output.write(bytes); output.closeEntry() }
        }
    }
    private fun jdkTool(name: String, vararg arguments: String) {
        val executable = Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").startsWith("Windows")) "$name.exe" else name)
        val output = Files.createTempFile(workspace, "jdk-tool-", ".txt")
        val process = ProcessBuilder(listOf(executable.toString()) + arguments).redirectErrorStream(true).redirectOutput(output.toFile()).start()
        try {
            assertTrue(process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS), "Fixture signing tool must finish")
            assertEquals(0, process.exitValue(), "Fixture signing tool must succeed")
        } finally { if (process.isAlive) process.destroyForcibly() }
    }
    private fun signingKey(algorithm: String, parameters: List<String>): Path {
        val keystore = workspace.resolve("fixture-signing-$algorithm.p12")
        val arguments = listOf("-genkeypair", "-alias", "fixture", "-keyalg", algorithm,
            "-keystore", keystore.toString(), "-storetype", "PKCS12", "-storepass", "fixture-password",
            "-keypass", "fixture-password", "-dname", "CN=Action Pack Test", "-validity", "1", "-noprompt") + parameters
        jdkTool("keytool", *arguments.toTypedArray())
        return keystore
    }
    private fun standardSignedPack(algorithm: String, signatureAlgorithm: String, parameters: List<String>) {
        val directory = pack()
        val provider = directory.resolve("lib/provider.jar")
        val keystore = signingKey(algorithm, parameters)
        jdkTool("jarsigner", "-keystore", keystore.toString(), "-storepass", "fixture-password", "-keypass", "fixture-password",
            "-digestalg", "SHA-256", "-sigalg", signatureAlgorithm, "-sigfile", "QA", provider.toString(), "fixture")
        writeManifest(directory)
        val (stdout, stderr) = manifestProbe(directory, "execute")
        assertEquals("PACK_ACCEPTED\nPROVIDER_INITIALIZED", stdout.trim().replace("\r\n", "\n"))
        assertTrue(stderr.isBlank(), "Standard detached signed Actions must execute normally")
    }
    private fun manifestProbe(directory: Path, mode: String): Pair<String, String> {
        val classpath = listOf(ActionPackManifestProbe::class.java, ExtensionPackageProvider::class.java, Unit::class.java)
            .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }.distinct().joinToString(java.io.File.pathSeparator)
        val executable = Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        val stdout = Files.createTempFile(workspace, "manifest-stdout-", ".txt")
        val stderr = Files.createTempFile(workspace, "manifest-stderr-", ".txt")
        val process = ProcessBuilder(executable.toString(), "-cp", classpath, ActionPackManifestProbe::class.java.name,
            directory.toString(), mode).redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start()
        try {
            assertTrue(process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS), "Manifest preflight subprocess must finish")
            assertEquals(0, process.exitValue(), "Manifest probe must exit normally")
            return Files.readString(stdout) to Files.readString(stderr)
        } finally { if (process.isAlive) process.destroyForcibly() }
    }
    private fun context() = object : ActionExecutionContext {
        override val invocationId = "test"
        override val attempt = 1
        override val deadline = Instant.now().plusSeconds(30)
        override fun secret(configurationFieldId: String): String = error("No secrets in fixture")
    }
}

/** Runs in a fresh JVM so actual JDK logger stderr cannot escape a cached in-process stream capture. */
object ActionPackManifestProbe {
    @JvmStatic fun main(args: Array<String>) {
        val directory = Path.of(args[0])
        try {
            if (args[1] == "verify") ActionPacks.verifyPack(directory)
            else ActionPacks.open(directory.parent.parent).use { installed ->
                if (args[1] == "execute") {
                    val context = object : ActionExecutionContext {
                        override val invocationId = "signed-fixture"
                        override val attempt = 1
                        override val deadline = Instant.now().plusSeconds(30)
                        override fun secret(configurationFieldId: String): String = error("No fixture secrets")
                    }
                    check(installed.packages().single().executors.getValue("run").execute(context, emptyMap(), emptyMap())["value"] == "ok")
                }
            }
            println("PACK_ACCEPTED")
        } catch (error: ActionPackException) {
            check(error.cause == null)
            println("PACK_REJECTED_${error.code}")
        }
        if (System.getProperty("easybpm.action.pack.test.canary") != null) println("PROVIDER_INITIALIZED")
    }
}
