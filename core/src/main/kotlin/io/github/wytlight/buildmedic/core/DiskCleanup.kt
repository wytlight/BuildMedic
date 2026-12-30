package io.github.wytlight.buildmedic.core

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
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
    /** Gradle's own folders: running daemons must be stopped before these go, or their next build breaks. */
    val stopsDaemons: Boolean = false,
    /** Projects on this Mac that use it, for a Gradle version. */
    val usedBy: List<Path> = emptyList(),
    /** Rows about the same thing (one emulator) share it, to be shown together in the order the scan gives them. */
    val group: String? = null,
    /** Removed by running this instead of deleting [paths] (which give its size): for things a tool keeps track of. */
    val run: List<String>? = null,
)

/** What the scan needs to know about this Mac. [studioApp] is the running Android Studio, never offered for removal. */
data class ScanEnv(
    val home: Path,
    val projectDir: Path?,
    val studioApp: Path?,
    val runningPids: Set<Long>,
    /** Names of running emulators, as `-avd <name>` gives them. Never offered for removal. */
    val runningAvds: Set<String> = emptySet(),
    val applicationsDirs: List<Path> = listOf(Path.of("/Applications"), home.resolve("Applications")),
    /** Project folders on this Mac, to tell which Gradle versions are in use. Called only when Gradle's folders are measured. */
    val knownProjects: () -> List<Path> = { emptyList() },
    /** The Xcode app `xcode-select` points at, if any. Never offered for removal. */
    val selectedXcode: Path? = null,
    /** What `xcrun simctl list devices unavailable` prints. Called only when Xcode keeps simulators here. */
    val unavailableSimulators: () -> String = { "" },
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
            "Gradle versions and downloads" to ::gradleCaches,
            "build folders" to ::buildFolders,
            "emulators" to ::emulators,
            "Xcode" to ::xcode,
        )
        return steps.withIndex().flatMap { (i, step) ->
            progress("Measuring ${step.first} (${i + 1} of ${steps.size})…")
            step.second(env)
        }.filter { it.sizeKb > 0 }
    }

    /**
     * The biggest folders in ~/Library where developer tools keep things, biggest first, for a look only: nothing here
     * is offered for removal. Other apps' containers, Mail, Messages and the like are left out, and so is Contacts'
     * folder, so measuring never brings up a macOS permission prompt.
     */
    fun biggestLibraryFolders(home: Path, top: Int = 10, minKb: Long = 1L shl 20): List<Pair<Path, Long>> {
        val roots = listOf("Developer", "Caches", "Application Support", "Android", "Logs")
            .map { home.resolve("Library").resolve(it) }.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
        if (roots.isEmpty()) return emptyList()
        // -d 1: each root's own folders; -I: never step into Contacts' data.
        val cmd = listOf("du", "-k", "-d", "1", "-I", "AddressBook", "-I", "CallHistoryDB") + roots.map { it.toString() }
        val p = ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(5, TimeUnit.MINUTES)
        return out.lines().mapNotNull { line ->
            val kb = line.substringBefore('\t').trim().toLongOrNull() ?: return@mapNotNull null
            Path.of(line.substringAfter('\t')) to kb
        }.filter { (path, kb) -> path !in roots && kb >= minKb }.sortedByDescending { it.second }.take(top)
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
                        "That version's settings; yours were copied when you upgraded.", Disposal.TRASH, older)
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
                "The app itself.", Disposal.TRASH, recommended = false)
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
        // Not ticked: they're the record behind "Earlier Gradle runs" and where the real error of a silent failure is.
        return listOf(item("Old daemon logs", "Logs of ${stopped.size} stopped ${if (stopped.size == 1) "daemon" else "daemons"}", stopped,
            "Gradle writes a log for each daemon, the background process that runs builds. A long-running daemon's log can " +
                "reach hundreds of MB. BuildMedic reads them for Earlier Gradle runs in Memory settings, and to find the real " +
                "error when a build fails without one.",
            "That record of earlier builds and the settings they ran with. Nothing for building.", Disposal.DELETE, recommended = false))
    }

    // --- Gradle: per-version caches and downloads, and the caches every version shares

    private val unusedFor = Duration.ofDays(14)

    private fun gradleCaches(env: ScanEnv): List<CleanupItem> {
        val gradle = env.home.resolve(".gradle")
        val caches = children(gradle.resolve("caches"))
        val dists = children(gradle.resolve("wrapper/dists"))
        // daemon/<version> is left out: it holds the logs [daemonLogs] already offers.
        val versions = (caches.map { it.name } + dists.map { distVersion(it.name) })
            .filter { it.isNotEmpty() && it.first().isDigit() }.distinct()
        val projects = if (versions.isEmpty()) emptyMap()
            else (env.knownProjects() + listOfNotNull(env.projectDir)).map { it.normalize() }.distinct()
                .mapNotNull { p -> wrapperVersion(p)?.let { it to p } }.groupBy({ it.first }, { it.second })
        val perVersion = versions.map { v ->
            val paths = caches.filter { it.name == v } + dists.filter { distVersion(it.name) == v }
            val used = lastUsed(paths)
            val usedBy = projects[v].orEmpty().sortedBy { it.name.lowercase() }
            val stale = used != null && used < Instant.now().minus(unusedFor)
            val what = "Gradle $v: its download (wrapper/dists) and its own caches (caches/$v)."
            CleanupItem("Gradle versions", "Gradle $v", paths, sizeKb(paths), used,
                if (usedBy.isNotEmpty()) "$what ${if (usedBy.size == 1) "1 project on this Mac uses it." else "${usedBy.size} projects on this Mac use it."}"
                else "$what No project BuildMedic knows of uses it (it checks Android Studio's recent projects and the " +
                    "projects Gradle's logs show being built). Gradle deletes these itself after 30 days without use.",
                if (usedBy.size == 1) "That project downloads Gradle $v again (around 150 MB) and its next build is slow. " +
                    "Android Studio shows red code until it syncs again."
                else if (usedBy.isNotEmpty()) "Those projects download Gradle $v again (around 150 MB) and their next build is slow. " +
                    "Android Studio shows red code until they sync again."
                else "If a project still uses Gradle $v, it downloads it again and builds slowly once.",
                Disposal.DELETE, recommended = usedBy.isEmpty() && stale, stopsDaemons = true, usedBy = usedBy)
        }
        val downloads = caches.filter { Regex("modules-\\d+").matches(it.name) }
        val rebuilt = caches.filter { Regex("(jars|build-cache|transforms)-\\d+").matches(it.name) }
        return perVersion + listOfNotNull(
            downloads.takeIf { it.isNotEmpty() }?.let {
                item("Shared Gradle caches", "Downloaded libraries", it, "Every library any project has downloaded, shared by all Gradle versions.",
                    "Every project downloads its libraries again on its next build: slow, and needs internet. Studio shows red code until you sync.",
                    Disposal.DELETE, recommended = false, stopsDaemons = true)
            },
            rebuilt.takeIf { it.isNotEmpty() }?.let {
                item("Shared Gradle caches", "Build cache and generated jars", it, "Results Gradle can reuse between builds; it trims old ones itself.",
                    "The next build of each project does more work.", Disposal.DELETE, recommended = false, stopsDaemons = true)
            },
        )
    }

    /**
     * Project folders in Android Studio's recent projects list (`options/recentProjects.xml`, which writes the home
     * folder as `$USER_HOME$`), that still exist.
     */
    fun recentProjects(recentProjectsXml: Path, home: Path): List<Path> =
        Regex("<entry key=\"([^\"]+)\"").findAll(readLoosely(recentProjectsXml))
            .map { Path.of(it.groupValues[1].replace("\$USER_HOME\$", home.toString())) }
            .filter { it.isDirectory() }.distinct().toList()

    /** "8.13" from the project's gradle/wrapper/gradle-wrapper.properties. */
    fun wrapperVersion(projectDir: Path): String? =
        Regex("gradle-(.+?)-(bin|all)\\.zip").find(readLoosely(projectDir.resolve("gradle/wrapper/gradle-wrapper.properties")))?.groupValues?.get(1)

    private fun distVersion(dirName: String) = Regex("gradle-(.+?)-(bin|all)").matchEntire(dirName)?.groupValues?.get(1).orEmpty()

    // --- Build folders in the open project

    private fun buildFolders(env: ScanEnv): List<CleanupItem> {
        val root = env.projectDir?.takeIf { it.isDirectory() } ?: return emptyList()
        val found = mutableListOf<Path>()
        // ponytail: 5 levels deep covers normal module layouts; deeper nesting isn't searched.
        Files.walkFileTree(root, emptySet(), 5, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult = when {
                dir == root -> FileVisitResult.CONTINUE
                dir.name == "build" -> { found.add(dir); FileVisitResult.SKIP_SUBTREE }
                dir.name.startsWith(".") || dir.name == "node_modules" -> FileVisitResult.SKIP_SUBTREE
                else -> FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
        })
        val gradleFiles = listOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")
        val modules = found.filter { b -> gradleFiles.any { b.parent.resolve(it).exists() } }
        // A module folder holding nothing but build output: its source is on another branch.
        val leftovers = found.filter { b -> children(b.parent).all { it == b || it.name == ".DS_Store" || it.name == ".gradle" } }
        return listOfNotNull(
            leftovers.takeIf { it.isNotEmpty() }?.let {
                item("Build folders", "${it.size} leftover module ${if (it.size == 1) "folder" else "folders"} (${it.joinToString { b -> b.parent.name }})", it,
                    "These folders hold only build output; their source isn't on this branch, so they're left from another branch.",
                    "If you switch back to that branch, those modules build from scratch.", Disposal.DELETE, recommended = true)
            },
            modules.takeIf { it.isNotEmpty() }?.let {
                item("Build folders", "This project's build output (${it.size} ${if (it.size == 1) "module" else "modules"})", it,
                    "Everything the last builds produced. It comes back on the next build.",
                    "The next build is a full rebuild.", Disposal.DELETE, recommended = false)
            },
        )
    }

    // --- Emulators: ~/.android/avd/<name>.ini points at the emulator's folder

    // ponytail: ANDROID_AVD_HOME / ANDROID_USER_HOME aren't honoured; add when someone moves their emulators.
    private fun avdRoot(home: Path) = home.resolve(".android/avd")

    /** What Android Studio's Wipe Data keeps in an emulator's folder (its AvdManager.isFoundationalAvdFile); the rest goes. */
    private val WIPE_KEEPS = setOf("config.ini", "sdcard.img", "user-settings.ini", "boot.prop", "environments", "environment.ini", "userdata.img")

    /** The emulator folder an `<name>.ini` points at, if it's inside the emulators folder. */
    private fun avdFolder(ini: Path, home: Path): Path? {
        val text = readLoosely(ini)
        val abs = Regex("(?m)^path=(.+)$").find(text)?.groupValues?.get(1)?.trim()?.let(Path::of)
        val rel = Regex("(?m)^path.rel=(.+)$").find(text)?.groupValues?.get(1)?.trim()?.let { home.resolve(".android").resolve(it) }
        return listOfNotNull(abs, rel).map { it.normalize() }.firstOrNull { it.startsWith(avdRoot(home)) && it.isDirectory() }
    }

    /** Every emulator that is not running, its rows together (shared [CleanupItem.group]), then leftover folders. */
    fun emulators(env: ScanEnv): List<CleanupItem> {
        val root = avdRoot(env.home)
        val entries = children(root)
        val inis = entries.filter { it.name.endsWith(".ini") && Files.isRegularFile(it) }.associateWith { avdFolder(it, env.home) }
        val listed = inis.flatMap { (ini, dir) ->
            val name = ini.name.removeSuffix(".ini")
            if (dir == null || name in env.runningAvds) return@flatMap emptyList()
            val title = displayName(dir) ?: name
            val wipe = children(dir).filter { it.name !in WIPE_KEEPS && !Files.isSymbolicLink(it) }
            // default_boot is the quick-start state the emulator saves on closing; any other folder is one saved by name.
            val (quick, named) = children(dir.resolve("snapshots")).filter { it.isDirectory() }.partition { it.name == "default_boot" }
            listOfNotNull(
                quick.takeIf { it.isNotEmpty() }?.let {
                    item("Emulators", "$title: quick-start snapshot", it,
                        "The state the emulator saves when you close it, so the next start resumes where you left off. It keeps " +
                            "your Google sign-in, apps and data: those aren't in the snapshot.",
                        "One full start (slower) the next time; the emulator saves a new snapshot when you close it.",
                        Disposal.DELETE, recommended = true)
                },
                named.takeIf { it.isNotEmpty() }?.let {
                    item("Emulators", "$title: ${it.size} saved ${if (it.size == 1) "snapshot" else "snapshots"} (${it.joinToString { s -> s.name }})", it,
                        "Snapshots saved by name, in the emulator's Extended controls. Your sign-in, apps and data aren't in them.",
                        "The states you saved, to go back to.", Disposal.TRASH, recommended = false)
                },
                wipe.takeIf { it.isNotEmpty() }?.let {
                    item("Emulators", "$title: wipe data", it,
                        "Signs the emulator out of Google and removes its installed apps, their data and its snapshots: the " +
                            "same as Device Manager's Wipe Data. The emulator stays in Device Manager and starts like a new phone. " +
                            "If its own storage is full, try Clear app caches while it runs first.",
                        "The Google sign-in, the apps on this emulator and their data.", Disposal.TRASH, recommended = false)
                },
                item("Emulators", title, listOf(dir, ini),
                    "An emulator in Device Manager: the whole device, with its apps, their data and its snapshots.",
                    "This emulator. To use it again, create a new one in Device Manager. Internal storage can't be changed " +
                        "after creating it, so choose plenty: it only takes Mac disk as it fills.", Disposal.TRASH, recommended = false),
            ).map { it.copy(group = dir.toString()) } // gentlest first: snapshot, saved snapshots, wipe, the whole emulator
        }
        val known = inis.values.filterNotNull().toSet()
        val orphans = entries.filter { it.isDirectory() && it !in known && !Files.isSymbolicLink(it) }.map { dir ->
            item("Emulators", "${dir.name} (not in Device Manager)", listOf(dir),
                "Device Manager doesn't list this folder, so it's left over or a manual backup.",
                "Whatever this copy holds.", Disposal.TRASH, recommended = false)
        }
        return listed + orphans
    }

    // --- Xcode: ~/Library/Developer/{Xcode,CoreSimulator} and other Xcode apps. Nothing found without Xcode.

    private fun xcodeDir(home: Path) = home.resolve("Library/Developer/Xcode")
    private fun simulatorsDir(home: Path) = home.resolve("Library/Developer/CoreSimulator/Devices")
    private fun deviceSupportDirs(home: Path) = children(xcodeDir(home)).filter { it.name.endsWith(" DeviceSupport") && it.isDirectory() }

    private fun xcode(env: ScanEnv): List<CleanupItem> {
        val derived = children(xcodeDir(env.home).resolve("DerivedData")).filter { it.isDirectory() && !Files.isSymbolicLink(it) }
        // Xcode notes each project's folder in info.plist; command-line builds and shared caches have none, so they stay.
        val (gone, rest) = derived.partition { d ->
            Regex("<key>WorkspacePath</key>\\s*<string>([^<]+)</string>").find(readLoosely(d.resolve("info.plist")))
                ?.groupValues?.get(1)?.let { Files.notExists(Path.of(it)) } == true // a folder macOS won't let us see counts as there
        }
        val running = "A build running in Xcode or the Terminal fails, so close Xcode first."
        val build = listOfNotNull(
            gone.takeIf { it.isNotEmpty() }?.let {
                item("Xcode", "Xcode build data for ${it.size} ${if (it.size == 1) "project" else "projects"} that no longer exist", it,
                    "Build output Xcode keeps per project (DerivedData). These projects' folders are gone, so nothing uses it.",
                    "Nothing: Xcode rebuilds it if the project comes back. $running", Disposal.DELETE, recommended = true)
            },
            rest.takeIf { it.isNotEmpty() }?.let {
                item("Xcode", "Xcode build data, other projects (${it.size} ${if (it.size == 1) "folder" else "folders"})", it,
                    "Build output and caches Xcode keeps per project (DerivedData). Safe to remove; Xcode rebuilds it.",
                    "Each project's next Xcode build starts from scratch, so it's slow. $running", Disposal.DELETE, recommended = false)
            },
        )
        val cutoff = Instant.now().minus(Duration.ofDays(90))
        val support = deviceSupportDirs(env.home).flatMap { kind -> children(kind).filter { it.isDirectory() }.map { kind to it } }
            .map { (kind, dir) ->
                val used = lastUsed(listOf(dir))
                item("Xcode", "${kind.name}: ${dir.name}", listOf(dir),
                    "Debugging symbols Xcode copied from a device running this version, to debug apps on it.",
                    "If you debug on a device with this version again, Xcode copies them again while it's connected (a few minutes).",
                    Disposal.DELETE, recommended = used != null && used < cutoff)
            }
        val sims = if (!Files.isDirectory(simulatorsDir(env.home))) emptyList() else
            unavailableSimulators(env.unavailableSimulators()).map { simulatorsDir(env.home).resolve(it) }.filter { it.isDirectory() }
        val simItem = sims.takeIf { it.isNotEmpty() }?.let {
            item("Xcode", "${it.size} ${if (it.size == 1) "simulator" else "simulators"} Xcode can no longer start", it,
                "Simulators for an iOS version that's no longer installed. Removed with Xcode's own `simctl delete unavailable`.",
                "Nothing you can use: their apps and data, on a version you can't run.", Disposal.DELETE, recommended = true)
                .copy(run = listOf("xcrun", "simctl", "delete", "unavailable"))
        }
        val apps = env.applicationsDirs.flatMap(::children)
            .filter { it.name.endsWith(".app") && it != env.selectedXcode && isXcodeApp(it) && !isRunning(it) }
            .map { app ->
                item("Xcode", app.name, listOf(app),
                    "Another Xcode app; the one in use is ${env.selectedXcode?.name ?: "a different one"}. Remove only if you no longer use it.",
                    "The app itself, with the iOS versions and simulators that came with it.", Disposal.TRASH, recommended = false)
            }
        return build + support + listOfNotNull(simItem) + apps
    }

    /** The ids in `xcrun simctl list devices unavailable` output: "iPhone 14 (UDID) (Shutdown) (unavailable, ...)". */
    fun unavailableSimulators(listing: String): List<String> =
        Regex("\\(([0-9A-F]{8}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{12})\\)").findAll(listing).map { it.groupValues[1] }.toList()

    /** "27.3 (27C47)": the version and build in an Xcode app's version.plist, for telling when it was updated. */
    fun xcodeVersion(app: Path): String? {
        val plist = readLoosely(app.resolve("Contents/version.plist"))
        fun key(k: String) = Regex("<key>$k</key>\\s*<string>([^<]+)</string>").find(plist)?.groupValues?.get(1)
        return key("CFBundleShortVersionString")?.let { v -> key("ProductBuildVersion")?.let { "$v ($it)" } ?: v }
    }

    private fun isXcodeApp(app: Path) = readLoosely(app.resolve("Contents/Info.plist")).contains("com.apple.dt.Xcode")

    private fun isRunning(app: Path) = ProcessHandle.allProcesses()
        .anyMatch { it.info().command().orElse("").startsWith("$app/") }

    private fun displayName(avd: Path) =
        Regex("(?m)^avd.ini.displayname=(.+)$").find(readLoosely(avd.resolve("config.ini")))?.groupValues?.get(1)?.trim()

    // --- Helpers

    private fun item(category: String, title: String, paths: List<Path>, why: String, cost: String, disposal: Disposal,
                     recommended: Boolean, stopsDaemons: Boolean = false) =
        CleanupItem(category, title, paths, sizeKb(paths), lastUsed(paths), why, cost, disposal, recommended, stopsDaemons)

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

    /** Newest change to the paths or, for folders, to anything directly inside: a folder's own date misses edits to its files. */
    private fun lastUsed(paths: List<Path>): Instant? = (paths + paths.flatMap(::children))
        .mapNotNull { runCatching { Files.getLastModifiedTime(it, LinkOption.NOFOLLOW_LINKS).toInstant() }.getOrNull() }.maxOrNull()

    // --- Cleaning

    /**
     * Removes the items: [Disposal.DELETE] for good, [Disposal.TRASH] via [trash]. Refuses any path [isSafe] rejects,
     * and never follows symbolic links, so nothing outside the scanned folders can be touched.
     */
    fun clean(items: List<CleanupItem>, env: ScanEnv, trash: (File) -> Boolean): CleanResult {
        var deleted = 0L
        var trashed = 0L
        val failed = mutableListOf<Path>()
        for (item in items) {
            val run = item.run ?: continue
            val ok = item.paths.all { isSafe(it, env) } && runCatching {
                val p = ProcessBuilder(run).redirectErrorStream(true).start()
                p.inputStream.readAllBytes()
                p.waitFor(5, TimeUnit.MINUTES) && p.exitValue() == 0
            }.getOrDefault(false)
            if (ok) deleted += item.sizeKb else failed += item.paths
        }
        for (item in items.filter { it.run == null }) for (path in item.paths) {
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

    /** Only inside the folders the scan looks at, never the folder itself, never a link, never the running Studio or Xcode in use. */
    fun isSafe(path: Path, env: ScanEnv): Boolean {
        val p = path.normalize()
        if (!p.isAbsolute || Files.isSymbolicLink(p) || p == env.studioApp || p == env.selectedXcode) return false
        val gradle = env.home.resolve(".gradle")
        val roots = googleDirs(env.home) + env.applicationsDirs +
            listOf(gradle.resolve("daemon"), gradle.resolve("caches"), gradle.resolve("wrapper/dists"), avdRoot(env.home),
                xcodeDir(env.home).resolve("DerivedData"), simulatorsDir(env.home)) + deviceSupportDirs(env.home)
        val inRoot = roots.any { p.startsWith(it) && p != it }
        // An emulator started after the scan: nothing of it goes while it runs.
        val avds = avdRoot(env.home)
        if (p.startsWith(avds) && env.runningAvds.any { n ->
                val ini = avds.resolve("$n.ini")
                listOfNotNull(ini, avdFolder(ini, env.home)).any { p.startsWith(it) }
            }) return false
        // Project build output: only folders named "build" inside the open project.
        val build = p.name == "build" && env.projectDir?.let { p.startsWith(it) && p != it } == true
        // Crash files may sit in the home or project folder: allow those by name only.
        val crash = crashFile.matches(p.name) && (p.parent == env.home || env.projectDir?.let { p.startsWith(it) } == true)
        return inRoot || crash || build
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
