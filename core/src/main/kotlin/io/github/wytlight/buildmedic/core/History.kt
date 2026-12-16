package io.github.wytlight.buildmedic.core

import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/** Your gradle.properties' [ConfigAdvisor.KEYS] at [at]. Never any other key: that file often holds passwords. */
data class SettingsSnapshot(val at: Instant, val values: Map<String, String>)

/**
 * Earlier versions of your own gradle.properties. It isn't in Git, so without this an overwritten line is gone
 * (seen for real: a working memory line was lost while trying suggestions).
 */
object SettingsHistory {
    /** [history] plus [now] if it differs from the newest entry, keeping the last [keep]. */
    fun add(history: List<SettingsSnapshot>, now: SettingsSnapshot, keep: Int = 30): List<SettingsSnapshot> =
        if (history.lastOrNull()?.values == now.values) history else (history + now).takeLast(keep)

    /** One snapshot per line: epoch millis, then key=value pairs, tab-separated. */
    fun encode(history: List<SettingsSnapshot>) = history.joinToString("\n") { s ->
        (listOf(s.at.toEpochMilli().toString()) + s.values.filterKeys { it in ConfigAdvisor.KEYS }.map { (k, v) -> "$k=$v" }).joinToString("\t")
    }

    fun decode(text: String?): List<SettingsSnapshot> = text.orEmpty().lines().mapNotNull { line ->
        val parts = line.split('\t')
        val at = parts.first().toLongOrNull()?.let(Instant::ofEpochMilli) ?: return@mapNotNull null
        SettingsSnapshot(at, parts.drop(1).associate { it.substringBefore('=') to it.substringAfter('=') }.filterKeys { it in ConfigAdvisor.KEYS })
    }
}

/**
 * One Gradle daemon's life, from its log: the settings it started with, the projects it built and how they went.
 * A settings change starts a new daemon, so a list of these is a record of what was tried.
 */
data class GradleRun(
    val log: Path,
    val started: Instant?,
    /** As Java got them, minus the locale and encoding flags Gradle adds itself. */
    val jvmOpts: List<String>,
    val projects: List<String>,
    val succeeded: Int,
    val failed: Int,
    val outOfMemory: Boolean,
    /** Its last build never finished and the daemon is gone: killed, crashed or quit on running out of memory. */
    val vanished: Boolean,
)

object GradleRuns {
    private val STAMP = Regex("^(\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}[+-]\\d{4})")
    private val STAMP_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ")

    /** The time a daemon log line starts with. */
    internal fun stamp(line: String): Instant? =
        STAMP.find(line)?.let { runCatching { OffsetDateTime.parse(it.groupValues[1], STAMP_FORMAT).toInstant() }.getOrNull() }
    private val JVM_OPTS = Regex("jvm opts: \\[(.*)]")
    private val BUILD = Regex("Received command: Build\\{id=[^,]+, currentDir=([^}]+)}")
    private val ADDED_BY_GRADLE = listOf("-Duser.country=", "-Duser.language=", "-Duser.variant", "-Dfile.encoding=")
    private val OOM = listOf("java.lang.OutOfMemoryError", "GC overhead limit exceeded", "garbage collector is thrashing")

    /**
     * Reads a whole log, line by line: real ones reach hundreds of MB, so call it off the UI thread and keep the result.
     * [alive] says whether the daemon with that process id still runs.
     */
    fun read(log: Path, alive: (Long) -> Boolean): GradleRun? = runCatching {
        var started: Instant? = null
        var opts = emptyList<String>()
        val projects = linkedSetOf<String>()
        var ok = 0; var bad = 0; var oom = false; var open = false
        // Not Files.newBufferedReader: it throws on bytes that aren't UTF-8, and logs can hold any.
        BufferedReader(InputStreamReader(Files.newInputStream(log), Charsets.UTF_8)).useLines { lines ->
            lines.forEachIndexed { i, line ->
                if (i == 0) {
                    started = stamp(line)
                    opts = JVM_OPTS.find(line)?.groupValues?.get(1)?.split(", ").orEmpty()
                        .filterNot { o -> ADDED_BY_GRADLE.any { o.startsWith(it) } }
                }
                when {
                    "Received command: Build{" in line -> BUILD.find(line)?.let { projects += it.groupValues[1]; open = true }
                    line.startsWith("BUILD SUCCESSFUL") || line.startsWith("CONFIGURE SUCCESSFUL") -> ok++
                    line.startsWith("BUILD FAILED") || line.startsWith("CONFIGURE FAILED") -> bad++
                    "The daemon has finished executing the build." in line -> open = false
                    !oom && OOM.any { it in line } -> oom = true
                }
            }
        }
        val pid = log.fileName.toString().removePrefix("daemon-").removeSuffix(".out.log").toLongOrNull()
        GradleRun(log, started, opts, projects.toList(), ok, bad, oom, open && pid != null && !alive(pid))
    }.getOrNull()
}
