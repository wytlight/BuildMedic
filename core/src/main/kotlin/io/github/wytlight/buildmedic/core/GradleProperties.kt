package io.github.wytlight.buildmedic.core

import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/**
 * Where Gradle settings come from. The user-level file (~/.gradle/gradle.properties) beats the project's.
 * That file often holds passwords and signing keys: only ever ask for the keys you need, never show the rest.
 */
object GradleProperties {

    /** The gradle.properties whose value of [key] wins, or the project's file (where a new value belongs) if none sets it. */
    fun fileFor(key: String, projectDir: Path, gradleUserHome: Path = defaultUserHome()): Path {
        val project = projectDir.resolve("gradle.properties")
        return listOf(gradleUserHome.resolve("gradle.properties"), project).firstOrNull { defines(it, key) } ?: project
    }

    /** ~/.gradle/gradle.properties: applies to every project on this Mac and beats each project's own file. */
    fun userFile(gradleUserHome: Path = defaultUserHome()): Path = gradleUserHome.resolve("gradle.properties")

    fun defaultUserHome(): Path =
        System.getenv("GRADLE_USER_HOME")?.let(Path::of) ?: Path.of(System.getProperty("user.home"), ".gradle")

    private fun defines(file: Path, key: String) =
        Files.isRegularFile(file) && Properties().apply { Files.newBufferedReader(file).use(::load) }.containsKey(key)
}
