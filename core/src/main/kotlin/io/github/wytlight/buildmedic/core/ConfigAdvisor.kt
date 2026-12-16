package io.github.wytlight.buildmedic.core

import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

enum class Source { USER, PROJECT, DEFAULT }

/** One build setting, the value Gradle uses and where it comes from, plus what the project's own file says. */
data class Setting(val key: String, val value: String?, val source: Source, val file: Path?, val projectValue: String? = null) {
    /** The project's value when the user-level file replaces it: Gradle takes the whole user-level string, so nothing of it survives. */
    val hiddenProjectValue get() = projectValue?.takeIf { source == Source.USER && it != value }
    val userValue get() = value?.takeIf { source == Source.USER }
}

/**
 * A change to one gradle.properties: [where] is [Source.USER] (this Mac only) or [Source.PROJECT] (the whole team, via Git).
 * [title] and [gain] are the plain-words version shown first; [why] is the detail behind "Why?".
 */
data class Recommendation(val where: Source, val action: String, val key: String, val line: String,
                          val title: String, val gain: String, val why: String)

data class MemoryLine(val what: String, val mb: Long, val note: String)

data class Finding(val title: String, val detail: String, val settingKey: String? = null)

data class Suggestion(val gradleXmxMb: Long, val kotlinXmxMb: Long, val metaspaceMb: Long)

/** A build that ran out of memory: [cause] is [Cause.GRADLE_HEAP] or [Cause.KOTLIN_DAEMON_MEMORY], at [limitMb]. */
data class OutOfMemory(val cause: Cause, val limitMb: Long, val at: java.time.Instant, val project: String)

data class Advice(
    val settings: List<Setting>,
    val budget: List<MemoryLine>,
    val totalMb: Long,
    val ramMb: Long,
    val findings: List<Finding>,
    val suggestion: Suggestion,
    val recommendations: List<Recommendation> = emptyList(),
    /** The limits BuildMedic stands behind right now: today's, or the recommended ones. The failure pop-up names these. */
    val limits: Suggestion = suggestion,
)

/** Effective Gradle and Kotlin memory settings, what they add up to, and what to change. */
object ConfigAdvisor {

    /** Only these keys are ever read: the user-level file often holds passwords and signing keys. */
    val KEYS = listOf(
        "org.gradle.jvmargs", "kotlin.daemon.jvmargs", "kotlin.compiler.execution.strategy",
        "org.gradle.parallel", "org.gradle.workers.max", "org.gradle.caching", "org.gradle.configuration-cache",
    )

    /** macOS, the browser, Slack and friends. */
    const val OTHER_APPS_MB = 4096L

    fun settings(projectDir: Path, gradleUserHome: Path = GradleProperties.defaultUserHome()): List<Setting> {
        val userFile = gradleUserHome.resolve("gradle.properties")
        val projectFile = projectDir.resolve("gradle.properties")
        val user = read(userFile)
        val project = read(projectFile)
        return KEYS.map { key ->
            when {
                user[key] != null -> Setting(key, user[key], Source.USER, userFile, project[key])
                project[key] != null -> Setting(key, project[key], Source.PROJECT, projectFile, project[key])
                else -> Setting(key, null, Source.DEFAULT, null)
            }
        }
    }

    /** Your own gradle.properties' values for [KEYS], and nothing else from that file. */
    fun userValues(gradleUserHome: Path = GradleProperties.defaultUserHome()) = read(gradleUserHome.resolve("gradle.properties"))

    private fun read(file: Path): Map<String, String> {
        if (!Files.isRegularFile(file)) return emptyMap()
        val all = Properties().apply { Files.newBufferedReader(file).use(::load) }
        return KEYS.mapNotNull { k -> all.getProperty(k)?.trim()?.let { k to it } }.toMap()
    }

    /** [failures]: builds that ran out of memory, the only reason to raise a limit. */
    fun advise(settings: List<Setting>, ramMb: Long, studioHeapMb: Long, emulatorsMb: Long,
               failures: List<OutOfMemory> = emptyList()): Advice {
        val byKey = settings.associateBy { it.key }
        val findings = mutableListOf<Finding>()
        val quarterRam = ramMb / 4

        // Gradle daemon. Verified on Gradle 8.13 and 9.9.4: unset -> 512 MB heap + 384 MB Metaspace;
        // set without -Xmx -> Java's default (a quarter of RAM) and no Metaspace limit.
        val gradleArgs = byKey["org.gradle.jvmargs"]?.value?.split(Regex("\\s+"))
        val gradleXmx = when {
            gradleArgs == null -> 512L
            else -> Explainer.xmx(gradleArgs) ?: quarterRam.also {
                findings += Finding(
                    "Gradle's memory limit is missing",
                    "org.gradle.jvmargs is set but has no -Xmx, so Java's default applies: a quarter of your RAM " +
                        "(${gb(it)}), not Gradle's usual 512 MB. The Kotlin daemon may copy it too.",
                    "org.gradle.jvmargs",
                )
            }
        }
        val metaspaceSet = gradleArgs?.lastOrNull { it.startsWith("-XX:MaxMetaspaceSize=") }?.let { Explainer.xmx(listOf("-Xmx" + it.substringAfter('='))) }
        val metaspace = when {
            gradleArgs == null -> 384L
            metaspaceSet != null -> metaspaceSet
            else -> 512L // ponytail: no limit; 512 MB is a typical large-build figure, real use can be higher
        }

        // Kotlin daemon: copies Gradle's jvmargs when kotlin.daemon.jvmargs is unset (seen in ps on this Mac).
        val inProcess = byKey["kotlin.compiler.execution.strategy"]?.value == "in-process"
        val kotlinArgs = byKey["kotlin.daemon.jvmargs"]?.value?.split(Regex("\\s+"))
        val kotlinXmx = when {
            inProcess -> 0L
            kotlinArgs != null -> Explainer.xmx(kotlinArgs) ?: quarterRam
            else -> gradleXmx
        }
        if (!inProcess && kotlinArgs == null && gradleXmx >= 2048) findings += Finding(
            "The Kotlin compiler copies Gradle's limit",
            "kotlin.daemon.jvmargs isn't set, so the Kotlin daemon gets Gradle's ${gb(gradleXmx)} too, and both can grow to it " +
                "at the same time. Set kotlin.daemon.jvmargs to give it a limit of its own.",
            "kotlin.daemon.jvmargs",
        )

        // Seen for real: with this flag a Gradle out of memory only shows up as "daemon disappeared", with no error anywhere.
        val exitsOnOom = gradleArgs.orEmpty().any { it == "-XX:+ExitOnOutOfMemoryError" || it == "-XX:+CrashOnOutOfMemoryError" }
        if (exitsOnOom && "-XX:+HeapDumpOnOutOfMemoryError" !in gradleArgs.orEmpty()) findings += Finding(
            "Out-of-memory errors are hidden",
            "-XX:+ExitOnOutOfMemoryError makes Gradle quit the moment it runs out of memory, without an error message or a " +
                "memory dump, so the build only says the daemon disappeared. Remove it to see the error, or add " +
                "-XX:+HeapDumpOnOutOfMemoryError to keep a memory dump (as big as the limit, written to the project folder).",
            "org.gradle.jvmargs",
        )

        settings.filter { it.hiddenProjectValue != null }.forEach {
            findings += Finding(
                "Your personal ${it.key} replaces the project's",
                "Your user-level value (${it.value}) is used, and the project's (${it.hiddenProjectValue}) is ignored " +
                    "entirely, including any other flags in it. Teammates without a personal value get the project's.",
                it.key,
            )
        }

        val budget = listOf(
            MemoryLine("Gradle daemon", gradleXmx, if (gradleArgs == null) "Gradle's default" else "-Xmx"),
            MemoryLine("Gradle Metaspace", metaspace, when {
                gradleArgs == null -> "Gradle's default"
                metaspaceSet != null -> "-XX:MaxMetaspaceSize"
                else -> "no limit set; estimate"
            }),
            MemoryLine("Kotlin daemon", kotlinXmx, when {
                inProcess -> "compiles inside Gradle"
                kotlinArgs != null -> "kotlin.daemon.jvmargs"
                else -> "copied from Gradle"
            }),
            MemoryLine("Android Studio", studioHeapMb, "its own memory limit"),
            MemoryLine("Running emulators", emulatorsMb, "in use now"),
            MemoryLine("macOS and other apps", OTHER_APPS_MB, "rough allowance"),
        )
        val total = budget.sumOf { it.mb }
        if (total > ramMb) findings.add(0, Finding(
            "These limits add up to more than your Mac's memory",
            "Up to ${gb(total)} against ${gb(ramMb)} of RAM. During a big build macOS will swap (everything slows down) " +
                "or close a daemon (\"Gradle stopped mid-build\").",
        )) else if (total > ramMb * 85 / 100) findings.add(0, Finding(
            "These limits use almost all of your Mac's memory",
            "Up to ${gb(total)} of ${gb(ramMb)}. That leaves little room for the build's helper processes (lint, R8, tests) " +
                "or a second emulator, so a big build can still run out.",
        ))

        val suggestion = suggest(ramMb, studioHeapMb, emulatorsMb)
        // Lower a limit only when everything together doesn't fit; raise one only after it ran out of memory, and only
        // as far as still fits. A limit that works and fits is left alone, whatever the formula says (seen for real:
        // 0.1.1 told a 48 GB Mac to go from a working 20 GB down to 16 GB, and the build broke).
        val fits = ramMb * 85 / 100
        var after = total
        fun target(nowMb: Long, suggestedMb: Long, failed: OutOfMemory?, copies: Int): Long {
            val room = (fits - after) / copies
            val mb = when {
                total > fits && suggestedMb < nowMb -> suggestedMb
                failed != null && nowMb <= failed.limitMb && room > 0 ->
                    (minOf(maxOf(suggestedMb, nowMb * 3 / 2), nowMb + room) / 1024 * 1024).coerceAtLeast(nowMb)
                else -> nowMb
            }
            after += (mb - nowMb) * copies
            return mb
        }
        fun lastFailure(cause: Cause) = failures.filter { it.cause == cause }.maxByOrNull { it.at }
        val gradleFailed = lastFailure(Cause.GRADLE_HEAP)
        val kotlinFailed = lastFailure(Cause.KOTLIN_DAEMON_MEMORY)
        // An unset Kotlin limit copies Gradle's, so raising Gradle raises both.
        val gradleMb = target(gradleXmx, suggestion.gradleXmxMb, gradleFailed, if (!inProcess && kotlinArgs == null) 2 else 1)
        val kotlinMb = if (inProcess || (kotlinArgs == null && kotlinFailed == null)) kotlinXmx
            else target(kotlinXmx, suggestion.kotlinXmxMb, kotlinFailed, 1)
        val recs = recommend(byKey, gradleXmx, gradleMb, gradleFailed, kotlinXmx, kotlinMb, kotlinFailed, suggestion.metaspaceMb)
        return Advice(settings, budget, total, ramMb, findings, suggestion, recs, Suggestion(gradleMb, kotlinMb, metaspace))
    }

    /** What the team gets without personal settings: the line new Android Studio projects ship with. */
    const val TEAM_MINIMUM = "-Xmx2g -Dfile.encoding=UTF-8"

    private val day = java.time.format.DateTimeFormatter.ofPattern("d MMM").withZone(java.time.ZoneId.systemDefault())
    private fun because(f: OutOfMemory?, what: String) =
        f?.let { "$what ran out of memory at ${gb(it.limitMb)} on ${day.format(it.at)} (${it.project}). " }.orEmpty()

    /**
     * Which file to change, and to what. Memory limits depend on each Mac, so they go in the user's own file; the
     * project's file holds a shared minimum. A user-level line replaces the project's whole line, so lines built here
     * keep the project's other options, and your own value wins where both set the same flag.
     */
    private fun recommend(byKey: Map<String, Setting>, gradleNowMb: Long, gradleMb: Long, gradleFailed: OutOfMemory?,
                          kotlinNowMb: Long, kotlinMb: Long, kotlinFailed: OutOfMemory?, metaspaceMb: Long): List<Recommendation> {
        val out = mutableListOf<Recommendation>()
        val gradle = byKey["org.gradle.jvmargs"]
        if (gradle?.projectValue == null) out += Recommendation(Source.PROJECT, "Add", "org.gradle.jvmargs", TEAM_MINIMUM,
            "Set a working minimum for the team",
            "Anyone who opens the project gets 2 GB instead of 512 MB, so it builds without tuning.",
            "Without it, teammates who have no setting of their own start at Gradle's 512 MB, too little for most Android projects. " +
                "New Android Studio projects ship with this line.")

        val userNames = tokens(gradle?.userValue).map(::flagName).toSet()
        val dropped = if (gradle?.userValue == null) emptyList()
            else tokens(gradle.projectValue).filter { flagName(it) !in userNames && !isMemoryFlag(it) }
        if (gradleMb != gradleNowMb || dropped.isNotEmpty()) {
            // Gradle's built-in 384 MB Metaspace goes with a missing line; a line without a Metaspace limit has none, so leave it.
            val line = jvmLine(gradle?.userValue ?: gradle?.projectValue, gradleMb, metaspaceMb.takeIf { gradle?.value == null }, keepFrom = gradle?.projectValue)
            val why = buildList {
                val yours = gradle?.userValue?.let { Explainer.xmx(it.split(Regex("\\s+"))) }
                val projects = gradle?.projectValue?.let { Explainer.xmx(it.split(Regex("\\s+"))) }
                if (yours != null && projects != null && yours < projects) add("Your line lowers the project's limit (${gb(projects)}) to ${gb(yours)}.")
                if (dropped.isNotEmpty()) add("Your line drops the project's ${dropped.joinToString(" ")}, because it replaces the whole line; this puts them back.")
                if (gradleMb != gradleNowMb) add("This Mac only" + (if (gradle?.projectValue != null && gradle.userValue == null) ", keeping the project's other options." else "."))
            }.joinToString(" ")
            val (title, gain) = when {
                gradleMb > gradleNowMb -> "Give Gradle more room" to because(gradleFailed, "Gradle") +
                    "This raises it as far as fits this Mac. It's a ceiling: Gradle only uses it when it needs to."
                gradleMb < gradleNowMb -> "Lower Gradle's limit to fit this Mac" to
                    "Leaves room for Android Studio and your other apps, so your Mac doesn't slow down or close Gradle mid-build."
                else -> "Fix your Gradle line" to "Keeps the project's options that your own line leaves out."
            }
            out += Recommendation(Source.USER, if (gradle?.userValue == null) "Add" else "Change", "org.gradle.jvmargs", line, title, gain, why)
        }

        val kotlin = byKey["kotlin.daemon.jvmargs"]
        if (kotlinMb != kotlinNowMb) out += Recommendation(Source.USER,
            if (kotlin?.userValue == null) "Add" else "Change", "kotlin.daemon.jvmargs",
            jvmLine(kotlin?.userValue ?: kotlin?.projectValue, kotlinMb, null, keepFrom = null),
            if (kotlinMb > kotlinNowMb) "Give the Kotlin compiler more room" else "Lower the Kotlin compiler's limit",
            if (kotlinMb > kotlinNowMb) because(kotlinFailed, "The Kotlin compiler") + "This raises it as far as fits this Mac."
            else "Frees memory for Gradle and your other apps.",
            if (kotlin?.value == null) "Without it, the Kotlin compiler copies Gradle's limit. This gives it its own."
            else "This Mac only.")
        return out
    }

    private fun tokens(line: String?) = line?.split(Regex("\\s+"))?.filter { it.isNotBlank() }?.toSet().orEmpty()
    private fun isMemoryFlag(t: String) = t.startsWith("-Xmx") || t.startsWith("-XX:MaxMetaspaceSize=")

    /** "-Xms2g" and "-Xms6g" set the same thing, so do "-XX:+UseParallelGC" and "-XX:-UseParallelGC". */
    private fun flagName(t: String) = when {
        t.startsWith("-XX:") -> "XX:" + t.removePrefix("-XX:").trimStart('+', '-').substringBefore('=')
        t.startsWith("-D") -> t.substringBefore('=')
        t.startsWith("-Xm") || t.startsWith("-Xss") -> t.take(4)
        else -> t
    }

    /**
     * [base] with -Xmx set to [xmxMb], plus the options from [keepFrom] it doesn't set itself. [base]'s own Metaspace
     * limit stays; [metaspaceMb] is added only when there is none.
     */
    private fun jvmLine(base: String?, xmxMb: Long, metaspaceMb: Long?, keepFrom: String?): String {
        val own = tokens(base)
        val names = own.map(::flagName).toSet()
        val all = own + tokens(keepFrom).filter { flagName(it) !in names }
        val metaspace = all.firstOrNull { it.startsWith("-XX:MaxMetaspaceSize=") }
            ?: metaspaceMb?.let { "-XX:MaxMetaspaceSize=${it / 1024}g" }
        val xmx = own.lastOrNull { it.startsWith("-Xmx") }?.takeIf { Explainer.xmx(listOf(it)) == xmxMb } // unchanged: keep as written
            ?: if (xmxMb % 1024 == 0L) "-Xmx${xmxMb / 1024}g" else "-Xmx${xmxMb}m"
        return (listOf(xmx) + listOfNotNull(metaspace) + all.filterNot(::isMemoryFlag)).joinToString(" ")
    }

    /**
     * Upper limits that fit next to Studio, the emulator and other apps. A limit is a ceiling, not a reservation.
     * ponytail: split by fixed shares of free RAM; teams on 1000+ module projects should tune from real GC logs.
     */
    fun suggest(ramMb: Long, studioHeapMb: Long, emulatorsMb: Long): Suggestion {
        val free = (ramMb - OTHER_APPS_MB - studioHeapMb - emulatorsMb).coerceAtLeast(0)
        fun wholeGb(mb: Long, min: Long, max: Long) = (mb / 1024 * 1024).coerceIn(min, max)
        return Suggestion(
            gradleXmxMb = wholeGb(free / 2, 2048, Long.MAX_VALUE), // no fixed ceiling: a 940-module app needed 20 GB
            kotlinXmxMb = wholeGb(free / 4, 1024, 8192),
            metaspaceMb = 1024,
        )
    }

    /** What Gradle and Kotlin use when no gradle.properties sets the key: built in, not in any file. */
    fun builtInValue(key: String): String = when (key) {
        "org.gradle.jvmargs" -> "512 MB, Metaspace 384 MB"
        "kotlin.daemon.jvmargs" -> "same as Gradle's"
        "kotlin.compiler.execution.strategy" -> "daemon"
        "org.gradle.workers.max" -> "${Runtime.getRuntime().availableProcessors()} (one per CPU core)"
        else -> "false" // parallel, caching, configuration-cache: off unless turned on
    }

    fun gb(mb: Long) = if (mb >= 1024) (if (mb % 1024 == 0L) "${mb / 1024} GB" else "%.1f GB".format(mb / 1024.0)) else "$mb MB"
}
