package com.easy.bpm.actionpacks

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.name

object StarterProject {
    private val templates = listOf("build.gradle.kts", "settings.gradle.kts", "README.md", "tooling/provider.java.template",
        "src/main/java/com/example/actionpack/Action.java", "src/test/java/com/example/actionpack/ActionSmoke.java")

    fun create(destination: Path, id: String, version: String, distribution: Path) {
        identity(id, version)
        val target = destination.toAbsolutePath().normalize()
        if (Files.exists(target, NOFOLLOW_LINKS)) throw ToolFailure("TARGET_EXISTS")
        safeDirectoryChain(target.parent)
        safeDirectoryChain(distribution)
        val libraries = distribution.resolve("lib")
        safeDirectoryChain(libraries)
        val sdk = Files.list(libraries).use { it.filter { path -> path.name.startsWith("extension-sdk-") && path.name.endsWith(".jar") }.toList().singleOrNull() }
            ?: throw ToolFailure("MATCHING_SDK_MISSING")
        val wrapper = distribution.resolve("starter-wrapper")
        if (!ordinaryFile(wrapper.resolve("gradlew")) || !ordinaryFile(wrapper.resolve("gradlew.bat")) ||
            !ordinaryFile(wrapper.resolve("gradle/wrapper/gradle-wrapper.jar"))) throw ToolFailure("WRAPPER_MISSING")
        Files.createDirectories(target.parent)
        val stage = Files.createTempDirectory(target.parent, ".easybpm-starter-")
        try {
            for (relative in templates) {
                val content = StarterProject::class.java.getResourceAsStream("/starter/$relative")?.use { it.readBytes() }
                    ?: throw ToolFailure("TEMPLATE_MISSING")
                val file = stage.resolve(relative)
                Files.createDirectories(file.parent)
                Files.write(file, content)
            }
            Files.writeString(stage.resolve("gradle.properties"), "packId=$id\npackVersion=$version\n")
            Files.writeString(stage.resolve(".gitignore"), ".gradle/\nbuild/\n")
            fun copyTree(source: Path, into: Path) {
                safeDirectoryChain(source)
                fun copy(path: Path, output: Path) {
                    val attributes = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    if (attributes.isOther || attributes.isSymbolicLink) throw ToolFailure("INVALID_DISTRIBUTION")
                    if (attributes.isDirectory) {
                        Files.createDirectories(output)
                        Files.newDirectoryStream(path).use { children -> children.forEach { copy(it, output.resolve(it.fileName)) } }
                    } else if (attributes.isRegularFile) { Files.createDirectories(output.parent); Files.copy(path, output) }
                    else throw ToolFailure("INVALID_DISTRIBUTION")
                }
                copy(source, into)
            }
            copyTree(wrapper, stage)
            Files.createDirectories(stage.resolve(".easybpm/sdk"))
            if (!ordinaryFile(sdk)) throw ToolFailure("MATCHING_SDK_MISSING")
            Files.copy(sdk, stage.resolve(".easybpm/sdk/extension-sdk.jar"))
            copyTree(libraries, stage.resolve(".easybpm/tooling/lib"))
            stage.resolve("gradlew").toFile().setExecutable(true, false)
            Files.move(stage, target)
        } finally { deleteOwned(stage) }
    }
}
