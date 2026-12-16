package io.github.wytlight.buildmedic.core

import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/** Gradle daemon logs: ~/.gradle/daemon/<version>/daemon-<pid>.out.log. Each build in them starts with a `Build{id=..., currentDir=...}` line. */
object DaemonLogs {
    private val BUILD = Regex("Build\\{id=[^,]+, currentDir=([^}]+)}")
    private val ERRORS = listOf("java.lang.OutOfMemoryError", // not "OutOfMemoryError": the daemon logs its own -XX:+ExitOnOutOfMemoryError
        "GC overhead limit exceeded", "garbage collector is thrashing",
        "No space left on device", "Not enough memory to run compilation")

    fun all(gradleUserHome: Path = GradleProperties.defaultUserHome()): List<Path> =
        list(gradleUserHome.resolve("daemon")).flatMap(::list)
            .filter { it.fileName.toString().let { n -> n.startsWith("daemon-") && n.endsWith(".out.log") } }

    /**
     * Out-of-memory and disk errors from [projectDir]'s latest build, in a daemon log written in the last [within].
     * Seen for real: the build only said "Could not receive a message from the daemon" or "daemon disappeared", and
     * "OutOfMemoryError: GC overhead limit exceeded" was only in this log.
     */
    fun lastBuildErrors(projectDir: Path, gradleUserHome: Path = GradleProperties.defaultUserHome(),
                        now: Instant = Instant.now(), within: Duration = Duration.ofMinutes(15)): String = runCatching {
        val dir = projectDir.toString()
        all(gradleUserHome).map { it to Files.getLastModifiedTime(it).toInstant() }
            .filter { (_, at) -> at > now - within }.sortedByDescending { it.second }
            .firstNotNullOfOrNull { (log, _) -> lastBuild(log)?.takeIf { it.first == dir }?.second }
            ?.lines()?.filter { line -> ERRORS.any { it in line } }?.map { it.trim().take(300) }?.distinct()?.take(20)
            ?.joinToString("\n")
    }.getOrNull().orEmpty()

    /** The project folder of the log's latest build, and the log from that build on. */
    private fun lastBuild(log: Path): Pair<String, String>? {
        // ponytail: last 8 MB only; a build that wrote more than that before failing starts before it, and then we
        // check the log's first build instead. Real logs reach hundreds of MB.
        val tail = read(log, fromEnd = true)
        BUILD.findAll(tail).lastOrNull()?.let { return it.groupValues[1] to tail.substring(it.range.first) }
        val first = BUILD.find(read(log, fromEnd = false)) ?: return null
        return first.groupValues[1] to tail
    }

    private fun read(file: Path, fromEnd: Boolean, bytes: Long = 8L shl 20): String = RandomAccessFile(file.toFile(), "r").use { f ->
        val start = if (fromEnd) maxOf(0, f.length() - bytes) else 0
        val buf = ByteArray(minOf(bytes, f.length() - start).toInt())
        f.seek(start)
        f.readFully(buf)
        String(buf, Charsets.UTF_8)
    }

    private fun list(dir: Path): List<Path> =
        if (Files.isDirectory(dir)) Files.list(dir).use { it.toList() } else emptyList()
}
