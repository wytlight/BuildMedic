package io.github.wytlight.buildmedic.core

enum class Cause { KOTLIN_DAEMON_MEMORY, GRADLE_HEAP, METASPACE, DAEMON_DISAPPEARED, KOTLIN_DAEMON_CRASH, DISK_FULL, LOCK, NO_DEVICE }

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

    /**
     * [limits] are the ones the Memory settings tab stands behind for this Mac, so both places name the same number;
     * [current] are today's. [heapDump] is the memory dump a Gradle daemon left behind, see [HeapDumps].
     */
    fun explain(text: String, gradleJvmArgs: List<String> = emptyList(), limits: Suggestion? = null, heapDump: String? = null,
                current: Suggestion? = null): List<Diagnosis> {
        fun has(vararg phrases: String) = phrases.any { text.contains(it, ignoreCase = true) }
        val out = mutableListOf<Diagnosis>()

        val kotlinMemory = has("kotlin.daemon.jvmargs=-Xmx", "Failed to compile with Kotlin daemon : Not enough memory")
        if (kotlinMemory) out += kotlinDaemonMemory(limits, current)

        val heapSpace = has("OutOfMemoryError: Java heap space", "What went wrong:\nJava heap space",
            "Out of memory. Java heap space", "GC overhead limit exceeded",
            "garbage collector is thrashing") // Gradle stops its own daemon before the real out-of-memory error
        // Gradle's own heap: it says so, or nothing points at the Kotlin daemon instead.
        val gradleHeap = has("org.gradle.jvmargs=-Xmx", "running out of JVM heap space") || (heapSpace && !kotlinMemory)
        // "Could not receive": seen for real from a daemon stuck collecting garbage at its limit, still running.
        val disappeared = has("daemon disappeared unexpectedly", "daemon has disappeared", "Could not receive a message from the daemon")
        // A daemon that hit its own limit can hang and then vanish without ever reporting it: the dump gives it away.
        val dump = heapDump?.takeIf { disappeared }
        // With this flag Java quits on running out of memory and prints nothing: "disappeared" is the only trace.
        val hiddenByFlag = disappeared && !gradleHeap && gradleJvmArgs.any { it == "-XX:+ExitOnOutOfMemoryError" || it == "-XX:+CrashOnOutOfMemoryError" }
        if (gradleHeap || dump != null || hiddenByFlag) out += gradleHeap(xmx(gradleJvmArgs), limits, dump, hiddenByFlag && dump == null)

        if (has("OutOfMemoryError: Metaspace")) out += metaspace(flag(gradleJvmArgs, "-XX:MaxMetaspaceSize="))
        if (disappeared && out.none { it.cause == Cause.GRADLE_HEAP || it.cause == Cause.METASPACE }) out += daemonDisappeared()
        if (!kotlinMemory && has("Could not connect to Kotlin compile daemon", "Could not connect to kotlin daemon",
                "Failed connecting to the daemon", "Daemon compilation failed")) out += kotlinDaemonCrash()
        if (has("No space left on device")) out += diskFull()
        if (has("Timeout waiting to lock", "currently in use by another Gradle instance", "has already been locked",
                "Cannot lock")) out += lock()
        if (has("No connected devices")) out += noDevice()
        return out
    }

    private fun kotlinDaemonMemory(limits: Suggestion?, current: Suggestion?) = Diagnosis(
        Cause.KOTLIN_DAEMON_MEMORY,
        "Kotlin compiler out of memory",
        "Kotlin code is compiled in a separate process, the Kotlin daemon. Its memory limit comes from " +
            "kotlin.daemon.jvmargs, or from Gradle's own limit (org.gradle.jvmargs) when that isn't set, and it was too small.",
        if (limits != null && current != null && limits.kotlinXmxMb <= current.kotlinXmxMb)
            "Its limit (${mb(current.kotlinXmxMb)}) is already as high as fits this Mac next to your other limits. Close the emulator " +
                "and other heavy apps, or lower Gradle's limit to make room, then stop the old daemons."
        else "Set kotlin.daemon.jvmargs=" + (limits?.let { "${xmxFlag(it.kotlinXmxMb)}, which fits this Mac," } ?: "-Xmx2g (or higher on big projects)") +
            " in your own gradle.properties, then stop the old daemons so the new limit takes effect.",
        "kotlin.daemon.jvmargs",
    )

    private fun xmxFlag(mb: Long) = if (mb % 1024 == 0L) "-Xmx${mb / 1024}g" else "-Xmx${mb}m"

    private fun gradleHeap(xmxMb: Long?, limits: Suggestion?, dump: String?, hiddenByFlag: Boolean = false) = Diagnosis(
        Cause.GRADLE_HEAP,
        "Gradle out of memory",
        "The Gradle daemon, the background process that runs your build, " + (if (hiddenByFlag) "most likely " else "") +
            "used up all the memory it is allowed" + (xmxMb?.let { " (${mb(it)})" } ?: "") +
            (if (hiddenByFlag) " and quit without a word: your org.gradle.jvmargs has -XX:+ExitOnOutOfMemoryError, which makes " +
                "Java exit silently, so the build only says the daemon disappeared. Remove it to see the error next time." else ".") +
            (dump?.let { " It left a memory dump in the project folder, $it, which is safe to delete." } ?: ""),
        raiseGradle(xmxMb, limits) +
            ", then stop the old daemons. A running daemon can't be given more memory, only stopped, and the next build will be a bit slower while it warms up.",
        "org.gradle.jvmargs",
    )

    private fun raiseGradle(xmxMb: Long?, limits: Suggestion?): String {
        val raise = "Raise -Xmx in org.gradle.jvmargs in your own gradle.properties"
        return when {
            limits == null -> raise + (xmxMb?.let { ", for example to ${mb(maxOf(it * 2, 2048))}" } ?: "")
            xmxMb == null || xmxMb < limits.gradleXmxMb -> "$raise to ${mb(limits.gradleXmxMb)}, which fits this Mac"
            else -> "Your limit is already as high as fits this Mac (${mb(limits.gradleXmxMb)}). Close the emulator and other heavy apps, " +
                "raise -Xmx in org.gradle.jvmargs a little further"
        }
    }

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
        "The Gradle daemon, the background process that runs your build, quit or stopped answering and left no error " +
            "behind. Most often it ran out of its own memory; sometimes macOS closes it because the whole Mac ran out.",
        "Stop the daemons and build again. If it happens again, raise -Xmx in org.gradle.jvmargs in your own gradle.properties, " +
            "or close the emulator and other heavy apps if your Mac is short of memory.",
        "org.gradle.jvmargs",
    )

    private fun noDevice() = Diagnosis(
        Cause.NO_DEVICE,
        "No device to install on",
        "The app was built, but installing it needs a running emulator or a connected phone, and there was none.",
        "Start an emulator in Device Manager, or connect a phone with USB debugging on, then try again. " +
            "To only build the app, run assembleDebug instead of installDebug.",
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
        "Free some space, then build again. BuildMedic's Disk tab shows what can go safely, such as old Android Studio " +
            "versions, Gradle versions no project uses and old emulators.",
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
