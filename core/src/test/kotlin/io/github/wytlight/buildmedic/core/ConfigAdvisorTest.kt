package io.github.wytlight.buildmedic.core

import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfigAdvisorTest {
    private val user = Files.createTempDirectory("gradle-user-home")
    private val project = Files.createTempDirectory("project")
    private val ram32 = 32L * 1024

    private fun advise(userProps: String = "", projectProps: String = "", studio: Long = 4096, emulators: Long = 0, ram: Long = ram32,
                       failed: List<OutOfMemory> = emptyList()): Advice {
        Files.writeString(user.resolve("gradle.properties"), userProps)
        Files.writeString(project.resolve("gradle.properties"), projectProps)
        return ConfigAdvisor.advise(ConfigAdvisor.settings(project, user), ram, studio, emulators, failed)
    }

    private fun Advice.mb(what: String) = budget.single { it.what == what }.mb

    @Test fun `nothing set gives Gradle's defaults and no warnings`() {
        val a = advise()
        assertEquals(512, a.mb("Gradle daemon"))
        assertEquals(384, a.mb("Gradle Metaspace"))
        assertEquals(512, a.mb("Kotlin daemon")) // copies Gradle's
        assertEquals(emptyList(), a.findings)
    }

    @Test fun `jvmargs without Xmx means a quarter of RAM, as measured on Gradle 8_13 and 9_9_4`() {
        val a = advise(projectProps = "org.gradle.jvmargs=-Dfile.encoding=UTF-8\n")
        assertEquals(8192, a.mb("Gradle daemon"))
        assertTrue(a.findings.any { it.title == "Gradle's memory limit is missing" })
    }

    @Test fun `the brief's example is over budget on 32 GB`() {
        // Gradle -Xmx16g + 2g Metaspace + Kotlin -Xmx6g, plus Studio and an emulator: more than 32 GB.
        val a = advise(
            projectProps = "org.gradle.jvmargs=-Xmx16g -XX:MaxMetaspaceSize=2g\nkotlin.daemon.jvmargs=-Xmx6g\n",
            studio = 4096, emulators = 4096,
        )
        assertEquals(36L * 1024, a.totalMb)
        assertEquals("These limits add up to more than your Mac's memory", a.findings.first().title)
    }

    @Test fun `kotlin daemon copying a big Gradle limit is flagged`() {
        val a = advise(projectProps = "org.gradle.jvmargs=-Xmx8g\n")
        assertEquals(8192, a.mb("Kotlin daemon"))
        assertTrue(a.findings.any { it.title == "The Kotlin compiler copies Gradle's limit" })
        assertEquals(null, a.rec(Source.USER, "kotlin.daemon.jvmargs")) // no number without a failure
    }

    @Test fun `in-process Kotlin has no daemon`() =
        assertEquals(0, advise(projectProps = "kotlin.compiler.execution.strategy=in-process\n").mb("Kotlin daemon"))

    @Test fun `user-level jvmargs replaces the project's entirely, and secrets are never read`() {
        val a = advise(
            userProps = "org.gradle.jvmargs=-Xmx4g\nmavenCentralPassword=hunter2\n",
            projectProps = "org.gradle.jvmargs=-Xmx6g -XX:MaxMetaspaceSize=1g\nkotlin.daemon.jvmargs=-Xmx3g\n",
        )
        val s = a.settings.single { it.key == "org.gradle.jvmargs" }
        assertEquals(Source.USER, s.source)
        assertEquals("-Xmx6g -XX:MaxMetaspaceSize=1g", s.hiddenProjectValue)
        assertEquals(4096, a.mb("Gradle daemon"))
        assertTrue(a.findings.any { it.title == "Your personal org.gradle.jvmargs replaces the project's" })
        assertFalse(a.toString().contains("hunter2"))
    }

    private fun Advice.rec(where: Source, key: String) = recommendations.singleOrNull { it.where == where && it.key == key }

    private fun ranOut(cause: Cause, gb: Long) = listOf(OutOfMemory(cause, gb * 1024, Instant.parse("2026-12-16T12:00:00Z"), "big-app"))

    @Test fun `nothing set - a shared minimum for the team, and no personal numbers until a build runs out`() {
        val a = advise(studio = 2048)
        assertEquals(ConfigAdvisor.TEAM_MINIMUM, a.rec(Source.PROJECT, "org.gradle.jvmargs")!!.line)
        assertEquals(null, a.rec(Source.USER, "org.gradle.jvmargs"))
        assertEquals(null, a.rec(Source.USER, "kotlin.daemon.jvmargs"))
    }

    // 32 GB Mac, Studio 2 GB, no emulator: the formula says Gradle 13 GB, Kotlin 6 GB.
    @Test fun `after Gradle runs out of memory, raise it as far as fits, keeping the project's other options`() {
        val project = "org.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8\nkotlin.daemon.jvmargs=-Xmx2g\n"
        val a = advise(projectProps = project, studio = 2048, failed = ranOut(Cause.GRADLE_HEAP, 2))
        assertEquals(null, a.rec(Source.PROJECT, "org.gradle.jvmargs"))
        val r = a.rec(Source.USER, "org.gradle.jvmargs")!!
        assertEquals("Add" to "-Xmx13g -Dfile.encoding=UTF-8", r.action to r.line)
        assertTrue("Gradle ran out of memory at 2 GB" in r.gain && "(big-app)" in r.gain, r.gain)
        assertEquals(13L * 1024, a.limits.gradleXmxMb) // what the failure pop-up names
        // Once the limit is above the one that failed, the failure no longer counts: the line keeps its 4 GB.
        assertEquals("-Xmx4g -Dfile.encoding=UTF-8", advise("org.gradle.jvmargs=-Xmx4g\n", project, studio = 2048,
            failed = ranOut(Cause.GRADLE_HEAP, 2)).rec(Source.USER, "org.gradle.jvmargs")!!.line)
    }

    @Test fun `a personal line that lowers the limit and drops options is fixed, keeping its limit`() {
        val a = advise(userProps = "org.gradle.jvmargs=-Xmx1g\n", projectProps = "org.gradle.jvmargs=-Xmx4g -XX:+UseParallelGC\n", studio = 2048)
        val r = a.rec(Source.USER, "org.gradle.jvmargs")!!
        assertEquals("Change" to "-Xmx1g -XX:+UseParallelGC", r.action to r.line)
        assertTrue("lowers the project's limit" in r.why && "drops the project's -XX:+UseParallelGC" in r.why, r.why)
    }

    @Test fun `settings that already fit get no recommendation`() {
        val a = advise(userProps = "org.gradle.jvmargs=-Xmx13g -XX:MaxMetaspaceSize=1g\nkotlin.daemon.jvmargs=-Xmx6g\n",
            projectProps = "org.gradle.jvmargs=-Xmx2g\n", studio = 2048)
        assertEquals(emptyList(), a.recommendations)
    }

    @Test fun `suggestions fit in RAM next to Studio and an emulator`() {
        val s = ConfigAdvisor.suggest(ram32, studioHeapMb = 4096, emulatorsMb = 2048)
        assertEquals(Suggestion(gradleXmxMb = 11264, kotlinXmxMb = 5120, metaspaceMb = 1024), s)
        assertEquals(Suggestion(2048, 1024, 1024), ConfigAdvisor.suggest(8L * 1024, 4096, 2048)) // floors on a small Mac
    }

    @Test fun `the brief's example without an emulator is close to the limit`() {
        val a = advise(projectProps = "org.gradle.jvmargs=-Xmx16g -XX:MaxMetaspaceSize=2g\nkotlin.daemon.jvmargs=-Xmx6g\n", studio = 2048)
        assertEquals(30L * 1024, a.totalMb)
        assertEquals("These limits use almost all of your Mac's memory", a.findings.first().title)
    }

    // Seen for real on a 48 GB Mac with an app of hundreds of modules: 20 GB worked, 10 GB and 16 GB failed. 0.1.1 still said
    // "lower it to 16 GB", cut Metaspace to 1 GB and put both -Xms2g and -Xms6g in the line.
    private val bigApp = "org.gradle.jvmargs=-Xmx20g -XX:MaxMetaspaceSize=2g -Xms2g -XX:+UseParallelGC -Dkotlin.daemon.jvm.options=-XX:+UseParallelGC\n" +
        "kotlin.daemon.jvmargs=-Xmx4g\n"
    private val bigAppProject = "org.gradle.jvmargs=-Xms6g -Xmx8g -XX:+UseParallelGC -Dkotlin.daemon.jvm.options=-XX:+UseParallelGC\n"

    @Test fun `limits that work and fit are left alone`() {
        val a = advise(bigApp, bigAppProject, studio = 8192, ram = 48L * 1024)
        assertEquals(38L * 1024, a.totalMb)
        assertEquals(emptyList(), a.recommendations)
    }

    @Test fun `a fixed line keeps your own values for flags the project also sets`() {
        // Too much for 32 GB, so Gradle is lowered: -Xms and Metaspace stay as you wrote them.
        val a = advise(bigApp, bigAppProject, studio = 8192)
        val line = a.rec(Source.USER, "org.gradle.jvmargs")!!.line
        assertEquals("-Xmx10g -XX:MaxMetaspaceSize=2g -Xms2g -XX:+UseParallelGC -Dkotlin.daemon.jvm.options=-XX:+UseParallelGC", line)
    }

    @Test fun `a raise after a failure only goes as far as fits`() {
        // 48 GB, 38 GB of limits: 85% leaves under 3 GB, so Kotlin goes from 4 to 6 GB, not the formula's 8.
        val a = advise(bigApp, bigAppProject, studio = 8192, ram = 48L * 1024, failed = ranOut(Cause.KOTLIN_DAEMON_MEMORY, 4))
        assertEquals("-Xmx6g", a.rec(Source.USER, "kotlin.daemon.jvmargs")!!.line)
        // With room to spare, the formula's number.
        val roomy = advise("org.gradle.jvmargs=-Xmx4g\nkotlin.daemon.jvmargs=-Xmx1g\n", studio = 2048, failed = ranOut(Cause.KOTLIN_DAEMON_MEMORY, 1))
        assertEquals("-Xmx6g", roomy.rec(Source.USER, "kotlin.daemon.jvmargs")!!.line)
        // Under 1 GB of room (an emulator takes 2 GB): nothing to raise; the pop-up says to close heavy apps instead.
        val full = advise(bigApp, bigAppProject, studio = 8192, emulators = 2048, ram = 48L * 1024, failed = ranOut(Cause.GRADLE_HEAP, 20))
        assertEquals(null, full.rec(Source.USER, "org.gradle.jvmargs"))
        assertEquals(20L * 1024, full.limits.gradleXmxMb)
    }

    @Test fun `exiting on out of memory without a heap dump is flagged`() {
        val hidden = advise("org.gradle.jvmargs=-Xmx8g -XX:+ExitOnOutOfMemoryError\n")
        assertTrue(hidden.findings.any { it.title == "Out-of-memory errors are hidden" })
        val kept = advise("org.gradle.jvmargs=-Xmx8g -XX:+ExitOnOutOfMemoryError -XX:+HeapDumpOnOutOfMemoryError\n")
        assertFalse(kept.findings.any { it.title == "Out-of-memory errors are hidden" })
    }
}
