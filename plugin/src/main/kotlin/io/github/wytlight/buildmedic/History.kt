package io.github.wytlight.buildmedic

import com.intellij.ide.util.PropertiesComponent
import io.github.wytlight.buildmedic.core.ConfigAdvisor
import io.github.wytlight.buildmedic.core.DaemonLogs
import io.github.wytlight.buildmedic.core.GradleProperties
import io.github.wytlight.buildmedic.core.GradleRun
import io.github.wytlight.buildmedic.core.GradleRuns
import io.github.wytlight.buildmedic.core.SettingsHistory
import io.github.wytlight.buildmedic.core.SettingsSnapshot
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** Dated copies of your own gradle.properties' build settings, app-wide. Only [ConfigAdvisor.KEYS]: never passwords. */
object PersonalSettings {
    private const val KEY = "buildmedic.personalSettings"
    @Volatile private var seen: Long? = null

    fun all(): List<SettingsSnapshot> = SettingsHistory.decode(PropertiesComponent.getInstance().getValue(KEY))

    /** Keeps a copy if the file changed since last time. Cheap enough to call every few seconds. */
    @Synchronized fun record() {
        val file = GradleProperties.userFile()
        val modified = runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrDefault(0L)
        if (modified == seen) return
        seen = modified
        val history = all()
        val next = SettingsHistory.add(history, SettingsSnapshot(Instant.now(), ConfigAdvisor.userValues()))
        if (next !== history) PropertiesComponent.getInstance().setValue(KEY, SettingsHistory.encode(next))
    }
}

/** [GradleRuns] for the daemon logs on this Mac, newest first. Each log is read once per size it reaches: they get big. */
object RecentRuns {
    private val cache = ConcurrentHashMap<Path, Pair<Long, GradleRun?>>()

    fun read(max: Int = 10): List<GradleRun> {
        val logs = DaemonLogs.all()
        cache.keys.retainAll(logs.toSet())
        return logs.sortedByDescending { runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0L) }
            .asSequence()
            .mapNotNull { log ->
                val size = runCatching { Files.size(log) }.getOrDefault(-1L)
                cache[log]?.takeIf { it.first == size }?.second
                    ?: GradleRuns.read(log) { pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) }
                        .also { cache[log] = size to it }
            }
            .filter { it.projects.isNotEmpty() }
            .take(max).toList()
    }
}
