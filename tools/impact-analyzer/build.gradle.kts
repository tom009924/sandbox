import io.gitlab.arturbosch.detekt.extensions.DetektExtension
import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    kotlin("jvm") version "2.4.21"
    id("io.gitlab.arturbosch.detekt") version "1.23.8"
    jacoco
    application
}

kotlin {
    jvmToolchain(21)
}

repositories {
    maven("https://maven-central.storage-download.googleapis.com/maven2")
    mavenCentral()
}

dependencies {
    implementation("org.ow2.asm:asm:9.7.1")

    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    detektPlugins("io.gitlab.arturbosch.detekt:detekt-formatting:1.23.8")
}

extensions.configure<DetektExtension> {
    autoCorrect = findProperty("detektAutoCorrect")?.toString()?.toBooleanStrictOrNull() ?: true
    source.setFrom(files("src/main/kotlin", "src/test/kotlin"))
}

configurations.matching { it.name.startsWith("detekt") }.configureEach {
    resolutionStrategy.eachDependency {
        when {
            requested.group == "org.jetbrains.kotlin" -> useVersion("2.0.21")
            requested.group == "org.jetbrains.kotlinx" && requested.name.startsWith("kotlinx-coroutines") ->
                useVersion("1.10.2")
            requested.group == "org.jetbrains.kotlinx" && requested.name.startsWith("kotlinx-serialization") ->
                useVersion("1.9.0")
            requested.group == "org.slf4j" && requested.name == "slf4j-api" ->
                useVersion("2.0.20")
        }
    }
}

jacoco {
    toolVersion = "0.8.12"
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "128m"
    maxParallelForks = 1
    testLogging {
        events("failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
}

val jacocoExcludes = listOf("com/example/impact/MainKt.class")

val jacocoTestReport = tasks.named<JacocoReport>("jacocoTestReport") {
    dependsOn(tasks.test)
    classDirectories.setFrom(
        files(classDirectories.files.map { fileTree(it) { exclude(jacocoExcludes) } }),
    )
    reports {
        xml.required.set(true)
        html.required.set(true)
        csv.required.set(false)
    }
}

val jacocoTestCoverageVerification = tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
    dependsOn(jacocoTestReport)
    classDirectories.setFrom(
        files(classDirectories.files.map { fileTree(it) { exclude(jacocoExcludes) } }),
    )
    violationRules {
        rule {
            element = "BUNDLE"
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                minimum = "0.90".toBigDecimal()
            }
            limit {
                counter = "BRANCH"
                value = "COVEREDRATIO"
                minimum = "0.80".toBigDecimal()
            }
        }
    }
}

tasks.check {
    dependsOn(jacocoTestReport)
    dependsOn(jacocoTestCoverageVerification)
}

application {
    mainClass.set("com.example.impact.MainKt")
}
