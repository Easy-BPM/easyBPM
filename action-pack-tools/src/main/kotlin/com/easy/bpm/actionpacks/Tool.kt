package com.easy.bpm.actionpacks

import com.easy.bpm.extensions.sdk.ActionPacks
import com.easy.bpm.extensions.sdk.ActionPackException
import com.easy.bpm.extensions.sdk.ExtensionValidator
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.name
import kotlin.system.exitProcess

/** Operator-owned diagnostics only. Never attaches arbitrary filesystem/provider exception details. */
class ToolFailure(val code: String) : IllegalArgumentException("Action Pack command failed: $code")

fun main(args: Array<String>) {
    try {
        when (args.firstOrNull()) {
            "help", "--help", "-h" -> println("""EasyBPM Action Pack tooling
init <new-directory> --id <extension-id> --version <numeric-version>
pack <jar-directory> --id <extension-id> --version <numeric-version> --output <build-directory>
verify <extension-id/version-directory>
Install only reviewed packs; matching checksums are not signatures. Restart every backend and worker replica after installation.""")
            "init" -> {
                val options = arguments(args, setOf("--id", "--version"))
                StarterProject.create(Path.of(args[1]), options.getValue("--id"), options.getValue("--version"), toolHome())
                println("ACTION_PACK_STARTER_CREATED")
            }
            "pack" -> {
                val options = arguments(args, setOf("--id", "--version", "--output"))
                PackBuilder.build(Path.of(args[1]), Path.of(options.getValue("--output")), options.getValue("--id"), options.getValue("--version"))
                println("ACTION_PACK_CREATED")
            }
            "verify" -> {
                if (args.size != 2) throw ToolFailure("INVALID_ARGUMENTS")
                ActionPacks.verifyPack(Path.of(args[1]))
                println("ACTION_PACK_VERIFIED")
            }
            else -> throw ToolFailure("INVALID_ARGUMENTS")
        }
    } catch (failure: Throwable) {
        if (failure is VirtualMachineError || failure is ThreadDeath) throw failure
        val code = when (failure) { is ToolFailure -> failure.code; is ActionPackException -> failure.code; else -> "PACK_REJECTED" }
        System.err.println("Action Pack command failed: $code")
        exitProcess(2)
    }
}

private fun arguments(args: Array<String>, expected: Set<String>): Map<String, String> {
    if (args.size != 2 + expected.size * 2) throw ToolFailure("INVALID_ARGUMENTS")
    val options = linkedMapOf<String, String>()
    for (i in 2 until args.size step 2) {
        if (args[i] !in expected || options.put(args[i], args[i + 1]) != null) throw ToolFailure("INVALID_ARGUMENTS")
    }
    if (options.keys != expected) throw ToolFailure("INVALID_ARGUMENTS")
    return options
}

private fun toolHome(): Path {
    val location = Path.of(StarterProject::class.java.protectionDomain.codeSource.location.toURI())
    if (!Files.isRegularFile(location, NOFOLLOW_LINKS) || location.parent.name != "lib") throw ToolFailure("USE_INSTALLED_DISTRIBUTION")
    return location.parent.parent
}

internal fun identity(id: String, version: String) {
    if (!ExtensionValidator.isExtensionId(id) || ExtensionValidator.versionParts(version) == null) throw ToolFailure("INVALID_IDENTITY")
}

object PackBuilder {
    /** Build immutable directory and transfer ZIP; refuses to replace an existing release. */
    fun build(input: Path, output: Path, id: String, version: String): Path {
        identity(id, version)
        safeDirectoryChain(input)
        if (!Files.isDirectory(input, NOFOLLOW_LINKS)) throw ToolFailure("INVALID_INPUT")
        val jars = Files.list(input).use { entries -> entries.limit(33).toList().sortedBy { it.name } }
        if (jars.isEmpty() || jars.size > 32 || jars.any { !ordinaryFile(it) || !it.name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.jar")) }) throw ToolFailure("INVALID_INVENTORY")
        if (jars.map { it.name.lowercase(Locale.ROOT) }.toSet().size != jars.size) throw ToolFailure("INVALID_INVENTORY")
        if (jars.any { Files.size(it) > 67_108_864L } || jars.sumOf { Files.size(it) } > 268_435_456L) throw ToolFailure("PACK_LIMIT")
        val root = output.toAbsolutePath().normalize()
        safeDirectoryChain(root)
        Files.createDirectories(root)
        safeDirectoryChain(root)
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw ToolFailure("INVALID_OUTPUT")
        val directory = root.resolve(id).resolve(version)
        val zip = root.resolve("$id-$version.zip")
        safeDirectoryChain(directory.parent)
        if (Files.exists(directory, NOFOLLOW_LINKS) || Files.exists(zip, NOFOLLOW_LINKS)) throw ToolFailure("RELEASE_EXISTS")
        val stage = Files.createTempDirectory(root, ".easybpm-action-pack-build-")
        try {
            val pack = stage.resolve(id).resolve(version)
            Files.createDirectories(pack.resolve("lib"))
            val inventory = StringBuilder("formatVersion=1\nid=$id\nversion=$version\nruntimeApiVersion=1\njarCount=${jars.size}\n")
            var totalCopied = 0L
            jars.forEachIndexed { index, jar ->
                val copy = pack.resolve("lib").resolve(jar.name)
                val digest = MessageDigest.getInstance("SHA-256")
                Files.newInputStream(jar).use { stream -> Files.newOutputStream(copy).use { outputStream ->
                    val buffer = ByteArray(8192)
                    var copied = 0L
                    while (true) {
                        val count = stream.read(buffer); if (count < 0) break
                        copied += count
                        totalCopied += count
                        if (copied > 67_108_864L || totalCopied > 268_435_456L) throw ToolFailure("PACK_LIMIT")
                        digest.update(buffer, 0, count); outputStream.write(buffer, 0, count)
                    }
                } }
                val number = index + 1
                inventory.append("jar.$number.path=lib/${jar.name}\njar.$number.sha256=${digest.digest().joinToString("") { "%02x".format(it) }}\n")
            }
            Files.writeString(pack.resolve("action-pack.properties"), inventory.toString())
            ActionPacks.verifyPack(pack)
            val stagedZip = stage.resolve("pack.zip")
            ZipOutputStream(Files.newOutputStream(stagedZip)).use { archive ->
                Files.walk(pack).use { files ->
                    files.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.sorted().forEach { file ->
                        val entry = ZipEntry("$id/$version/" + pack.relativize(file).joinToString("/"))
                        entry.time = 0L
                        archive.putNextEntry(entry)
                        Files.copy(file, archive)
                        archive.closeEntry()
                    }
                }
            }
            Files.createDirectories(directory.parent)
            Files.move(pack, directory)
            try { Files.move(stagedZip, zip) }
            catch (error: Exception) { deleteOwned(directory); throw error }
            return directory
        } finally { deleteOwned(stage) }
    }
}

internal fun deleteOwned(path: Path) {
    if (!Files.exists(path, NOFOLLOW_LINKS)) return
    safeDirectoryChain(path.toAbsolutePath().normalize().parent)
    fun remove(entry: Path) {
        val attributes = Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (attributes.isDirectory && !attributes.isSymbolicLink && !attributes.isOther) {
            Files.newDirectoryStream(entry).use { children -> children.forEach(::remove) }
        }
        // Links/reparse points themselves may be removed; their targets are never traversed.
        Files.deleteIfExists(entry)
    }
    remove(path)
}

/** Reject existing symlink/reparse ancestors before creating or deleting any owned output. */
internal fun safeDirectoryChain(path: Path) {
    val absolute = path.toAbsolutePath().normalize()
    var current = absolute.root ?: throw ToolFailure("INVALID_PATH")
    for (part in absolute) {
        current = current.resolve(part)
        if (Files.notExists(current, NOFOLLOW_LINKS)) return
        val attributes = Files.readAttributes(current, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attributes.isDirectory || attributes.isSymbolicLink || attributes.isOther) throw ToolFailure("INVALID_PATH")
    }
}

internal fun ordinaryFile(path: Path): Boolean {
    if (Files.notExists(path, NOFOLLOW_LINKS)) return false
    val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    return attributes.isRegularFile && !attributes.isSymbolicLink && !attributes.isOther
}
