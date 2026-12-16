package io.github.wytlight.buildmedic.core

import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/** Gradle daemon logs: ~/.gradle/daemon/<version>/daemon-<pid>.out.log. Each build in them starts with a `Build{id=..., currentDir=...}` line. */
object DaemonLogs {
    private val BUILD = Regex("Build\\{id=[^,]+, currentDir=([^}]+)}")
    // Not "OutOfMemoryError" alone: the daemon logs its own options, and -XX:+ExitOnOutOfMemoryError would match.
    internal val ERRORS = listOf("java.lang.OutOfMemoryError", "GC overhead limit exceeded", "garbage collector is thrashing",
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

    /**
     * Folders that Gradle built in the last [within], from daemon logs: projects built only from the Terminal too.
     * Reads whole logs, a line at a time (they reach hundreds of MB), so call it off the UI thread.
     */
    fun builtProjects(gradleUserHome: Path = GradleProperties.defaultUserHome(), now: Instant = Instant.now(),
                      within: Duration = Duration.ofDays(30)): Set<Path> =
        all(gradleUserHome).filter { runCatching { Files.getLastModifiedTime(it).toInstant() > now - within }.getOrDefault(false) }
            .flatMap { log ->
                runCatching {
                    java.io.BufferedReader(java.io.InputStreamReader(Files.newInputStream(log), Charsets.UTF_8)).useLines { lines ->
                        lines.filter { "Received command: Build{" in it }.mapNotNull { BUILD.find(it)?.groupValues?.get(1) }.toSet()
                    }
                }.getOrDefault(emptySet())
            }.map { Path.of(it) }.toSet()

    /**
     * What the daemon with [log] is doing, from the log's last 8 MB: the projects it built there, and whether it's in
     * the middle of a build (of the last of them) or idle, since when.
     * ponytail: projects built only before the last 8 MB aren't listed; a long-lived daemon's first builds drop off.
     */
    fun activity(log: Path): DaemonActivity? = runCatching {
        val projects = linkedSetOf<Path>()
        var building = false; var since: Instant? = null
        read(log, fromEnd = true).lineSequence().forEach { line ->
            when {
                "Received command: Build{" in line -> BUILD.find(line)?.let {
                    Path.of(it.groupValues[1]).let { p -> projects.remove(p); projects.add(p) } // the latest goes last
                    building = true; since = GradleRuns.stamp(line) ?: since
                }
                "The daemon has finished executing the build." in line -> { building = false; since = GradleRuns.stamp(line) ?: since }
            }
        }
        DaemonActivity(projects.toList(), building, since)
    }.getOrNull()

    /** The log of the Gradle daemon with process id [pid], if Gradle wrote one. */
    fun of(pid: Long, gradleUserHome: Path = GradleProperties.defaultUserHome()): Path? =
        all(gradleUserHome).firstOrNull { it.fileName.toString() == "daemon-$pid.out.log" }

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

/** See [DaemonLogs.activity]. [projects] ends with the latest; [building] means that one is being built now. */
data class DaemonActivity(val projects: List<Path>, val building: Boolean, val since: Instant?)

/** A failed build seen in a daemon log. [text] is Gradle's failure report and error lines, for [Explainer]. */
data class LoggedFailure(val buildId: String, val projectDir: String, val text: String, val jvmOpts: List<String>)

/**
 * Follows one daemon log as it grows and reports each failed build once: when Gradle prints its failure report, as
 * soon as an out-of-memory error shows up (a daemon stuck collecting garbage may never finish), or when the daemon
 * is gone mid-build. Sees every build, from the Terminal, an agent or Android Studio alike.
 */
class DaemonLogFollower(private val log: Path, startAtEnd: Boolean) {
    private var offset = if (startAtEnd) Files.size(log) else 0L
    private var partial = ""
    private var id: String? = null
    private var project = ""
    private var failed = false
    private var finished = false
    private var reported = false
    private val text = StringBuilder()

    /**
     * What the daemon was started with: the log's first line, "...started with following jvm opts: [-Xmx1g, ...]".
     * Read on first use: a brand-new log can still be empty.
     */
    val jvmOpts: List<String> by lazy { runCatching {
        Files.newBufferedReader(log).use { it.readLine() }?.let { JVM_OPTS.find(it) }?.groupValues?.get(1)?.split(", ")
    }.getOrNull().orEmpty() }

    /** New failures since the last call. [daemonAlive]: whether the daemon process still runs. */
    fun poll(daemonAlive: Boolean): List<LoggedFailure> {
        val out = mutableListOf<LoggedFailure>()
        val size = runCatching { Files.size(log) }.getOrDefault(offset)
        if (size < offset) offset = 0 // replaced
        if (size > offset) {
            // ponytail: a burst of more than 8 MB between polls is skipped to its end; only error lines matter there.
            if (size - offset > MAX_READ) { offset = size - MAX_READ; partial = "" }
            val bytes = RandomAccessFile(log.toFile(), "r").use { f ->
                f.seek(offset); ByteArray((size - offset).toInt()).also(f::readFully)
            }
            offset = size
            val lines = (partial + String(bytes, Charsets.UTF_8)).split('\n')
            partial = lines.last()
            lines.dropLast(1).forEach { feed(it, out) }
        }
        if (id != null && !finished && !reported && !daemonAlive) report(out, "Gradle build daemon disappeared unexpectedly")
        return out
    }

    private fun feed(line: String, out: MutableList<LoggedFailure>) {
        if ("Received command: Build{" in line) BUILD.find(line)?.let { m ->
            id = m.groupValues[1]; project = m.groupValues[2]
            failed = false; finished = false; reported = false; text.clear()
            return
        }
        if (id == null) return
        when {
            line.startsWith("FAILURE: ") || line.startsWith("BUILD FAILED") || line.startsWith("CONFIGURE FAILED") -> failed = true
            "The daemon has finished executing the build." in line -> {
                finished = true
                if (failed && !reported) report(out)
                return
            }
        }
        if ((failed || ERRORS.any { it in line }) && text.length < MAX_TEXT) text.append(line.take(500)).append('\n')
        if (!reported && OOM.any { it in line }) report(out)
    }

    private fun report(out: MutableList<LoggedFailure>, prefix: String? = null) {
        reported = true
        out += LoggedFailure(id!!, project, listOfNotNull(prefix, text.toString().trim()).joinToString("\n"), jvmOpts)
    }

    private companion object {
        val BUILD = Regex("Build\\{id=([^,]+), currentDir=([^}]+)}")
        val JVM_OPTS = Regex("jvm opts: \\[(.*)]")
        val ERRORS = DaemonLogs.ERRORS
        // Not "Not enough memory to run compilation": the Kotlin daemon can fall back to compiling inside Gradle and succeed.
        val OOM = listOf("java.lang.OutOfMemoryError", "GC overhead limit exceeded", "garbage collector is thrashing")
        const val MAX_READ = 8L shl 20
        const val MAX_TEXT = 20_000
    }
}
