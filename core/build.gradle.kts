// Plain Kotlin/JVM logic, no IntelliJ dependencies, so a tray app or CLI can reuse it later.
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("org.jetbrains.kotlin.jvm")
}

repositories { mavenCentral() }

kotlin {
    jvmToolchain(21)
    // Android Studio 2026.1 bundles Kotlin 2.3; don't use newer stdlib APIs.
    compilerOptions { apiVersion = KotlinVersion.KOTLIN_2_3 }
}

dependencies {
    compileOnly(kotlin("stdlib"))
    testImplementation(kotlin("test"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform() }
