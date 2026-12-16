package io.github.wytlight.buildmedic.core

import io.github.wytlight.buildmedic.core.Cause.*
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExplainerTest {
    private fun fixture(name: String) = javaClass.getResource("/failures/$name.txt")!!.readText()
    private fun causes(text: String, jvmArgs: List<String> = emptyList()) = Explainer.explain(text, jvmArgs).map { it.cause }

    // Real logs captured on a Mac (see PLAN.md, "Seen for real").

    @Test fun `gradle heap, tiny testbed heap`() =
        assertEquals(listOf(GRADLE_HEAP), causes(fixture("gradle-heap-cli")))

    @Test fun `kotlin daemon out of memory, no fallback`() =
        assertEquals(listOf(KOTLIN_DAEMON_MEMORY), causes(fixture("kotlin-daemon-oom-no-fallback")))

    @Test fun `kotlin daemon fails first, then gradle runs out too`() =
        assertEquals(listOf(KOTLIN_DAEMON_MEMORY, GRADLE_HEAP), causes(fixture("kotlin-daemon-then-gradle-oom")))

    @Test fun `300-module project at the default heap, Gradle stops its thrashing daemon`() {
        assertEquals(listOf(GRADLE_HEAP), causes(fixture("gradle-gc-thrashing-300-modules")))
        // In Studio only the exception reaches us, without the console warning above it.
        assertEquals(listOf(GRADLE_HEAP), causes("Gradle build daemon has been stopped: since the JVM garbage collector is thrashing"))
    }

    @Test fun `lock held by a daemon left over from an out-of-memory sync`() =
        assertEquals(listOf(LOCK), causes(fixture("lock-timeout-journal")))

    @Test fun `daemon killed during a Studio sync`() =
        assertEquals(listOf(DAEMON_DISAPPEARED), causes(fixture("daemon-disappeared-studio-sync")))

    // Message text as Gradle, the JVM and macOS print it; not yet captured from a real build.

    @Test fun metaspace() = assertEquals(listOf(METASPACE), causes("java.lang.OutOfMemoryError: Metaspace"))

    @Test fun `daemon killed`() = assertEquals(listOf(DAEMON_DISAPPEARED),
        causes("Gradle build daemon disappeared unexpectedly (it may have been killed or may have crashed)"))

    @Test fun `kotlin daemon crash`() = assertEquals(listOf(KOTLIN_DAEMON_CRASH),
        causes("e: Could not connect to Kotlin compile daemon"))

    @Test fun `disk full`() = assertEquals(listOf(DISK_FULL),
        causes("java.io.IOException: No space left on device"))

    @Test fun `stale lock, seen on Gradle 9_9_4`() = assertEquals(listOf(LOCK),
        causes("Could not load from local cache: Cannot lock Build cache (/Users/dev/.gradle/caches/build-cache-1) as it has already been locked by this process."))

    @Test fun `timeout waiting for lock`() = assertEquals(listOf(LOCK),
        causes("Timeout waiting to lock journal cache (/Users/dev/.gradle/caches/journal-1). It is currently in use by another Gradle instance."))

    @Test fun `unrelated failure is left to Studio`() =
        assertEquals(emptyList(), causes("e: Unresolved reference 'foo'."))

    @Test fun `heap explanation uses the real limit and suggests at least 2 GB`() {
        val d = Explainer.explain(fixture("gradle-heap-cli"), listOf("-Xmx1g", "-Xmx64m")).single()
        assertTrue("64 MB" in d.explanation, d.explanation)
        assertTrue("2 GB" in d.fix, d.fix)
        assertEquals("org.gradle.jvmargs", d.settingKey)
    }

    @Test fun `pop-up names the same limits as the Memory settings tab`() {
        val limits = ConfigAdvisor.suggest(32768, 2048, 0)
        val gradle = Explainer.explain("java.lang.OutOfMemoryError: Java heap space", listOf("-Xmx1g"), limits).single()
        assertTrue("to 13 GB" in gradle.fix, gradle.fix)
        val kotlin = Explainer.explain(fixture("kotlin-daemon-oom-no-fallback"), limits = limits).single()
        assertTrue("-Xmx6g" in kotlin.fix, kotlin.fix)
        // Never "raise" to a lower number.
        val high = Explainer.explain("java.lang.OutOfMemoryError: Java heap space", listOf("-Xmx16g"), limits).single()
        assertTrue("already as high" in high.fix && "to 13 GB" !in high.fix, high.fix)
    }

    @Test fun `vanished daemon that left a memory dump ran out of its own memory`() {
        val text = fixture("daemon-disappeared-studio-sync")
        val d = Explainer.explain(text, listOf("-Xmx512m"), heapDump = "java_pid123.hprof").single()
        assertEquals(GRADLE_HEAP, d.cause)
        assertTrue("java_pid123.hprof" in d.explanation, d.explanation)
        assertEquals(emptyList(), Explainer.explain("e: Unresolved reference 'foo'.", heapDump = "java_pid123.hprof"))
    }

    @Test fun `only a fresh dump from a Gradle daemon counts`() {
        val project = Files.createTempDirectory("project")
        val home = Files.createTempDirectory("gradle-home")
        val logs = Files.createDirectories(home.resolve("daemon/8.13"))
        Files.createFile(project.resolve("java_pid7.hprof")) // no Gradle log with this id: some other Java process
        assertEquals(null, HeapDumps.recentGradleDump(project, home))
        Files.createFile(logs.resolve("daemon-123.out.log"))
        Files.createFile(project.resolve("java_pid123.hprof"))
        assertEquals("java_pid123.hprof", HeapDumps.recentGradleDump(project, home))
        assertEquals(null, HeapDumps.recentGradleDump(project, home, Instant.now().plusSeconds(3600)))
    }

    @Test fun `xmx parsing`() {
        assertEquals(16384, Explainer.xmx(listOf("-Xmx16g")))
        assertEquals(512, Explainer.xmx(listOf("-Xmx512M")))
        assertEquals(null, Explainer.xmx(listOf("-Xms1g")))
    }

    // Seen for real on a 940-module app, 48 GB Mac, builds run from the Terminal.

    @Test fun `a vanished daemon with ExitOnOutOfMemoryError ran out of memory`() {
        val d = Explainer.explain("Gradle build daemon disappeared unexpectedly (it may have been killed or may have crashed)",
            listOf("-Xmx16g", "-XX:+ExitOnOutOfMemoryError")).single()
        assertEquals(GRADLE_HEAP, d.cause)
        assertTrue("ExitOnOutOfMemoryError" in d.explanation && "16 GB" in d.explanation, d.explanation)
    }

    @Test fun `a daemon that stops answering, with and without its log`() {
        val client = "org.gradle.launcher.daemon.client.DaemonConnectionException: Could not receive a message from the daemon."
        assertEquals(listOf(DAEMON_DISAPPEARED), causes(client))
        // The daemon log had the real error; the pop-up says out of memory, not "stopped mid-build" as well.
        assertEquals(listOf(GRADLE_HEAP), causes("$client\njava.lang.OutOfMemoryError: GC overhead limit exceeded"))
    }

    @Test fun `install with no device`() = assertEquals(listOf(NO_DEVICE),
        causes("Execution failed for task ':app:installDebug'.\n> com.android.builder.testing.api.DeviceException: No connected devices!"))

    @Test fun `no room left for the Kotlin compiler says so instead of naming the same limit`() {
        val same = Suggestion(20480, 4096, 2048)
        val d = Explainer.explain(fixture("kotlin-daemon-oom-no-fallback"), limits = same, current = same).single()
        assertTrue("already as high as fits" in d.fix && "-Xmx4g" !in d.fix, d.fix)
        val more = Explainer.explain(fixture("kotlin-daemon-oom-no-fallback"), limits = same.copy(kotlinXmxMb = 6144), current = same).single()
        assertTrue("kotlin.daemon.jvmargs=-Xmx6g" in more.fix, more.fix)
    }

    @Test fun `the latest build's errors are read from the daemon log`() {
        val home = Files.createTempDirectory("gradle-home")
        val dir = Files.createDirectories(home.resolve("daemon/9.9.4"))
        val app = "/Users/dev/big-app"
        fun build(project: String) = "2026-12-16T20:46:00.000+0530 [DEBUG] [org.gradle.launcher.daemon.server.DefaultIncomingConnectionHandler] " +
            "Received command: Build{id=82bd080d-cc23-4876-a7eb-dfae08c2d321, currentDir=$project}.\n" +
            // Seen for real: the daemon logs its own options, and this one has "OutOfMemoryError" in its name.
            "Executing build with daemon context: DefaultDaemonContext[daemonOpts=-Xmx1g,-XX:+ExitOnOutOfMemoryError]\n"
        val oom = "Caused by: java.lang.OutOfMemoryError: GC overhead limit exceeded\n\tat com.android.tools.r8.dex.DexMerger.merge\n"
        // This app's latest build ran out; an earlier build of another project did too, and is ignored.
        Files.writeString(dir.resolve("daemon-72748.out.log"), build("/Users/dev/other") + "OutOfMemoryError: Java heap space\n" + build(app) + oom)
        // A newer daemon busy with another project is skipped; so is an hour-old log.
        Files.writeString(dir.resolve("daemon-99175.out.log"), build("/Users/dev/other") + oom)
        Files.writeString(dir.resolve("daemon-1.out.log"), build(app) + "java.io.IOException: No space left on device\n")
        val now = Instant.now()
        Files.setLastModifiedTime(dir.resolve("daemon-72748.out.log"), java.nio.file.attribute.FileTime.from(now.minusSeconds(120)))
        Files.setLastModifiedTime(dir.resolve("daemon-1.out.log"), java.nio.file.attribute.FileTime.from(now.minusSeconds(3600)))
        assertEquals("Caused by: java.lang.OutOfMemoryError: GC overhead limit exceeded",
            DaemonLogs.lastBuildErrors(java.nio.file.Path.of(app), home, now))
    }

    // Real daemon log of a Terminal build that ran out of memory (testbed, 1 GB), paths made generic.
    private val terminalOom = javaClass.getResource("/daemon-logs/terminal-oom.log")!!.readText()

    private fun follow(log: java.nio.file.Path, alive: Boolean = true) = DaemonLogFollower(log, startAtEnd = false).poll(alive)

    @Test fun `a failed Terminal build is reported once, with its settings, and explained`() {
        val log = Files.createTempFile("daemon-22764", ".out.log")
        val follower = DaemonLogFollower(log, startAtEnd = false)
        Files.writeString(log, terminalOom.substringBefore("BUILD FAILED")) // mid-report: nothing yet
        assertEquals(emptyList(), follower.poll(true))
        Files.writeString(log, terminalOom)
        val f = follower.poll(true).single()
        assertEquals("/Users/dev/Projects/android-tool/testbed", f.projectDir)
        assertEquals("-Xmx1g", f.jvmOpts.first())
        assertEquals(listOf(GRADLE_HEAP), causes(f.text, f.jvmOpts))
        assertEquals(emptyList(), follower.poll(true)) // once
        // A log that was already there when Studio opened is only followed from its end.
        assertEquals(emptyList(), DaemonLogFollower(log, startAtEnd = true).poll(true))
    }

    @Test fun `a daemon that vanishes mid-build, or gets stuck after running out, is reported`() {
        val start = terminalOom.substringBefore("\nFAILURE")
        val vanished = Files.createTempFile("daemon-1", ".out.log")
        Files.writeString(vanished, start.replace("-Xmx1g", "-Xmx1g, -XX:+ExitOnOutOfMemoryError") + "\n")
        assertEquals(emptyList(), follow(vanished, alive = true))
        val gone = follow(vanished, alive = false).single()
        assertEquals(listOf(GRADLE_HEAP), causes(gone.text, gone.jvmOpts)) // the flag hid it
        // Seen for real: still running, collecting garbage, the build never finishes.
        val stuck = Files.createTempFile("daemon-2", ".out.log")
        Files.writeString(stuck, start + "\njava.lang.OutOfMemoryError: GC overhead limit exceeded\n")
        assertEquals(listOf(GRADLE_HEAP), causes(follow(stuck).single().text))
    }

    @Test fun `a successful build is not reported`() {
        val log = Files.createTempFile("daemon-3", ".out.log")
        Files.writeString(log, terminalOom.substringBefore("\nFAILURE") + "\nBUILD SUCCESSFUL in 2s\n" +
            "2026-12-16T22:54:42.728+0530 [DEBUG] [org.gradle.launcher.daemon.server.exec.ExecuteBuild] The daemon has finished executing the build.\n")
        assertEquals(emptyList(), follow(log, alive = false))
    }

    @Test fun `settings history keeps changes only, and never other keys`() {
        val t = Instant.parse("2026-12-16T09:00:00Z")
        val a = SettingsSnapshot(t, mapOf("org.gradle.jvmargs" to "-Xmx20g -XX:MaxMetaspaceSize=2g"))
        val b = SettingsSnapshot(t.plusSeconds(60), mapOf("org.gradle.jvmargs" to "-Xmx16g"))
        var h = SettingsHistory.add(emptyList(), a)
        h = SettingsHistory.add(h, a.copy(at = t.plusSeconds(30))) // unchanged: not kept
        h = SettingsHistory.add(h, b)
        assertEquals(listOf(a, b), h)
        assertEquals(h, SettingsHistory.decode(SettingsHistory.encode(h)))
        val leaked = SettingsSnapshot(t, mapOf("org.gradle.jvmargs" to "-Xmx4g", "mavenCentralPassword" to "hunter2"))
        assertTrue("hunter2" !in SettingsHistory.encode(listOf(leaked)))
    }

    @Test fun `a daemon log tells what it ran with and how it went`() {
        val log = Files.createTempDirectory("daemon").resolve("daemon-22764.out.log") // named after the daemon's process id
        Files.writeString(log, terminalOom)
        val run = GradleRuns.read(log) { true }!!
        assertEquals(Instant.parse("2026-12-16T17:24:41.232Z"), run.started)
        assertEquals(listOf("-Xmx1g", "-Duser.language=en", "-Duser.variant").filterNot { it.startsWith("-Duser") }, run.jvmOpts)
        assertEquals(listOf("/Users/dev/Projects/android-tool/testbed"), run.projects)
        assertEquals(0 to 1, run.succeeded to run.failed)
        assertEquals(false, run.vanished)
        // Gone mid-build, with nothing after the build started.
        Files.writeString(log, terminalOom.substringBefore("\nFAILURE") + "\n")
        assertEquals(true, GradleRuns.read(log) { false }!!.vanished)
    }
}
