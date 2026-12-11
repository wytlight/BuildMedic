package io.github.wytlight.buildmedic.core

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/** Rebuildable things are deleted for good; things holding the user's own data go to the Trash. */
enum class Disposal { DELETE, TRASH }

data class CleanupItem(
    val category: String,
    val title: String,
    val paths: List<Path>,
    val sizeKb: Long,
    val lastUsed: Instant?,
    val why: String,
    /** What the user loses or pays later. Shown before anything is removed. */
    val cost: String,
    val disposal: Disposal,
    val recommended: Boolean,
)

/** What the scan needs to know about this Mac. [studioApp] is the running Android Studio, never offered for removal. */
data class ScanEnv(
    val home: Path,
    val projectDir: Path?,
    val studioApp: Path?,
    val runningPids: Set<Long>,
    val applicationsDirs: List<Path> = listOf(Path.of("/Applications"), home.resolve("Applications")),
)

data class CleanResult(val deletedKb: Long, val trashedKb: Long, val failed: List<Path>)

object DiskCleanup {

    /** [progress] gets a plain-words name of each step as it starts, for the UI. */
    fun scan(env: ScanEnv, progress: (String) -> Unit = {}): List<CleanupItem> {
        val steps = listOf<Pair<String, (ScanEnv) -> List<CleanupItem>>>(
            "old Android Studio folders" to ::oldStudioFolders,
            "old Android Studio apps" to ::oldStudioApps,
            "heap dumps and crash files" to ::crashFiles,
            "Gradle daemon logs" to ::daemonLogs,
        )
        return steps.withIndex().flatMap { (i, step) ->
            progress("Measuring ${step.first} (${i + 1} of ${steps.size})…")
            step.second(env)
        }.filter { it.sizeKb > 0 }
    }

    /** Text of a small metadata file. Latin-1 never fails, so binary plists and odd bytes can't stop a scan. */
    private fun readLoosely(file: Path): String =
        runCatching { String(Files.readAllBytes(file), Charsets.ISO_8859_1) }.getOrDefault("")

    // --- Old Android Studio versions: ~/Library/{Application Support,Caches,Logs}/Google/AndroidStudio<version>

    private fun googleDirs(home: Path) = listOf(
        home.resolve("Library/Application Support/Google"),
        home.resolve("Library/Caches/Google"),
        home.resolve("Library/Logs/Google"),
    )

    private fun oldStudioFolders(env: ScanEnv): List<CleanupItem> {
        val current = env.studioApp?.let(::studioDataDirName) ?: return emptyList() // unknown current version: offer nothing
        val currentChannel = channel(current)
        val currentVersion = version(current)
        val byName = googleDirs(env.home).flatMap { root -> children(root).filter { it.name.startsWith("AndroidStudio") } }
            .filter { it.name != current }
            .groupBy { it.name }
        return byName.flatMap { (name, dirs) ->
            val older = channel(name) == currentChannel && compareVersions(version(name), currentVersion) < 0
            val why = if (older) "Left behind by an older Android Studio ($name); you now run $current."
            else "From another Android Studio install ($name), such as a Preview. Remove only if you no longer use it."
            val (settings, rebuildable) = dirs.partition { it.startsWith(env.home.resolve("Library/Application Support")) }
            listOfNotNull(
                rebuildable.takeIf { it.isNotEmpty() }?.let {
                    item("Old Android Studio versions", "$name caches and logs", it, why,
                        "Nothing for the version you use.", Disposal.DELETE, older)
                },
                settings.takeIf { it.isNotEmpty() }?.let {
                    item("Old Android Studio versions", "$name settings and plugins", it, why,
                        "That version's settings; yours were copied when you upgraded. Goes to the Trash.", Disposal.TRASH, older)
                },
            )
        }
    }

    /** "AndroidStudio2026.1.4" for an installed Studio app, from its product-info.json. */
    fun studioDataDirName(app: Path): String? {
        val info = app.resolve("Contents/Resources/product-info.json")
        if (!info.exists()) return null
        return Regex("\"dataDirectoryName\"\\s*:\\s*\"([^\"]+)\"").find(readLoosely(info))?.groupValues?.get(1)
    }

    private fun channel(dirName: String) = dirName.removePrefix("AndroidStudio").takeWhile { !it.isDigit() } // "" or "Preview"
    private fun version(dirName: String) = dirName.removePrefix("AndroidStudio").dropWhile { !it.isDigit() }

    fun compareVersions(a: String, b: String): Int {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 }).let { if (it != 0) return it }
        return 0
    }

    // --- Old Android Studio apps in /Applications and ~/Applications

    private fun oldStudioApps(env: ScanEnv): List<CleanupItem> = env.applicationsDirs.flatMap(::children)
        .filter { it.name.endsWith(".app") && it != env.studioApp && isStudioApp(it) }
        .map { app ->
            item("Old Android Studio apps", app.name, listOf(app),
                "Another Android Studio app (${studioDataDirName(app) ?: "unknown version"}); you are running " +
                    "${env.studioApp?.name ?: "a different one"}. Remove only if you no longer use it.",
                "The app itself. Goes to the Trash.", Disposal.TRASH, recommended = false)
        }

    private fun isStudioApp(app: Path) = app.resolve("Contents/Info.plist").let { plist ->
        // Binary plists (common in /Applications) keep the id as plain ASCII too, so a byte search works for both.
        plist.exists() && readLoosely(plist).contains("com.google.android.studio")
    }

    // --- Heap dumps and JVM crash files: written to the working folder on every out-of-memory crash

    private val crashFile = Regex("(java_pid\\d+\\.hprof|hs_err_pid\\d+\\.log|replay_pid\\d+\\.log)")

    private fun crashFiles(env: ScanEnv): List<CleanupItem> {
        val dirs = listOfNotNull(env.home, env.projectDir) + (env.projectDir?.let(::children)?.filter { it.isDirectory() } ?: emptyList())
        val files = dirs.flatMap(::children).filter { crashFile.matches(it.name) }.distinct()
        if (files.isEmpty()) return emptyList()
        return listOf(item("Heap dumps and crash files", "${files.size} file(s)", files,
            "Java writes a memory snapshot or crash report each time a daemon runs out of memory or crashes. Only useful for deep debugging.",
            "Nothing for building.", Disposal.DELETE, recommended = true))
    }

    // --- Gradle daemon logs: ~/.gradle/daemon/<version>/daemon-<pid>.out.log

    private fun daemonLogs(env: ScanEnv): List<CleanupItem> {
        val logs = children(env.home.resolve(".gradle/daemon")).flatMap(::children)
            .filter { it.name.startsWith("daemon-") && it.name.endsWith(".out.log") }
        val pid = { p: Path -> p.name.removePrefix("daemon-").removeSuffix(".out.log").toLongOrNull() }
        // A running daemon still has its log open: deleting it frees nothing until the daemon stops, so leave those.
        val stopped = logs.filter { pid(it) !in env.runningPids }
        if (stopped.isEmpty()) return emptyList()
        return listOf(item("Old daemon logs", "Logs of ${stopped.size} stopped ${if (stopped.size == 1) "daemon" else "daemons"}", stopped,
            "Gradle keeps a log per daemon. A long-running daemon's log can reach hundreds of MB.",
            "Nothing for building.", Disposal.DELETE, recommended = true))
    }

    // --- Helpers

    private fun item(category: String, title: String, paths: List<Path>, why: String, cost: String, disposal: Disposal, recommended: Boolean) =
        CleanupItem(category, title, paths, sizeKb(paths), lastUsed(paths), why, cost, disposal, recommended)

    private fun children(dir: Path): List<Path> =
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) runCatching { dir.listDirectoryEntries() }.getOrDefault(emptyList()) else emptyList()

    /** Space on disk, as `du` counts it: emulator images are sparse, so file lengths would overstate them. */
    fun sizeKb(paths: List<Path>): Long {
        if (paths.isEmpty()) return 0
        val p = ProcessBuilder(listOf("du", "-sk") + paths.map { it.toString() }).redirectErrorStream(false).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(5, TimeUnit.MINUTES)
        return out.lines().sumOf { it.substringBefore('\t').trim().toLongOrNull() ?: 0 }
    }

    private fun lastUsed(paths: List<Path>): Instant? =
        paths.mapNotNull { runCatching { Files.getLastModifiedTime(it, LinkOption.NOFOLLOW_LINKS).toInstant() }.getOrNull() }.maxOrNull()

    // --- Cleaning

    /**
     * Removes the items: [Disposal.DELETE] for good, [Disposal.TRASH] via [trash]. Refuses any path [isSafe] rejects,
     * and never follows symbolic links, so nothing outside the scanned folders can be touched.
     */
    fun clean(items: List<CleanupItem>, env: ScanEnv, trash: (File) -> Boolean): CleanResult {
        var deleted = 0L
        var trashed = 0L
        val failed = mutableListOf<Path>()
        for (item in items) for (path in item.paths) {
            val kb = sizeKb(listOf(path))
            val ok = isSafe(path, env) && when (item.disposal) {
                Disposal.DELETE -> deleteTree(path)
                Disposal.TRASH -> runCatching { trash(path.toFile()) }.getOrDefault(false)
            }
            when {
                !ok -> failed.add(path)
                item.disposal == Disposal.DELETE -> deleted += kb
                else -> trashed += kb
            }
        }
        return CleanResult(deleted, trashed, failed)
    }

    /** Only inside the folders the scan looks at, never the folder itself, never a link, never the running Studio. */
    fun isSafe(path: Path, env: ScanEnv): Boolean {
        val p = path.normalize()
        if (!p.isAbsolute || Files.isSymbolicLink(p) || p == env.studioApp) return false
        val roots = googleDirs(env.home) + env.applicationsDirs + listOfNotNull(env.home.resolve(".gradle/daemon"))
        val inRoot = roots.any { p.startsWith(it) && p != it }
        // Crash files may sit in the home or project folder: allow those by name only.
        val crash = crashFile.matches(p.name) && (p.parent == env.home || env.projectDir?.let { p.startsWith(it) } == true)
        return inRoot || crash
    }

    private fun deleteTree(root: Path): Boolean = try {
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() { // does not follow links
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file); return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir); return FileVisitResult.CONTINUE
            }
        })
        true
    } catch (_: IOException) {
        false
    }
}
