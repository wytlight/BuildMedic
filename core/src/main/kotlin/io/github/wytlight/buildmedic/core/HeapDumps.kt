package io.github.wytlight.buildmedic.core

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/** Memory dumps (java_pid123.hprof) that Java writes when a process hits its own memory limit. */
object HeapDumps {
    private val NAME = Regex("java_pid(\\d+)\\.hprof")

    /**
     * File name of a fresh dump in [projectDir] written by a Gradle daemon (Gradle keeps a log named after each daemon's
     * process id), or null. Gradle asks for dumps by default, but not once org.gradle.jvmargs is set without that flag.
     * ponytail: "fresh" is the last 30 minutes, so an earlier failure's dump can match; compare with the build's start if that bites.
     */
    fun recentGradleDump(projectDir: Path, gradleUserHome: Path = GradleProperties.defaultUserHome(), now: Instant = Instant.now()): String? =
        runCatching {
            val logs = list(gradleUserHome.resolve("daemon")).flatMap(::list).map { it.fileName.toString() }.toSet()
            list(projectDir).filter { f ->
                val pid = NAME.matchEntire(f.fileName.toString())?.groupValues?.get(1)
                pid != null && "daemon-$pid.out.log" in logs &&
                    Files.getLastModifiedTime(f).toInstant() > now - Duration.ofMinutes(30)
            }.maxByOrNull { Files.getLastModifiedTime(it) }?.fileName?.toString()
        }.getOrNull()

    private fun list(dir: Path): List<Path> =
        if (Files.isDirectory(dir)) Files.list(dir).use { it.toList() } else emptyList()
}
