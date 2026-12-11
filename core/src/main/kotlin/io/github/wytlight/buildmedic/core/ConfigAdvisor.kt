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

data class Advice(
    val settings: List<Setting>,
    val budget: List<MemoryLine>,
    val totalMb: Long,
    val ramMb: Long,
    val findings: List<Finding>,
    val suggestion: Suggestion,
    val recommendations: List<Recommendation> = emptyList(),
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

    private fun read(file: Path): Map<String, String> {
        if (!Files.isRegularFile(file)) return emptyMap()
        val all = Properties().apply { Files.newBufferedReader(file).use(::load) }
        return KEYS.mapNotNull { k -> all.getProperty(k)?.trim()?.let { k to it } }.toMap()
    }

    fun advise(settings: List<Setting>, ramMb: Long, studioHeapMb: Long, emulatorsMb: Long): Advice {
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
        // Kotlin copying Gradle's limit is covered by the kotlin.daemon.jvmargs recommendation, not repeated as a finding.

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
        return Advice(settings, budget, total, ramMb, findings, suggestion, recommend(byKey, suggestion, inProcess, gradleXmx, kotlinXmx))
    }

    /** What the team gets without personal settings: the line new Android Studio projects ship with. */
    const val TEAM_MINIMUM = "-Xmx2g -Dfile.encoding=UTF-8"

    /**
     * Which file to change, and to what. Memory limits depend on each Mac, so they go in the user's own file; the
     * project's file holds a shared minimum. A user-level line replaces the project's whole line, so lines built here
     * keep the project's other options.
     */
    fun recommend(byKey: Map<String, Setting>, s: Suggestion, kotlinInProcess: Boolean,
                  gradleNowMb: Long, kotlinNowMb: Long): List<Recommendation> {
        val out = mutableListOf<Recommendation>()
        val gradle = byKey["org.gradle.jvmargs"]
        if (gradle?.projectValue == null) out += Recommendation(Source.PROJECT, "Add", "org.gradle.jvmargs", TEAM_MINIMUM,
            "Set a working minimum for the team",
            "Anyone who opens the project gets 2 GB instead of 512 MB, so it builds without tuning.",
            "Without it, teammates who have no setting of their own start at Gradle's 512 MB, too little for most Android projects. " +
                "New Android Studio projects ship with this line.")

        val gradleTarget = jvmLine(gradle?.userValue ?: gradle?.projectValue, s.gradleXmxMb, s.metaspaceMb, keepFrom = gradle?.projectValue)
        val gradleNow = gradle?.value
        if (tokens(gradleNow) != tokens(gradleTarget)) {
            val dropped = tokens(gradle?.projectValue) - tokens(gradle?.userValue) - memoryFlags(gradle?.projectValue)
            val why = buildList {
                val yours = gradle?.userValue?.let { Explainer.xmx(it.split(Regex("\\s+"))) }
                val projects = gradle?.projectValue?.let { Explainer.xmx(it.split(Regex("\\s+"))) }
                if (yours != null && projects != null && yours < projects) add("Your line lowers the project's limit (${gb(projects)}) to ${gb(yours)}.")
                if (gradle?.userValue != null && dropped.isNotEmpty()) add("Your line drops the project's ${dropped.joinToString(" ")}, because it replaces the whole line; this puts them back.")
                add("Uses the limit that fits this Mac, on this Mac only" + (if (gradle?.projectValue != null && gradle.userValue == null) ", and keeps the project's other options." else "."))
            }.joinToString(" ")
            val (title, gain) = when {
                s.gradleXmxMb > gradleNowMb -> "Give Gradle more room" to
                    "Big builds are less likely to run out of memory. It's a ceiling: Gradle only uses it when it needs to."
                s.gradleXmxMb < gradleNowMb -> "Lower Gradle's limit to fit this Mac" to
                    "Leaves room for Android Studio and your other apps, so your Mac doesn't slow down or close Gradle mid-build."
                else -> "Fix your Gradle line" to "Keeps the project's options that your own line leaves out."
            }
            out += Recommendation(Source.USER, if (gradle?.userValue == null) "Add" else "Change", "org.gradle.jvmargs", gradleTarget, title, gain, why)
        }

        val kotlin = byKey["kotlin.daemon.jvmargs"]
        val kotlinTarget = jvmLine(kotlin?.userValue ?: kotlin?.projectValue, s.kotlinXmxMb, null, keepFrom = null)
        if (!kotlinInProcess && tokens(kotlin?.value) != tokens(kotlinTarget)) out += Recommendation(Source.USER,
            if (kotlin?.userValue == null) "Add" else "Change", "kotlin.daemon.jvmargs", kotlinTarget,
            if (s.kotlinXmxMb >= kotlinNowMb) "Give the Kotlin compiler more room" else "Lower the Kotlin compiler's limit",
            if (s.kotlinXmxMb >= kotlinNowMb) "Kotlin code compiles without running out of memory, even in big modules."
            else "Frees memory for Gradle and your other apps.",
            if (kotlin?.value == null) "Without it, the Kotlin compiler copies Gradle's limit. This gives it its own, sized for this Mac."
            else "Uses the Kotlin compiler limit that fits this Mac, on this Mac only.")
        return out
    }

    private fun tokens(line: String?) = line?.split(Regex("\\s+"))?.filter { it.isNotBlank() }?.toSet().orEmpty()
    private fun isMemoryFlag(t: String) = t.startsWith("-Xmx") || t.startsWith("-XX:MaxMetaspaceSize=")
    private fun memoryFlags(line: String?) = tokens(line).filter(::isMemoryFlag).toSet()

    /** [base] with its memory flags replaced, plus any options from [keepFrom] it lacks. */
    private fun jvmLine(base: String?, xmxMb: Long, metaspaceMb: Long?, keepFrom: String?): String {
        val rest = (tokens(base) + tokens(keepFrom)).filterNot(::isMemoryFlag)
        return (listOf("-Xmx${xmxMb / 1024}g") + listOfNotNull(metaspaceMb?.let { "-XX:MaxMetaspaceSize=${it / 1024}g" }) + rest).joinToString(" ")
    }

    /**
     * Upper limits that fit next to Studio, the emulator and other apps. A limit is a ceiling, not a reservation.
     * ponytail: split by fixed shares of free RAM; teams on 1000+ module projects should tune from real GC logs.
     */
    fun suggest(ramMb: Long, studioHeapMb: Long, emulatorsMb: Long): Suggestion {
        val free = (ramMb - OTHER_APPS_MB - studioHeapMb - emulatorsMb).coerceAtLeast(0)
        fun wholeGb(mb: Long, min: Long, max: Long) = (mb / 1024 * 1024).coerceIn(min, max)
        return Suggestion(
            gradleXmxMb = wholeGb(free / 2, 2048, 16384),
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
