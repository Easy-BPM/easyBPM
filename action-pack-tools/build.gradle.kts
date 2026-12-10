plugins {
    kotlin("jvm") version "1.9.25"
    application
}

group = "com.easy.bpm"
version = "0.1.0-experimental"
repositories { mavenCentral() }
kotlin { jvmToolchain(21) }
application { mainClass.set("com.easy.bpm.actionpacks.ToolKt") }

dependencies {
    implementation(project(":extension-sdk"))
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.12.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.12.2")
}

distributions {
    main {
        contents {
            into("starter-wrapper") {
                from(rootProject.file("gradlew"))
                from(rootProject.file("gradlew.bat"))
                into("gradle/wrapper") { from(rootProject.file("gradle/wrapper")) }
            }
        }
    }
}

tasks.test {
    useJUnitPlatform()
    dependsOn(tasks.installDist)
    systemProperty("action.pack.tools.home", layout.buildDirectory.dir("install/action-pack-tools").get().asFile.absolutePath)
}
