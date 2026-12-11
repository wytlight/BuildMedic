package io.github.wytlight.buildmedic.core

import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

enum class Source { USER, PROJECT, DEFAULT }

/**
 * One build setting and where its value comes from. [hiddenProjectValue] is the project's value when the user-level
 * file replaces it: Gradle takes the whole user-level string, so nothing of the project's value survives.
 */
data class Setting(val key: String, val value: String?, val source: Source, val file: Path?, val hiddenProjectValue: String? = null)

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
                user[key] != null -> Setting(key, user[key], Source.USER, userFile, project[key]?.takeIf { it != user[key] })
                project[key] != null -> Setting(key, project[key], Source.PROJECT, projectFile)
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
        if (!inProcess && kotlinArgs == null && gradleXmx >= 2048) findings += Finding(
            "The Kotlin daemon copies Gradle's ${gb(gradleXmx)} limit",
            "kotlin.daemon.jvmargs isn't set, so the Kotlin compiler gets the same limit as Gradle: " +
                "${gb(gradleXmx)} twice. Set it explicitly, usually to about half of Gradle's.",
            "kotlin.daemon.jvmargs",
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

        return Advice(settings, budget, total, ramMb, findings, suggest(ramMb, studioHeapMb, emulatorsMb))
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

    fun gb(mb: Long) = if (mb >= 1024) (if (mb % 1024 == 0L) "${mb / 1024} GB" else "%.1f GB".format(mb / 1024.0)) else "$mb MB"
}
