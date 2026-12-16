package io.github.wytlight.buildmedic

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.wytlight.buildmedic.core.DaemonLogFollower
import io.github.wytlight.buildmedic.core.DaemonLogs
import io.github.wytlight.buildmedic.core.LoggedFailure
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private val LOG = Logger.getInstance("BuildMedic")

/**
 * While Studio is open, follows Gradle's daemon logs so a build that fails outside Studio (the Terminal, an agent)
 * gets the same pop-up. Seen for real: every failure on a 940-module app came from the Terminal, and Studio saw none.
 * Studio's own builds land in the same logs; those are left to [MedicIssueChecker]. Also keeps [PersonalSettings] current.
 */
@Service(Service.Level.APP)
class OutsideBuilds : Disposable {
    private val followers = HashMap<Path, DaemonLogFollower>()
    private var started = false
    private val studio = ConcurrentHashMap<Path, Instant>()
    private val scheduler = AppExecutorUtil.getAppScheduledExecutorService()
    private val task = scheduler.scheduleWithFixedDelay(::poll, 2, 3, TimeUnit.SECONDS)

    /** Studio is showing this project's failure itself. */
    fun handledByStudio(projectDir: Path) { studio[projectDir] = Instant.now() }

    @Synchronized private fun poll() {
        runCatching { PersonalSettings.record() }.onFailure { LOG.warn("BuildMedic couldn't keep a copy of your settings", it) }
        runCatching {
            val logs = DaemonLogs.all()
            // Logs already there when Studio opened are followed from their end: their old failures are history.
            logs.forEach { followers.getOrPut(it) { DaemonLogFollower(it, startAtEnd = !started) } }
            started = true
            followers.keys.retainAll(logs.toSet())
            followers.forEach { (log, follower) ->
                follower.poll(alive(log)).forEach { failure ->
                    // Give Studio's own checker time to claim a build Studio ran.
                    scheduler.schedule({ report(failure) }, 10, TimeUnit.SECONDS)
                }
            }
        }.onFailure { LOG.warn("BuildMedic couldn't read Gradle's logs", it) }
    }

    private fun report(failure: LoggedFailure) = runCatching {
        val dir = Path.of(failure.projectDir)
        val since = Instant.now() - Duration.ofMinutes(2)
        if (studio.any { (p, at) -> at > since && (dir.startsWith(p) || p.startsWith(dir)) }) return@runCatching
        val diagnoses = diagnose(failure.text, failure.jvmOpts, dir)
        LOG.info("BuildMedic: ${diagnoses.map { it.cause }} for a build outside Studio in $dir:\n${failure.text.take(4000)}")
        if (diagnoses.isNotEmpty()) notifyFailure(diagnoses, dir, retry = null)
    }.onFailure { LOG.warn("BuildMedic couldn't explain a build outside Studio", it) }

    /** Gradle names each log after its daemon's process id. */
    private fun alive(log: Path) = log.fileName.toString().removePrefix("daemon-").removeSuffix(".out.log").toLongOrNull()
        ?.let { ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false) } ?: true

    override fun dispose() { task.cancel(false) }
}

/** Starts [OutsideBuilds] with the first project. */
class OutsideBuildsStarter : ProjectActivity {
    override suspend fun execute(project: Project) { if (SystemInfo.isMac) service<OutsideBuilds>() }
}
