package io.github.wytlight.buildmedic.core

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DaemonsTest {

    @Test fun `parse finds gradle and kotlin daemons and skips everything else`() {
        // Shapes taken from `ps -x -ww -o pid=,rss=,command=` on a Mac (command lines shortened).
        val ps = """
            29355 110144 /jdk/bin/java --add-opens=java.base/java.lang=ALL-UNNAMED -Xmx1g -Dfile.encoding=UTF-8 -cp /gradle-daemon-main-8.13.jar org.gradle.launcher.daemon.bootstrap.GradleDaemon 8.13
            29374  39360 /jdk/bin/java -cp /caches/org.jetbrains.kotlin/kotlin-compiler-embeddable/2.2.0/abc/kotlin-compiler-embeddable-2.2.0.jar -Xmx24m org.jetbrains.kotlin.daemon.KotlinCompileDaemon --daemon-runFilesPath /tmp
              812   9000 /Applications/Safari.app/Contents/MacOS/Safari
        """.trimIndent()
        assertEquals(
            listOf(
                Daemon(29355, DaemonKind.GRADLE, "8.13", 107, 1024, "/jdk/bin/java"),
                Daemon(29374, DaemonKind.KOTLIN, "2.2.0", 38, 24, "/jdk/bin/java"),
            ),
            Daemons.parse(ps),
        )
    }

    @Test fun `what started a daemon, only when its Java gives it away`() {
        val ps = """
            1 100 /Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/java -Xmx2g -cp /g.jar org.gradle.launcher.daemon.bootstrap.GradleDaemon 9.1
            2 100 /Users/dev/.vscode/extensions/redhat.java-1.59.0-darwin-arm64/jre/25/bin/java -Xmx1g -cp /g.jar org.gradle.launcher.daemon.bootstrap.GradleDaemon 9.1
            3 100 /Users/dev/Library/Java/JavaVirtualMachines/jbr-21/Contents/Home/bin/java -Xmx1g -cp /g.jar org.gradle.launcher.daemon.bootstrap.GradleDaemon 9.1
        """.trimIndent()
        assertEquals(listOf("Android Studio", "VS Code", null), Daemons.parse(ps).map { it.startedBy })
    }

    @Test fun `a daemon's log says what it built and whether it's building now`() {
        val log = java.nio.file.Files.createTempDirectory("daemon").resolve("daemon-1.out.log")
        val received = "[INFO] [org.gradle.launcher.daemon.server.DefaultIncomingConnectionHandler] Received command: Build{id=%s, currentDir=%s}."
        val done = "[DEBUG] [org.gradle.launcher.daemon.server.exec.ExecuteBuild] The daemon has finished executing the build."
        val lines = mutableListOf(
            "2026-12-16T22:31:10.776+0530 " + received.format("a", "/p/app"),
            "2026-12-16T22:31:20.000+0530 $done",
            "2026-12-16T22:40:00.000+0530 " + received.format("b", "/p/lib"),
            "2026-12-16T22:41:00.000+0530 $done",
            "2026-12-16T22:50:00.000+0530 " + received.format("c", "/p/app"),
        )
        java.nio.file.Files.write(log, lines)
        val busy = DaemonLogs.activity(log)!!
        assertEquals(listOf("/p/lib", "/p/app"), busy.projects.map { it.toString() }) // latest last
        assertEquals(true to java.time.Instant.parse("2026-12-16T17:20:00Z"), busy.building to busy.since)
        java.nio.file.Files.write(log, lines + "2026-12-16T22:55:00.000+0530 $done")
        val idle = DaemonLogs.activity(log)!!
        assertEquals(false to java.time.Instant.parse("2026-12-16T17:25:00Z"), idle.building to idle.since)
    }

    @Test fun `stop asks first, then forces a process that ignores the request`() {
        val polite = ProcessBuilder("sleep", "60").start()
        // Ignored signals survive exec, so this sleep ignores the polite stop, like the stuck daemon did.
        val stubborn = ProcessBuilder("sh", "-c", "trap '' TERM; exec sleep 60").start()
        Thread.sleep(300) // let the trap be set before we signal

        val result = Daemons.stop(
            listOf(polite, stubborn).map { Daemon(it.pid(), DaemonKind.GRADLE, null, 1, null) },
            Duration.ofSeconds(1),
        )

        assertEquals(StopResult(stopped = 2, forced = 1, stillRunning = 0, freedMb = 2), result)
        assertFalse(polite.isAlive || stubborn.isAlive)
    }

    @Test fun `busy spots a process using the processor and ignores an idle one`() {
        val idle = ProcessBuilder("sleep", "60").start()
        val spinning = ProcessBuilder("sh", "-c", "while :; do :; done").start()
        try {
            val daemons = listOf(idle, spinning).map { Daemon(it.pid(), DaemonKind.GRADLE, null, 1, null) }
            assertEquals(setOf(spinning.pid()), Daemons.busy(daemons))
        } finally {
            idle.destroyForcibly(); spinning.destroyForcibly()
        }
    }

    @Test fun `cpu time formats from ps`() {
        assertEquals(1_880, Daemons.cpuMillis("0:01.88"))
        assertEquals(3_723_500, Daemons.cpuMillis("1:02:03.50"))
        assertEquals(90_061_000, Daemons.cpuMillis("1-01:01:01.00"))
    }

    @Test fun `emulator memory adds up qemu processes only`() = assertEquals(
        3072,
        Daemons.emulatorsMb(
            "2097152 /sdk/emulator/qemu/darwin-aarch64/qemu-system-aarch64 -avd Pixel_9\n" +
                "1048576 /sdk/emulator/qemu/darwin-aarch64/qemu-system-aarch64 -avd api28_phone\n" +
                " 512000 /Applications/Safari.app/Contents/MacOS/Safari\n",
        ),
    )
}
