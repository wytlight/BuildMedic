package io.github.wytlight.buildmedic.core

import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** A running emulator, as adb sees it. Sizes are its own storage (/data), in KB. */
data class RunningEmulator(val serial: String, val name: String, val totalKb: Long, val freeKb: Long)

/**
 * Running emulators' own storage, through adb. Its size can't be grown after the emulator is created (seen for real:
 * Android 14 encrypts it on disk, so neither a bigger setting nor a bigger disk image changes it), but caches can go.
 */
object Emulators {
    fun running(adb: Path): List<RunningEmulator> =
        serials(run(adb, "devices")).mapNotNull { serial ->
            val name = listOf("ro.boot.qemu.avd_name", "ro.kernel.qemu.avd_name")
                .firstNotNullOfOrNull { run(adb, "-s", serial, "shell", "getprop", it).trim().ifEmpty { null } } ?: serial
            val (total, free) = df(run(adb, "-s", serial, "shell", "df", "/data")) ?: return@mapNotNull null
            RunningEmulator(serial, name, total, free)
        }

    /** Android's own "trim caches": deletes app caches until that much is free. Apps, their data and sign-ins stay. */
    fun clearCaches(adb: Path, serial: String): Boolean =
        runCatching { ProcessBuilder(adb.toString(), "-s", serial, "shell", "pm", "trim-caches", "1000G").start().waitFor(120, TimeUnit.SECONDS) }
            .getOrDefault(false)

    /** "emulator-5554" lines of `adb devices` that are ready. */
    fun serials(devices: String): List<String> = devices.lines().map { it.trim().split(Regex("\\s+")) }
        .filter { it.size == 2 && it[0].startsWith("emulator-") && it[1] == "device" }.map { it[0] }

    /** Total and free KB from `df /data`: "/dev/block/dm-39 6082144 1330128 4609804 23% /data/user/0". */
    fun df(out: String): Pair<Long, Long>? = out.lines().lastOrNull { it.isNotBlank() }?.trim()?.split(Regex("\\s+"))
        ?.takeIf { it.size >= 4 }?.let { c -> c[1].toLongOrNull()?.let { t -> c[3].toLongOrNull()?.let { t to it } } }

    private fun run(adb: Path, vararg args: String): String = runCatching {
        val p = ProcessBuilder(listOf(adb.toString()) + args).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (p.waitFor(10, TimeUnit.SECONDS)) out else ""
    }.getOrDefault("")
}
