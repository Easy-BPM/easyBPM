plugins {
    kotlin("jvm") version "1.9.25"
    `java-library`
}

group = "com.easy.bpm"
version = "0.1.0-experimental"
repositories { mavenCentral() }
kotlin { jvmToolchain(21) }
dependencies {
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.12.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.12.2")
}
tasks.test { useJUnitPlatform() }
