package io.github.wytlight.buildmedic.core

enum class Cause { KOTLIN_DAEMON_MEMORY, GRADLE_HEAP, METASPACE, DAEMON_DISAPPEARED, KOTLIN_DAEMON_CRASH, DISK_FULL, LOCK }

/**
 * One cause of a failed build, in plain words.
 * [settingKey] is the gradle.properties key the fix is about, if any, so the UI can open the right file.
 */
data class Diagnosis(
    val cause: Cause,
    val title: String,
    val explanation: String,
    val fix: String,
    val settingKey: String? = null,
)

/** Turns failure text (build output, exception messages, daemon logs) into plain-words diagnoses, most direct cause first. */
object Explainer {

    fun explain(text: String, gradleJvmArgs: List<String> = emptyList()): List<Diagnosis> {
        fun has(vararg phrases: String) = phrases.any { text.contains(it, ignoreCase = true) }
        val out = mutableListOf<Diagnosis>()

        val kotlinMemory = has("kotlin.daemon.jvmargs=-Xmx", "Failed to compile with Kotlin daemon : Not enough memory")
        if (kotlinMemory) out += kotlinDaemonMemory()

        val heapSpace = has("OutOfMemoryError: Java heap space", "What went wrong:\nJava heap space",
            "Out of memory. Java heap space", "GC overhead limit exceeded",
            "garbage collector is thrashing") // Gradle stops its own daemon before the real out-of-memory error
        // Gradle's own heap: it says so, or nothing points at the Kotlin daemon instead.
        val gradleHeap = has("org.gradle.jvmargs=-Xmx", "running out of JVM heap space") || (heapSpace && !kotlinMemory)
        if (gradleHeap) out += gradleHeap(xmx(gradleJvmArgs))

        if (has("OutOfMemoryError: Metaspace")) out += metaspace(flag(gradleJvmArgs, "-XX:MaxMetaspaceSize="))
        if (has("daemon disappeared unexpectedly", "daemon has disappeared")) out += daemonDisappeared()
        if (!kotlinMemory && has("Could not connect to Kotlin compile daemon", "Could not connect to kotlin daemon",
                "Failed connecting to the daemon", "Daemon compilation failed")) out += kotlinDaemonCrash()
        if (has("No space left on device")) out += diskFull()
        if (has("Timeout waiting to lock", "currently in use by another Gradle instance", "has already been locked",
                "Cannot lock")) out += lock()
        return out
    }

    private fun kotlinDaemonMemory() = Diagnosis(
        Cause.KOTLIN_DAEMON_MEMORY,
        "Kotlin compiler out of memory",
        "Kotlin code is compiled in a separate process, the Kotlin daemon. Its memory limit comes from " +
            "kotlin.daemon.jvmargs, or from Gradle's own limit (org.gradle.jvmargs) when that isn't set, and it was too small.",
        "Set kotlin.daemon.jvmargs=-Xmx2g (or higher on big projects) in your own gradle.properties, then stop the old daemons " +
            "so the new limit takes effect.",
        "kotlin.daemon.jvmargs",
    )

    private fun gradleHeap(xmxMb: Long?) = Diagnosis(
        Cause.GRADLE_HEAP,
        "Gradle out of memory",
        "The Gradle daemon, the background process that runs your build, used up all the memory it is allowed" +
            (xmxMb?.let { " (${mb(it)})" } ?: "") + ".",
        "Raise -Xmx in org.gradle.jvmargs in your own gradle.properties" +
            (xmxMb?.let { ", for example to ${mb(maxOf(it * 2, 2048))}" } ?: "") +
            ", then stop the old daemons. A running daemon can't be given more memory, only stopped, and the next build will be a bit slower while it warms up.",
        "org.gradle.jvmargs",
    )

    private fun metaspace(current: String?) = Diagnosis(
        Cause.METASPACE,
        "Gradle out of Metaspace",
        "Metaspace is the memory Java uses for loaded code, separate from the main memory limit. Builds with many " +
            "modules and plugins need a lot of it" + (current?.let { "; the limit is $it" } ?: "") + ".",
        "Raise -XX:MaxMetaspaceSize in org.gradle.jvmargs in your own gradle.properties (1g is a common value for large projects), then stop the old daemons.",
        "org.gradle.jvmargs",
    )

    private fun daemonDisappeared() = Diagnosis(
        Cause.DAEMON_DISAPPEARED,
        "Gradle stopped mid-build",
        "This usually means your Mac ran out of memory and closed it, or Java crashed.",
        "Close the emulator or other heavy apps and build again. If it keeps happening, the memory limits for Gradle, " +
            "Kotlin, Android Studio and the emulator together are probably more than your Mac's memory.",
    )

    private fun kotlinDaemonCrash() = Diagnosis(
        Cause.KOTLIN_DAEMON_CRASH,
        "Kotlin compiler not responding",
        "The Kotlin daemon, the separate process that compiles Kotlin, crashed or stopped responding.",
        "Stop the Gradle and Kotlin daemons and build again.",
    )

    private fun diskFull() = Diagnosis(
        Cause.DISK_FULL,
        "Disk full",
        "The build couldn't write its files because there is no free space left.",
        "Free some space, for example old build folders or old Android Studio versions, then build again.",
    )

    private fun lock() = Diagnosis(
        Cause.LOCK,
        "Build files locked",
        "Another Gradle process is holding on to it, usually a daemon left over from an earlier build or from the Terminal.",
        "Stop all Gradle daemons and build again.",
    )

    /** -Xmx from JVM args, in MB. Last one wins, as in Java. */
    fun xmx(args: List<String>): Long? = flag(args, "-Xmx")?.let(::toMb)

    private fun flag(args: List<String>, prefix: String) = args.lastOrNull { it.startsWith(prefix) }?.removePrefix(prefix)

    private fun toMb(size: String): Long? {
        val n = size.dropLast(1).toLongOrNull() ?: return size.toLongOrNull()?.let { it / (1024 * 1024) }
        return when (size.last().lowercaseChar()) {
            'k' -> n / 1024
            'm' -> n
            'g' -> n * 1024
            else -> null
        }
    }

    private fun mb(n: Long) = if (n >= 1024 && n % 1024 == 0L) "${n / 1024} GB" else "$n MB"
}
