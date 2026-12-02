plugins {
    kotlin("jvm") version "1.9.25"
    `java-library`
}

group = "org.example.easybpm"
version = "1.0.0"
repositories { mavenCentral() }
kotlin { jvmToolchain(21) }
dependencies {
    implementation(project(":extension-sdk"))
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.12.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.12.2")
}
tasks.test {
    useJUnitPlatform()
    dependsOn(tasks.jar)
    systemProperty("extension.example.jar", tasks.jar.get().archiveFile.get().asFile.absolutePath)
}
