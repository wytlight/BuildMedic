package io.github.wytlight.buildmedic.core

import java.time.Duration
import java.util.concurrent.TimeUnit

enum class DaemonKind { GRADLE, KOTLIN }

/**
 * A Gradle or Kotlin daemon process. [memoryMb] is what it uses right now (resident memory), not its limit.
 * [java] is the Java program it runs on, which hints at what started it.
 */
data class Daemon(val pid: Long, val kind: DaemonKind, val version: String?, val memoryMb: Long, val xmxMb: Long?, val java: String = "") {
    /**
     * "VS Code" or "Android Studio" when the daemon runs on that app's own Java, otherwise null: Gradle's log doesn't
     * say who asked for a build, and the Terminal or Studio with another JDK look alike.
     */
    val startedBy: String? get() = when {
        "/.vscode/" in java || "redhat.java" in java -> "VS Code"
        Regex("/Android Studio[^/]*\\.app/").containsMatchIn(java) -> "Android Studio"
        else -> null
    }
}

data class StopResult(val stopped: Int, val forced: Int, val stillRunning: Int, val freedMb: Long)

/**
 * Finds and stops the current user's Gradle and Kotlin daemons. Stopping loses their warm-up (the next build
 * is slower), and a running daemon's memory limit can't be changed, only stopped.
 */
object Daemons {

    fun list(): List<Daemon> {
        // -x: this user's processes, with or without a terminal. -ww: don't cut long command lines.
        val out = run("ps", "-x", "-ww", "-o", "pid=,rss=,command=")
        // Never the process we run inside: e.g. Android Studio started by Gradle's runIde while developing BuildMedic.
        val ancestors = generateSequence(ProcessHandle.current()) { it.parent().orElse(null) }.map { it.pid() }.toSet()
        return parse(out).filter { it.pid !in ancestors }
    }

    /** Memory the running Android emulators use right now, in MB. */
    /** Names of running emulators, from `qemu-system-* ... -avd <name>`. */
    fun runningAvds(): Set<String> = runningAvds(run("ps", "-x", "-ww", "-o", "command="))

    fun runningAvds(psOutput: String): Set<String> = psOutput.lines().filter { "qemu-system" in it }
        .mapNotNull { Regex("-avd (\\S+)").find(it)?.groupValues?.get(1) }.toSet()

    fun emulatorsMb(): Long = emulatorsMb(run("ps", "-x", "-o", "rss=,command="))

    fun emulatorsMb(psOutput: String): Long = psOutput.lines()
        .filter { "qemu-system-" in it }
        .sumOf { it.trim().substringBefore(' ').toLongOrNull() ?: 0 } / 1024

    private fun run(vararg command: String): String {
        val p = ProcessBuilder(*command).start()
        return p.inputStream.bufferedReader().readText().also { p.waitFor(10, TimeUnit.SECONDS) }
    }

    /** ps CPU time ("[[dd-]hh:]mm:ss.hh", e.g. "0:01.88") in milliseconds. */
    fun cpuMillis(time: String): Long {
        val days = time.substringBefore('-', "0").toLong()
        val parts = time.substringAfter('-').split(':').map { it.toDouble() }.reversed() // seconds, minutes, hours
        val seconds = parts.withIndex().sumOf { (i, v) -> v * listOf(1, 60, 3600)[i] } + days * 86_400
        return (seconds * 1000).toLong()
    }

    fun parse(psOutput: String): List<Daemon> = psOutput.lines().mapNotNull { line ->
        val (pid, rssKb, command) = line.trim().split(Regex("\\s+"), limit = 3).takeIf { it.size == 3 } ?: return@mapNotNull null
        val kind = when {
            "org.gradle.launcher.daemon.bootstrap.GradleDaemon" in command -> DaemonKind.GRADLE
            "org.jetbrains.kotlin.daemon.KotlinCompileDaemon" in command -> DaemonKind.KOTLIN
            else -> return@mapNotNull null
        }
        val version = when (kind) {
            DaemonKind.GRADLE -> Regex("GradleDaemon (\\S+)").find(command)?.groupValues?.get(1)
            DaemonKind.KOTLIN -> Regex("kotlin-compiler-embeddable/([^/]+)/").find(command)?.groupValues?.get(1)
        }
        // The Java path can hold spaces ("Android Studio.app"), so it ends at the first option, not the first space.
        Daemon(pid.toLong(), kind, version, rssKb.toLong() / 1024, Explainer.xmx(command.split(' ')), command.substringBefore(" -"))
    }

    /**
     * Daemons using the processor right now: running a build elsewhere, or stuck (an out-of-memory daemon can spin).
     * ponytail: one-second CPU sample, can't tell those two apart; good enough to decide whether to ask first.
     */
    fun busy(daemons: List<Daemon>, window: Duration = Duration.ofSeconds(1)): Set<Long> {
        if (daemons.isEmpty()) return emptySet()
        // Java's ProcessHandle can't see other processes' CPU time on macOS, so ask ps (cumulative "time" column).
        fun cpu(): Map<Long, Long> = run("ps", "-o", "pid=,time=", "-p", daemons.joinToString(",") { it.pid.toString() })
            .lines().mapNotNull { line ->
                val (pid, time) = line.trim().split(Regex("\\s+")).takeIf { it.size == 2 } ?: return@mapNotNull null
                pid.toLong() to cpuMillis(time)
            }.toMap()
        val before = cpu()
        Thread.sleep(window.toMillis())
        val after = cpu()
        // More than a fifth of one core: an idle daemon uses next to nothing.
        return after.filter { (pid, ms) -> ms - (before[pid] ?: ms) > window.toMillis() / 5 }.keys
    }

    /**
     * Asks each daemon to stop, waits up to [grace], then force-stops any that are still running. A daemon that ran
     * out of memory can be too broken to stop politely (seen for real: it ignored the request and kept a cache lock).
     */
    fun stop(daemons: List<Daemon>, grace: Duration = Duration.ofSeconds(5)): StopResult {
        val handles = daemons.mapNotNull { d -> ProcessHandle.of(d.pid).orElse(null)?.let { d to it } }
        handles.forEach { (_, h) -> h.destroy() }
        val deadline = System.nanoTime() + grace.toNanos()
        val forced = handles.filter { (_, h) ->
            val left = deadline - System.nanoTime()
            val exited = runCatching { h.onExit().get(left.coerceAtLeast(0), TimeUnit.NANOSECONDS) }.isSuccess
            !exited && h.destroyForcibly()
        }
        forced.forEach { (_, h) -> try { h.onExit().get(2, TimeUnit.SECONDS) } catch (_: Exception) {} }
        val gone = handles.filter { (_, h) -> !h.isAlive }
        return StopResult(
            stopped = gone.size,
            forced = forced.count { (_, h) -> !h.isAlive },
            stillRunning = handles.size - gone.size,
            freedMb = gone.sumOf { (d, _) -> d.memoryMb },
        )
    }
}
