import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm") version "1.9.25"
    kotlin("plugin.spring") version "1.9.25"
    id("org.springframework.boot") version "3.5.16"
    id("io.spring.dependency-management") version "1.1.7"
}

// Keep the worker's independently managed runtime graph on the same patched versions.
extra["commons-lang3.version"] = "3.18.0"
extra["jackson-bom.version"] = "2.21.6"
extra["log4j2.version"] = "2.25.5"
extra["netty.version"] = "4.1.137.Final"
extra["rabbit-amqp-client.version"] = "5.34.0"
extra["tomcat.version"] = "10.1.60"

group = "com.easy.bpm.worker"
version = "0.1.6-beta.2"

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-amqp")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.postgresql:postgresql:42.7.13")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("io.micrometer:micrometer-core")
    implementation(project(":extension-sdk"))
    implementation(project(":"))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("io.kotest:kotest-runner-junit5:5.8.1")
    testImplementation("io.kotest:kotest-assertions-core:5.8.1")
    testImplementation("io.mockk:mockk:1.13.8")
    testImplementation("org.testcontainers:postgresql:1.19.7")
    testImplementation("org.testcontainers:junit-jupiter:1.19.7")
    testImplementation("org.testcontainers:rabbitmq:1.19.7")
    testImplementation(project(":extension-example"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain {
        languageVersion.set(org.gradle.jvm.toolchain.JavaLanguageVersion.of(21))
    }
}

tasks.withType<KotlinCompile> {
    kotlinOptions {
        jvmTarget = "21"
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    // Resolve the shared, Modeler-exported BPMN fixture from the repository root.
    systemProperty("easybpm.test.repository-root", rootProject.projectDir.absolutePath)
    // Deliberately non-secret test credentials for environment-reference HTTP coverage.
    environment("TEST_ACTION_TOKEN", "test-action-token")
    environment("TEST_ACTION_BASIC_USERNAME", "action-user")
    environment("TEST_ACTION_BASIC_PASSWORD", "action-password")
}
