plugins { java }

group = providers.gradleProperty("packId").get()
version = providers.gradleProperty("packVersion").get()
java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }
repositories { mavenCentral() }

val tooling = fileTree(".easybpm/tooling/lib") { include("*.jar") }
dependencies {
    compileOnly(files(".easybpm/sdk/extension-sdk.jar"))
    testImplementation(files(".easybpm/sdk/extension-sdk.jar"))
    testRuntimeOnly(tooling)
    // Add your own implementation dependencies here. SDK and platform libraries stay application-owned.
}

val generated = layout.buildDirectory.dir("generated/action-pack")
val generateActionPackProvider by tasks.registering {
    inputs.file("tooling/provider.java.template")
    inputs.property("packId", project.group.toString())
    inputs.property("packVersion", project.version.toString())
    outputs.dir(generated)
    doLast {
        val id = project.group.toString()
        val release = project.version.toString()
        require(Regex("[a-z][a-z0-9]*(?:[.-][a-z0-9]+)+").matches(id) && id.length <= 128) { "Invalid packId" }
        require(Regex("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)").matches(release) && release.length <= 32) { "Invalid packVersion" }
        val root = generated.get().asFile
        val source = root.resolve("java/com/example/actionpack/GeneratedProvider.java")
        source.parentFile.mkdirs()
        source.writeText(file("tooling/provider.java.template").readText().replace("@@ID@@", id).replace("@@VERSION@@", release))
        val service = root.resolve("resources/META-INF/services/com.easy.bpm.extensions.sdk.ExtensionPackageProvider")
        service.parentFile.mkdirs()
        service.writeText("com.example.actionpack.GeneratedProvider\n")
    }
}
sourceSets.main {
    java.srcDir(generated.map { it.dir("java") })
    resources.srcDir(generated.map { it.dir("resources") })
}
tasks.compileJava { dependsOn(generateActionPackProvider) }
tasks.processResources { dependsOn(generateActionPackProvider) }

val verifyAction by tasks.registering(JavaExec::class) {
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.example.actionpack.ActionSmoke")
}
tasks.test { finalizedBy(verifyAction) }
tasks.check { dependsOn(verifyAction) }

val prepareActionPack by tasks.registering(Sync::class) {
    dependsOn(tasks.jar)
    from(tasks.jar)
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("action-pack-input"))
    duplicatesStrategy = DuplicatesStrategy.FAIL
}
val actionPack by tasks.registering(JavaExec::class) {
    dependsOn(prepareActionPack, verifyAction)
    classpath = tooling
    mainClass.set("com.easy.bpm.actionpacks.ToolKt")
    val output = layout.buildDirectory.dir("action-packs")
    inputs.files(tasks.jar, configurations.runtimeClasspath)
    outputs.dir(output)
    doFirst {
        // Only this project's generated build output is replaced. Installed releases remain immutable.
        delete(output)
        args("pack", layout.buildDirectory.dir("action-pack-input").get().asFile.absolutePath,
            "--id", project.group.toString(), "--version", project.version.toString(), "--output", output.get().asFile.absolutePath)
    }
}
