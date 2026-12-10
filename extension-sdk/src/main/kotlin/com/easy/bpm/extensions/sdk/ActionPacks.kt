package com.easy.bpm.extensions.sdk

import java.io.Closeable
import java.io.ByteArrayOutputStream
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Enumeration
import java.util.Locale
import java.util.Properties
import java.util.jar.JarFile

/** Fixed diagnostics only: manifests, paths and provider exceptions never become error details. */
class ActionPackException(reason: String) : IllegalArgumentException("Action Pack rejected: ${safeActionPackReason(reason)}") {
    val code = safeActionPackReason(reason)
}

private fun safeActionPackReason(reason: String): String =
    reason.takeIf { it in setOf("PACK_DIRECTORY_INVALID", "PACK_LAYOUT_INVALID", "PACK_MANIFEST_INVALID",
        "PACK_API_UNSUPPORTED", "PACK_LIMIT", "PACK_CHECKSUM_MISMATCH", "PACK_JAR_INVALID",
        "PACK_PROTECTED_CLASSES", "PACK_PROVIDER_INVALID", "PACK_IDENTITY_MISMATCH") } ?: "PACK_MANIFEST_INVALID"

data class ActionPackInfo(val id: String, val version: String, val runtimeApiVersion: Int, val jarCount: Int)

/**
 * A startup-only installation. Owns verified private JAR snapshots and per-pack classloaders until close.
 * Installed providers are trusted JVM code, not sandboxed. Parent platform classes retain precedence.
 */
class ActionPacks private constructor(
    private val installed: List<ExtensionPackage>,
    private val loaders: List<URLClassLoader>,
    private val staging: Path?
) : Closeable {
    fun packages(): List<ExtensionPackage> = installed
    override fun close() {
        loaders.forEach { try { it.close() } catch (_: Exception) { } }
        staging?.let { removeOwnedTree(it) }
    }

    companion object {
        const val MANIFEST = "action-pack.properties"
        private const val SERVICE = "META-INF/services/com.easy.bpm.extensions.sdk.ExtensionPackageProvider"
        private const val MAX_MANIFEST = 65_536L
        private const val MAX_JAR = 67_108_864L
        private const val MAX_TOTAL = 268_435_456L
        private val protected = listOf("java/", "javax/", "jakarta/", "kotlin/", "kotlinx/", "com/easy/bpm/",
            "org/springframework/", "org/hibernate/", "org/slf4j/", "ch/qos/logback/", "org/apache/logging/",
            "com/fasterxml/", "io/micrometer/")
        private val jarName = Regex("lib/[A-Za-z0-9][A-Za-z0-9._-]{0,199}\\.jar")
        private val sha = Regex("[0-9a-f]{64}")

        /** Missing root means no directory-installed packs; an existing malformed root fails startup. */
        @JvmStatic @JvmOverloads
        fun open(root: Path, parent: ClassLoader = Thread.currentThread().contextClassLoader
            ?: ExtensionPackageProvider::class.java.classLoader): ActionPacks {
            var staging: Path? = null
            val loaders = ArrayList<URLClassLoader>()
            try {
                if (Files.notExists(root, NOFOLLOW_LINKS)) return ActionPacks(emptyList(), emptyList(), null)
                directory(root, "PACK_DIRECTORY_INVALID")
                val plans = scan(root)
                if (plans.isEmpty()) return ActionPacks(emptyList(), emptyList(), null)
                val snapshotRoot = privateDirectory()
                staging = snapshotRoot
                var total = 0L
                val expanded = ByteBudget()
                // Every pack is copied, checked and statically inspected before any provider can initialize.
                val snapshots = plans.mapIndexed { packIndex, plan ->
                    val directory = Files.createDirectory(snapshotRoot.resolve(packIndex.toString()))
                    val entries = HashSet<String>()
                    val jars = plan.jars.mapIndexed { index, jar ->
                        val target = directory.resolve("$index.jar")
                        val copied = snapshot(jar, target)
                        total += copied
                        if (total > MAX_TOTAL) fail("PACK_LIMIT")
                        inspectJar(target, entries, expanded)
                        target
                    }
                    if (SERVICE !in entries) fail("PACK_PROVIDER_INVALID")
                    Snapshot(plan.id, plan.version, jars)
                }
                val packages = ArrayList<ExtensionPackage>()
                for (snapshot in snapshots) {
                    val loader = PackClassLoader(snapshot.jars.map { it.toUri().toURL() }.toTypedArray(), parent)
                    loaders.add(loader)
                    val supplied = try { ExtensionPackages.discover(loader) }
                    catch (_: ExtensionPackageException) { fail("PACK_PROVIDER_INVALID") }
                    if (supplied.size != 1 || supplied.single().descriptor.schemaVersion != 2 ||
                        supplied.single().descriptor.id != snapshot.id || supplied.single().descriptor.version != snapshot.version) {
                        fail("PACK_IDENTITY_MISMATCH")
                    }
                    packages.add(supplied.single())
                }
                return ActionPacks(ExtensionPackages.validate(packages), loaders, staging)
            } catch (error: Throwable) {
                loaders.forEach { try { it.close() } catch (_: Exception) { } }
                staging?.let { removeOwnedTree(it) }
                if (error is VirtualMachineError || error is ThreadDeath) throw error
                if (error is ActionPackException) throw error
                throw ActionPackException("PACK_MANIFEST_INVALID")
            }
        }

        /** Static integrity/compatibility preflight only. Never constructs or calls a provider. */
        @JvmStatic fun verifyPack(packDirectory: Path): ActionPackInfo {
            var staging: Path? = null
            try {
                directory(packDirectory)
                directory(packDirectory.parent ?: fail("PACK_LAYOUT_INVALID"))
                val id = packDirectory.parent?.fileName?.toString() ?: fail("PACK_LAYOUT_INVALID")
                val version = packDirectory.fileName?.toString() ?: fail("PACK_LAYOUT_INVALID")
                if (!ExtensionValidator.isExtensionId(id) || ExtensionValidator.versionParts(version) == null) fail("PACK_LAYOUT_INVALID")
                val plan = manifest(packDirectory, id, version)
                val snapshotRoot = privateDirectory()
                staging = snapshotRoot
                val entries = HashSet<String>()
                var total = 0L
                val expanded = ByteBudget()
                plan.jars.forEachIndexed { index, jar ->
                    val target = snapshotRoot.resolve("$index.jar")
                    total += snapshot(jar, target)
                    if (total > MAX_TOTAL) fail("PACK_LIMIT")
                    inspectJar(target, entries, expanded)
                }
                if (SERVICE !in entries) fail("PACK_PROVIDER_INVALID")
                return ActionPackInfo(id, version, 1, plan.jars.size)
            } catch (error: Throwable) {
                if (error is VirtualMachineError || error is ThreadDeath) throw error
                if (error is ActionPackException) throw error
                throw ActionPackException("PACK_MANIFEST_INVALID")
            } finally { staging?.let { removeOwnedTree(it) } }
        }

        private data class JarPlan(val source: Path, val checksum: String)
        private data class Plan(val id: String, val version: String, val jars: List<JarPlan>)
        private data class Snapshot(val id: String, val version: String, val jars: List<Path>)
        private class ByteBudget(var expanded: Long = 0)
        private fun fail(code: String): Nothing = throw ActionPackException(code)
        private fun directory(path: Path, code: String = "PACK_LAYOUT_INVALID") {
            val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isDirectory || attributes.isSymbolicLink || attributes.isOther || !Files.isReadable(path)) fail(code)
        }
        private fun regular(path: Path) {
            val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isRegularFile || attributes.isSymbolicLink || attributes.isOther || !Files.isReadable(path)) fail("PACK_LAYOUT_INVALID")
        }
        private fun children(path: Path, maximum: Int): List<Path> = Files.newDirectoryStream(path).use { stream ->
            val result = ArrayList<Path>()
            for (entry in stream) {
                if (result.size == maximum) fail("PACK_LIMIT")
                result.add(entry)
            }
            result.sortedBy { it.fileName.toString() }
        }
        private fun scan(root: Path): List<Plan> {
            val plans = ArrayList<Plan>()
            for (extension in children(root, 100)) {
                directory(extension)
                val id = extension.fileName.toString()
                if (!ExtensionValidator.isExtensionId(id)) fail("PACK_LAYOUT_INVALID")
                for (versionDirectory in children(extension, 100)) {
                    if (plans.size == 100) fail("PACK_LIMIT")
                    directory(versionDirectory)
                    val version = versionDirectory.fileName.toString()
                    if (ExtensionValidator.versionParts(version) == null) fail("PACK_LAYOUT_INVALID")
                    plans.add(manifest(versionDirectory, id, version))
                }
            }
            return plans
        }
        private fun manifest(directory: Path, id: String, version: String): Plan {
            if (children(directory, 3).map { it.fileName.toString() }.toSet() != setOf(MANIFEST, "lib")) fail("PACK_LAYOUT_INVALID")
            val manifest = directory.resolve(MANIFEST)
            regular(manifest)
            if (Files.size(manifest) > MAX_MANIFEST) fail("PACK_LIMIT")
            val properties = object : Properties() {
                override fun put(key: Any, value: Any): Any? {
                    if (containsKey(key)) fail("PACK_MANIFEST_INVALID")
                    return super.put(key, value)
                }
            }
            Files.newInputStream(manifest, StandardOpenOption.READ, NOFOLLOW_LINKS).use { input ->
                val bytes = input.readNBytes(MAX_MANIFEST.toInt() + 1)
                if (bytes.size > MAX_MANIFEST) fail("PACK_LIMIT")
                val decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                properties.load(decoder.decode(ByteBuffer.wrap(bytes)).toString().reader())
            }
            if (properties.getProperty("formatVersion") != "1") fail("PACK_MANIFEST_INVALID")
            if (properties.getProperty("runtimeApiVersion") != "1") fail("PACK_API_UNSUPPORTED")
            if (properties.getProperty("id") != id || properties.getProperty("version") != version) fail("PACK_IDENTITY_MISMATCH")
            val count = properties.getProperty("jarCount")?.toIntOrNull() ?: fail("PACK_MANIFEST_INVALID")
            if (count !in 1..32) fail("PACK_LIMIT")
            val expectedKeys = mutableSetOf("formatVersion", "runtimeApiVersion", "id", "version", "jarCount")
            val filenames = HashSet<String>()
            val portableNames = HashSet<String>()
            val jars = (1..count).map { index ->
                expectedKeys.add("jar.$index.path"); expectedKeys.add("jar.$index.sha256")
                val name = properties.getProperty("jar.$index.path") ?: fail("PACK_MANIFEST_INVALID")
                val checksum = properties.getProperty("jar.$index.sha256") ?: fail("PACK_MANIFEST_INVALID")
                if (!jarName.matches(name) || !sha.matches(checksum) || !filenames.add(name) || !portableNames.add(name.lowercase(Locale.ROOT))) fail("PACK_MANIFEST_INVALID")
                val path = directory.resolve(name)
                JarPlan(path, checksum)
            }
            if (properties.stringPropertyNames() != expectedKeys) fail("PACK_MANIFEST_INVALID")
            val lib = directory.resolve("lib")
            directory(lib)
            if (children(lib, 32).map { "lib/${it.fileName}" }.toSet() != filenames) fail("PACK_LAYOUT_INVALID")
            jars.forEach { regular(it.source) }
            return Plan(id, version, jars)
        }
        private fun privateDirectory(): Path {
            val attributes = if (Files.getFileStore(Path.of(System.getProperty("java.io.tmpdir"))).supportsFileAttributeView("posix"))
                arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))) else emptyArray()
            return Files.createTempDirectory("easybpm-action-packs-", *attributes)
        }
        private fun snapshot(jar: JarPlan, target: Path): Long {
            if (Files.size(jar.source) > MAX_JAR) fail("PACK_LIMIT")
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            Files.newInputStream(jar.source, StandardOpenOption.READ, NOFOLLOW_LINKS).use { input ->
                Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
                    val buffer = ByteArray(16_384)
                    while (true) {
                        val count = input.read(buffer)
                        if (count == -1) break
                        size += count
                        if (size > MAX_JAR) fail("PACK_LIMIT")
                        digest.update(buffer, 0, count); output.write(buffer, 0, count)
                    }
                }
            }
            if (digest.digest().joinToString("") { "%02x".format(it) } != jar.checksum) fail("PACK_CHECKSUM_MISMATCH")
            return size
        }
        private fun inspectJar(path: Path, packEntries: MutableSet<String>, expanded: ByteBudget) {
            try {
                JarFile(path.toFile(), false).use { jar ->
                    var count = 0
                    val ownEntries = HashSet<String>()
                    val ownClasses = HashSet<String>()
                    val manifestNames = HashSet<String>()
                    val entries = jar.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (++count > 20_000) fail("PACK_LIMIT")
                        val name = entry.name
                        if (name.startsWith('/') || name.contains('\\') || name.contains('\u0000') || name.split('/').any { it == ".." || it == "." }) fail("PACK_JAR_INVALID")
                        if (entry.isDirectory) {
                            if (entry.size > 0 || jar.getInputStream(entry).use { it.read() } != -1) fail("PACK_JAR_INVALID")
                            continue
                        }
                        if (!ownEntries.add(name)) fail("PACK_JAR_INVALID")
                        if (name == SERVICE) packEntries.add(SERVICE)
                        val binaryName = name.replace(Regex("^META-INF/versions/[0-9]+/"), "")
                        if (binaryName.endsWith(".class") && binaryName != "module-info.class") ownClasses.add(binaryName)
                        if (binaryName.endsWith(".class") && protected.any { binaryName.startsWith(it) }) fail("PACK_PROTECTED_CLASSES")
                        if (name.equals("META-INF/INDEX.LIST", true)) fail("PACK_JAR_INVALID")
                        val isManifest = name.equals("META-INF/MANIFEST.MF", true)
                        // SignatureFileVerifier also feeds .SF bytes to the JDK manifest parser.
                        val isSignatureManifest = name.startsWith("META-INF/", true) && name.endsWith(".SF", true)
                        val isSignatureBlock = name.startsWith("META-INF/", true) && listOf(".RSA", ".DSA", ".EC").any { name.endsWith(it, true) }
                        val isManifestMetadata = isManifest || isSignatureManifest || isSignatureBlock
                        if (isManifestMetadata && !manifestNames.add(name.uppercase(Locale.ROOT))) fail("PACK_JAR_INVALID")
                        val limit = if (isManifestMetadata || name == SERVICE) MAX_MANIFEST else MAX_JAR
                        if (entry.size > limit) fail("PACK_LIMIT")
                        val captured = if (isManifestMetadata) ByteArrayOutputStream() else null
                        jar.getInputStream(entry).use { input ->
                            val buffer = ByteArray(16_384)
                            var bytes = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                bytes += read; expanded.expanded += read
                                if (bytes > limit || expanded.expanded > MAX_TOTAL) fail("PACK_LIMIT")
                                captured?.write(buffer, 0, read)
                            }
                        }
                        captured?.let {
                            if (isSignatureBlock) validateDetachedSignatureBlock(it.toByteArray())
                            else validateJarManifest(it.toByteArray())
                        }
                    }
                    if (ownClasses.any { !packEntries.add("class:$it") }) fail("PACK_JAR_INVALID")
                }
            } catch (error: Exception) {
                if (error is ActionPackException) throw error
                fail("PACK_JAR_INVALID")
            }
        }

        /**
         * Do not delegate untrusted bytes to java.util.jar.Manifest: its duplicate-attribute parser
         * emits raw header names to JVM logging before returning. Validate every section first,
         * including byte-level folding, so later JDK class loading sees only an unambiguous manifest.
         */
        private fun validateJarManifest(bytes: ByteArray) {
            data class Header(val name: String, val value: ByteArrayOutputStream)
            var pending: Header? = null
            var mainSection = true
            var sectionHasHeaders = false
            val attributes = HashSet<String>()
            val sections = HashSet<String>()
            fun commitHeader() {
                val header = pending ?: return
                if (!attributes.add(header.name)) fail("PACK_JAR_INVALID")
                val value = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(header.value.toByteArray())).toString()
                if (value.contains('\u0000')) fail("PACK_JAR_INVALID")
                if (!mainSection && !sectionHasHeaders) {
                    if (header.name != "name" || value.isEmpty() || !sections.add(value)) fail("PACK_JAR_INVALID")
                }
                if (mainSection && header.name == "class-path" && value.any { it != ' ' && it != '\t' }) fail("PACK_JAR_INVALID")
                sectionHasHeaders = true
                pending = null
            }
            if (bytes.isEmpty()) fail("PACK_JAR_INVALID")
            var offset = 0
            while (offset < bytes.size) {
                val start = offset
                while (offset < bytes.size && bytes[offset] != 10.toByte()) offset++
                // JDK manifest readers require a terminated physical line fitting their 512-byte buffer.
                if (offset == bytes.size || offset - start + 1 > 512) fail("PACK_JAR_INVALID")
                var end = offset
                if (end > start && bytes[end - 1] == 13.toByte()) end--
                if ((start until end).any { bytes[it] == 13.toByte() }) fail("PACK_JAR_INVALID")
                offset++
                if (end == start) {
                    commitHeader()
                    mainSection = false
                    sectionHasHeaders = false
                    attributes.clear()
                } else if (bytes[start] == 32.toByte()) {
                    val header = pending ?: fail("PACK_JAR_INVALID")
                    header.value.write(bytes, start + 1, end - start - 1)
                } else {
                    commitHeader()
                    var colon = start
                    while (colon < end && bytes[colon] != 58.toByte()) colon++
                    if (colon - start !in 1..70 || colon + 1 >= end || bytes[colon + 1] != 32.toByte()) fail("PACK_JAR_INVALID")
                    if ((start until colon).any { index ->
                        val char = bytes[index].toInt() and 255
                        char !in 65..90 && char !in 97..122 && char !in 48..57 && char != 45 && char != 95
                    }) fail("PACK_JAR_INVALID")
                    val name = String(bytes, start, colon - start, StandardCharsets.US_ASCII).lowercase(Locale.ROOT)
                    val value = ByteArrayOutputStream().apply { write(bytes, colon + 2, end - colon - 2) }
                    pending = Header(name, value)
                }
            }
            commitHeader()
        }

        /**
         * The v1 pack profile permits standard DER SignedData with detached content only. This
         * structural check prevents hidden embedded .SF text from reaching the JDK manifest parser.
         * It does not verify certificates, algorithms or signatures; that remains the JDK's job.
         */
        private fun validateDetachedSignatureBlock(bytes: ByteArray) {
            val der = SignatureDer(bytes)
            val outer = der.tree()
            if (outer.tag != 0x30) fail("PACK_JAR_INVALID")
            val contentInfo = der.children(outer)
            val signedDataOid = byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x07, 0x02)
            val dataOid = signedDataOid.copyOf().apply { this[lastIndex] = 0x01 }
            if (contentInfo.size != 2 || !der.oid(contentInfo[0], signedDataOid) || contentInfo[1].tag != 0xa0) fail("PACK_JAR_INVALID")
            val wrapped = der.children(contentInfo[1])
            if (wrapped.size != 1 || wrapped.single().tag != 0x30) fail("PACK_JAR_INVALID")
            val signedData = der.children(wrapped.single())
            if (signedData.size !in 4..6 || signedData[0].tag != 0x02 || signedData[0].start == signedData[0].end ||
                signedData[1].tag != 0x31 || signedData[2].tag != 0x30) fail("PACK_JAR_INVALID")
            val encapsulated = der.children(signedData[2])
            // Even an empty explicitly embedded eContent is outside the detached-only profile.
            if (encapsulated.size != 1 || !der.oid(encapsulated.single(), dataOid)) fail("PACK_JAR_INVALID")
            var next = 3
            if (signedData.getOrNull(next)?.tag == 0xa0) next++ // Optional certificates.
            if (signedData.getOrNull(next)?.tag == 0xa1) next++ // Optional CRLs.
            if (next != signedData.lastIndex || signedData[next].tag != 0x31) fail("PACK_JAR_INVALID")
        }

        private data class DerElement(val tag: Int, val start: Int, val end: Int)
        private class SignatureDer(private val bytes: ByteArray) {
            fun tree(): DerElement {
                val root = read(0, bytes.size)
                if (root.end != bytes.size) fail("PACK_JAR_INVALID")
                var nodes = 0
                fun walk(element: DerElement, depth: Int) {
                    if (++nodes > 10_000 || depth > 32) fail("PACK_JAR_INVALID")
                    if ((element.tag and 0x20) != 0) {
                        var offset = element.start
                        while (offset < element.end) {
                            val child = read(offset, element.end)
                            walk(child, depth + 1)
                            offset = child.end
                        }
                    }
                }
                walk(root, 0)
                return root
            }
            fun children(element: DerElement): List<DerElement> {
                val result = ArrayList<DerElement>()
                var offset = element.start
                while (offset < element.end) {
                    val child = read(offset, element.end)
                    result.add(child); offset = child.end
                }
                return result
            }
            fun oid(element: DerElement, value: ByteArray): Boolean = element.tag == 0x06 &&
                element.end - element.start == value.size && value.indices.all { bytes[element.start + it] == value[it] }
            private fun read(offset: Int, limit: Int): DerElement {
                if (offset < 0 || offset + 2 > limit) fail("PACK_JAR_INVALID")
                val tag = bytes[offset].toInt() and 255
                if (tag == 0 || (tag and 31) == 31) fail("PACK_JAR_INVALID") // No EOC or high-tag-number encodings.
                var cursor = offset + 1
                val first = bytes[cursor++].toInt() and 255
                var length = first.toLong()
                if (first >= 128) {
                    val count = first and 127
                    if (count !in 1..4 || cursor + count > limit || bytes[cursor] == 0.toByte()) fail("PACK_JAR_INVALID")
                    length = 0
                    repeat(count) { length = length * 256 + (bytes[cursor++].toInt() and 255) }
                    if (length < 128) fail("PACK_JAR_INVALID") // Long-form lengths must be minimal.
                }
                val end = cursor.toLong() + length
                if (end > limit) fail("PACK_JAR_INVALID")
                return DerElement(tag, cursor, end.toInt())
            }
        }
        private class PackClassLoader(urls: Array<URL>, parent: ClassLoader) : URLClassLoader(urls, parent) {
            override fun getResources(name: String): Enumeration<URL> = if (name == SERVICE) findResources(name) else super.getResources(name)
            override fun getResource(name: String): URL? = if (name == SERVICE) findResource(name) else super.getResource(name)
        }
        private fun removeOwnedTree(root: Path) {
            try { Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { try { Files.deleteIfExists(it) } catch (_: Exception) { } } } }
            catch (_: Exception) { }
        }
    }
}
