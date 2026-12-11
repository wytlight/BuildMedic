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
                Daemon(29355, DaemonKind.GRADLE, "8.13", 107, 1024),
                Daemon(29374, DaemonKind.KOTLIN, "2.2.0", 38, 24),
            ),
            Daemons.parse(ps),
        )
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
