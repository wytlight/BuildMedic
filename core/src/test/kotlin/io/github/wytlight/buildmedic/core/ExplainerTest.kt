package io.github.wytlight.buildmedic.core

import io.github.wytlight.buildmedic.core.Cause.*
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

    @Test fun `xmx parsing`() {
        assertEquals(16384, Explainer.xmx(listOf("-Xmx16g")))
        assertEquals(512, Explainer.xmx(listOf("-Xmx512M")))
        assertEquals(null, Explainer.xmx(listOf("-Xms1g")))
    }
}
