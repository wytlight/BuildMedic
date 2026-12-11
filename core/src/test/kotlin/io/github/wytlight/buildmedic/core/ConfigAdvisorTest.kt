package io.github.wytlight.buildmedic.core

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfigAdvisorTest {
    private val user = Files.createTempDirectory("gradle-user-home")
    private val project = Files.createTempDirectory("project")
    private val ram32 = 32L * 1024

    private fun advise(userProps: String = "", projectProps: String = "", studio: Long = 4096, emulators: Long = 0): Advice {
        Files.writeString(user.resolve("gradle.properties"), userProps)
        Files.writeString(project.resolve("gradle.properties"), projectProps)
        return ConfigAdvisor.advise(ConfigAdvisor.settings(project, user), ram32, studio, emulators)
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
        assertTrue("copies Gradle's limit" in a.recommendations.single { it.key == "kotlin.daemon.jvmargs" }.why)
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

    // 32 GB Mac, Studio 2 GB, no emulator: suggests Gradle 13 GB and Kotlin 6 GB.
    @Test fun `nothing set - a shared minimum for the team, personal limits for this Mac`() {
        val a = advise(studio = 2048)
        assertEquals(ConfigAdvisor.TEAM_MINIMUM, a.rec(Source.PROJECT, "org.gradle.jvmargs")!!.line)
        assertEquals("-Xmx13g -XX:MaxMetaspaceSize=1g", a.rec(Source.USER, "org.gradle.jvmargs")!!.line)
        assertEquals("-Xmx6g", a.rec(Source.USER, "kotlin.daemon.jvmargs")!!.line)
    }

    @Test fun `a personal line keeps the project's other options`() {
        val a = advise(projectProps = "org.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8\n", studio = 2048)
        assertEquals(null, a.rec(Source.PROJECT, "org.gradle.jvmargs"))
        val r = a.rec(Source.USER, "org.gradle.jvmargs")!!
        assertEquals("Add" to "-Xmx13g -XX:MaxMetaspaceSize=1g -Dfile.encoding=UTF-8", r.action to r.line)
    }

    @Test fun `a personal line that lowers the limit and drops options is fixed`() {
        val a = advise(userProps = "org.gradle.jvmargs=-Xmx1g\n", projectProps = "org.gradle.jvmargs=-Xmx4g -XX:+UseParallelGC\n", studio = 2048)
        val r = a.rec(Source.USER, "org.gradle.jvmargs")!!
        assertEquals("Change" to "-Xmx13g -XX:MaxMetaspaceSize=1g -XX:+UseParallelGC", r.action to r.line)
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
}
