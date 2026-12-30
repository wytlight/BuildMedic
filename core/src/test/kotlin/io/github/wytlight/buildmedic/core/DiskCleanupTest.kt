package io.github.wytlight.buildmedic.core

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiskCleanupTest {
    // A fake home folder shaped like the real one on this Mac (2026.1.3 left behind after upgrading to 2026.1.4).
    private val home: Path = Files.createTempDirectory("home")
    private val project: Path = home.resolve("Projects/app").createDirectories()
    private val apps: Path = home.resolve("Applications").createDirectories()
    private val currentApp = studioApp("Android Studio.app", "AndroidStudio2026.1.4")
    private val env = ScanEnv(home, project, currentApp, runningPids = setOf(222), applicationsDirs = listOf(apps))

    private fun studioApp(name: String, dataDir: String): Path {
        val app = apps.resolve(name)
        file(app.resolve("Contents/Info.plist"), "<key>CFBundleIdentifier</key><string>com.google.android.studio</string>")
        file(app.resolve("Contents/Resources/product-info.json"), """{ "dataDirectoryName": "$dataDir" }""")
        return app
    }

    private fun file(p: Path, text: String = "x".repeat(10_000)): Path { p.parent.createDirectories(); p.writeText(text); return p }

    private fun scan() = DiskCleanup.scan(env)

    @Test fun `old Studio folders are offered, the current version never`() {
        for (root in listOf("Application Support", "Caches", "Logs")) {
            file(home.resolve("Library/$root/Google/AndroidStudio2026.1.3/f"))
            file(home.resolve("Library/$root/Google/AndroidStudio2026.1.4/f"))
        }
        val items = scan().filter { it.category == "Old Android Studio versions" }
        assertEquals(setOf("AndroidStudio2026.1.3 caches and logs", "AndroidStudio2026.1.3 settings and plugins"), items.map { it.title }.toSet())
        assertTrue(items.all { it.recommended })
        assertEquals(Disposal.TRASH, items.single { "settings" in it.title }.disposal) // the user's own data
        assertEquals(Disposal.DELETE, items.single { "caches" in it.title }.disposal)
        assertTrue(items.flatMap { it.paths }.none { "2026.1.4" in it.toString() })
    }

    @Test fun `a Preview install is listed but not ticked`() {
        file(home.resolve("Library/Caches/Google/AndroidStudioPreview2026.2/f"))
        assertFalse(scan().single().recommended)
    }

    @Test fun `other Studio apps are offered to the Trash, unticked, and the running one never`() {
        studioApp("Android Studio Preview.app", "AndroidStudioPreview2026.2")
        val item = scan().single { it.category == "Old Android Studio apps" }
        assertEquals("Android Studio Preview.app", item.title)
        assertEquals(Disposal.TRASH, item.disposal)
        assertFalse(item.recommended)
    }

    @Test fun `an app with a binary Info_plist doesn't stop the scan`() {
        // Seen for real: a binary plist in /Applications made the first scan fail silently.
        val plist = apps.resolve("Other.app/Contents/Info.plist").also { it.parent.createDirectories() }
        Files.write(plist, byteArrayOf(0x62, 0x70, 0x6c, 0x69, 0x73, 0x74, 0xff.toByte(), 0xfe.toByte(), 0x80.toByte()))
        studioApp("Android Studio Preview.app", "AndroidStudioPreview2026.2")
        assertEquals(listOf("Android Studio Preview.app"), scan().filter { it.category == "Old Android Studio apps" }.map { it.title })
    }

    @Test fun `heap dumps in the project and home folders`() {
        file(project.resolve("java_pid123.hprof"))
        file(home.resolve("hs_err_pid9.log"))
        file(project.resolve("notes.hprof")) // not a JVM dump name
        assertEquals(2, scan().single { it.category == "Heap dumps and crash files" }.paths.size)
    }

    @Test fun `logs of running daemons are left alone`() {
        file(home.resolve(".gradle/daemon/8.13/daemon-111.out.log"))
        file(home.resolve(".gradle/daemon/8.13/daemon-222.out.log")) // pid 222 is running
        val logs = scan().single { it.category == "Old daemon logs" }
        assertEquals("Logs of 1 stopped daemon" to listOf("daemon-111.out.log"), logs.title to logs.paths.map { it.fileName.toString() })
        assertFalse(logs.recommended) // they hold Earlier Gradle runs and the real error of silent failures
    }

    @Test fun `Gradle versions not used for two weeks are ticked, the project's own never`() {
        file(project.resolve("gradle/wrapper/gradle-wrapper.properties"), "distributionUrl=https\\://services.gradle.org/distributions/gradle-8.13-bin.zip")
        file(home.resolve(".gradle/caches/8.13/f"))
        val old = listOf(file(home.resolve(".gradle/caches/9.7.1/f")), file(home.resolve(".gradle/wrapper/dists/gradle-9.7.1-bin/abc/f")))
        val longAgo = FileTime.from(Instant.now().minus(Duration.ofDays(40)))
        old.forEach { f -> generateSequence(f) { it.parent }.takeWhile { it != home.resolve(".gradle") }.forEach { Files.setLastModifiedTime(it, longAgo) } }
        file(home.resolve(".gradle/caches/modules-2/f"))
        file(home.resolve(".gradle/caches/journal-1/f")) // a lock file Gradle needs: never offered
        val items = scan().filter { it.category.contains("Gradle") }.associateBy { it.title }
        assertEquals(setOf("Gradle 8.13", "Gradle 9.7.1", "Downloaded libraries"), items.keys)
        assertEquals(mapOf("Gradle 8.13" to false, "Gradle 9.7.1" to true, "Downloaded libraries" to false), items.mapValues { it.value.recommended })
        assertEquals(2, items.getValue("Gradle 9.7.1").paths.size) // its cache and its download
        assertTrue(items.values.all { it.stopsDaemons })
    }

    @Test fun `a Gradle version another project on this Mac uses is never ticked, and says which`() {
        val other = home.resolve("Work/big-app")
        file(other.resolve("gradle/wrapper/gradle-wrapper.properties"), "distributionUrl=https\\://services.gradle.org/distributions/gradle-9.1-all.zip")
        val f = file(home.resolve(".gradle/wrapper/dists/gradle-9.1-all/abc/f"))
        val longAgo = FileTime.from(Instant.now().minus(Duration.ofDays(40)))
        generateSequence(f) { it.parent }.takeWhile { it != home.resolve(".gradle") }.forEach { Files.setLastModifiedTime(it, longAgo) }
        val item = DiskCleanup.scan(env.copy(knownProjects = { listOf(other) })).single { it.title == "Gradle 9.1" }
        assertFalse(item.recommended)
        assertEquals(listOf(other), item.usedBy)
        assertTrue("1 project on this Mac uses it" in item.why)
    }

    @Test fun `recent projects come from Studio's list, with the home folder filled in`() {
        val other = home.resolve("Work/big-app").createDirectories()
        val xml = file(home.resolve("recentProjects.xml"), """
            <application><component name="RecentProjectsManager"><option name="additionalInfo"><map>
              <entry key="${'$'}USER_HOME${'$'}/Work/big-app"><value/></entry>
              <entry key="${'$'}USER_HOME${'$'}/Work/deleted-app"><value/></entry>
            </map></option></component></application>""")
        assertEquals(listOf(other), DiskCleanup.recentProjects(xml, home))
    }

    @Test fun `leftover module folders from another branch are ticked, this project's build output isn't`() {
        file(project.resolve("settings.gradle.kts"), "")
        file(project.resolve("app/build.gradle.kts"), "")
        file(project.resolve("app/build/out"))
        file(project.resolve("feature-old/build/out")) // its source is on another branch
        val items = scan().filter { it.category == "Build folders" }.associateBy { it.recommended }
        assertEquals(listOf(project.resolve("feature-old/build")), items.getValue(true).paths)
        assertEquals(listOf(project.resolve("app/build")), items.getValue(false).paths)
        assertTrue(DiskCleanup.isSafe(project.resolve("app/build"), env))
        assertFalse(DiskCleanup.isSafe(project.resolve("app"), env))
    }

    @Test fun `emulators go to the Trash unticked, running ones are never offered`() {
        val avd = home.resolve(".android/avd")
        // Device Manager's name for an emulator comes from its .ini, which may point at a differently named folder.
        file(avd.resolve("api36_phone.ini"), "path=${avd.resolve("medium_phone.avd")}\npath.rel=avd/medium_phone.avd")
        file(avd.resolve("medium_phone.avd/config.ini"), "avd.ini.displayname=Medium Phone")
        file(avd.resolve("running.ini"), "path.rel=avd/running.avd")
        file(avd.resolve("running.avd/userdata.img"))
        file(avd.resolve("medium_phone-backup/userdata.img"))
        val running = Daemons.runningAvds("/sdk/emulator/qemu/darwin-aarch64/qemu-system-aarch64 -netdelay none -avd running -qt-hide-window")
        val items = DiskCleanup.scan(env.copy(runningAvds = running)).filter { it.category == "Emulators" }
        assertEquals(setOf("Medium Phone", "medium_phone-backup (not in Device Manager)"), items.map { it.title }.toSet())
        assertTrue(items.all { it.disposal == Disposal.TRASH && !it.recommended })
        assertEquals(listOf(avd.resolve("medium_phone.avd"), avd.resolve("api36_phone.ini")), items.single { it.title == "Medium Phone" }.paths)
    }

    @Test fun `wipe data offers what Device Manager's Wipe Data removes, and nothing of a running emulator`() {
        val avd = home.resolve(".android/avd")
        file(avd.resolve("pixel.ini"), "path.rel=avd/pixel.avd")
        val keep = listOf("config.ini", "sdcard.img", "userdata.img").map { file(avd.resolve("pixel.avd/$it")) }
        val wiped = listOf("userdata-qemu.img.qcow2", "cache.img", "snapshots/default_boot/ram.img").map { file(avd.resolve("pixel.avd/$it")) }
        val wipe = scan().single { it.title == "pixel: wipe data" }
        assertEquals(setOf("userdata-qemu.img.qcow2", "cache.img", "snapshots"), wipe.paths.map { it.name }.toSet())
        assertTrue(wipe.disposal == Disposal.TRASH && !wipe.recommended)
        // The quick-start snapshot alone keeps sign-in and apps, so it's the one ticked; a named snapshot isn't.
        file(avd.resolve("pixel.avd/snapshots/before-login/ram.img"))
        val rows = scan().filter { it.title.startsWith("pixel: ") }.associateBy { it.title }
        val quick = rows.getValue("pixel: quick-start snapshot")
        assertEquals(listOf(avd.resolve("pixel.avd/snapshots/default_boot")), quick.paths)
        assertTrue(quick.recommended && quick.disposal == Disposal.DELETE)
        assertFalse(rows.getValue("pixel: 1 saved snapshot (before-login)").recommended)
        assertEquals(listOf("pixel: quick-start snapshot", "pixel: 1 saved snapshot (before-login)", "pixel: wipe data", "pixel"),
            scan().filter { it.group == avd.resolve("pixel.avd").toString() }.map { it.title }) // gentlest first
        // Started after the scan: clean refuses every file of it.
        val result = DiskCleanup.clean(listOf(wipe), env.copy(runningAvds = setOf("pixel"))) { error("must not trash") }
        assertEquals(wipe.paths.size, result.failed.size)
        assertTrue((keep + wiped).all { it.exists() })
    }

    @Test fun `clean deletes rebuildable items, trashes the rest, and reports space`() {
        file(home.resolve("Library/Caches/Google/AndroidStudio2026.1.3/f"))
        file(home.resolve("Library/Application Support/Google/AndroidStudio2026.1.3/f"))
        val trashed = mutableListOf<File>()
        val result = DiskCleanup.clean(scan(), env) { trashed += it; true }
        assertFalse(home.resolve("Library/Caches/Google/AndroidStudio2026.1.3").exists())
        assertEquals(listOf(home.resolve("Library/Application Support/Google/AndroidStudio2026.1.3").toFile()), trashed)
        assertTrue(result.deletedKb > 0 && result.trashedKb > 0 && result.failed.isEmpty())
    }

    @Test fun `clean refuses anything outside the scanned folders, links and the running Studio`() {
        val outside = file(home.resolve("Documents/important.txt"))
        val link = Files.createSymbolicLink(home.resolve("Library/Caches/Google/AndroidStudio2020.1").also { it.parent.createDirectories() }, home.resolve("Documents"))
        val forged = listOf(outside, link, currentApp, home.resolve("Library/Caches/Google")).map {
            CleanupItem("x", "x", listOf(it), 1, null, "", "", Disposal.DELETE, true)
        }
        val result = DiskCleanup.clean(forged, env) { error("must not trash") }
        assertEquals(4, result.failed.size)
        assertTrue(outside.exists() && currentApp.exists())
    }

    @Test fun `version compare`() {
        assertTrue(DiskCleanup.compareVersions("2026.1.3", "2026.1.4") < 0)
        assertTrue(DiskCleanup.compareVersions("2025.3", "2026.1.4") < 0)
        assertEquals(0, DiskCleanup.compareVersions("2026.1", "2026.1.0"))
    }

    @Test fun `biggest Library folders come biggest first, without small ones or Contacts' folder`() {
        val lib = home.resolve("Library")
        file(lib.resolve("Developer/Xcode/big"), "x".repeat(300_000))
        file(lib.resolve("Caches/Gradle-ish/mid"), "x".repeat(150_000))
        file(lib.resolve("Caches/tiny/f"), "x")
        file(lib.resolve("Application Support/AddressBook/contacts"), "x".repeat(400_000))
        file(lib.resolve("Containers/other.app/data"), "x".repeat(500_000)) // not a measured root
        val found = DiskCleanup.biggestLibraryFolders(home, minKb = 100)
        assertEquals(listOf(lib.resolve("Developer/Xcode"), lib.resolve("Caches/Gradle-ish")), found.map { it.first })
    }

    @Test fun `Xcode build data for a vanished project is ticked, the rest is not`() {
        val derived = home.resolve("Library/Developer/Xcode/DerivedData")
        val alive = project.resolve("App.xcodeproj").createDirectories()
        fun plist(ws: Path) = "<plist><dict><key>WorkspacePath</key>\n<string>$ws</string></dict></plist>"
        file(derived.resolve("Gone-abc/info.plist"), plist(home.resolve("Projects/old/Old.xcodeproj")))
        file(derived.resolve("Gone-abc/Build/out"))
        file(derived.resolve("App-def/info.plist"), plist(alive))
        file(derived.resolve("ModuleCache.noindex/m"))
        val xcode = scan().filter { it.category == "Xcode" }
        val gone = xcode.single { it.recommended }
        assertEquals(listOf(derived.resolve("Gone-abc")), gone.paths)
        assertEquals(setOf(derived.resolve("App-def"), derived.resolve("ModuleCache.noindex")), xcode.single { !it.recommended }.paths.toSet())
        assertTrue(xcode.all { it.disposal == Disposal.DELETE && it.paths.all { p -> DiskCleanup.isSafe(p, env) } })
    }

    @Test fun `device support older than 90 days is ticked, recent is not`() {
        val support = home.resolve("Library/Developer/Xcode/iOS DeviceSupport")
        file(support.resolve("iPhone15,4 17.0 (21A1)/Symbols/x"))
        file(support.resolve("iPhone15,4 26.4.2 (23E261)/Symbols/x"))
        val old = support.resolve("iPhone15,4 17.0 (21A1)")
        val past = FileTime.from(Instant.now().minus(Duration.ofDays(200)))
        listOf(old, old.resolve("Symbols"), old.resolve("Symbols/x")).forEach { Files.setLastModifiedTime(it, past) }
        val rows = scan().filter { it.title.startsWith("iOS DeviceSupport") }.associate { it.paths.single().name to it.recommended }
        assertEquals(mapOf("iPhone15,4 17.0 (21A1)" to true, "iPhone15,4 26.4.2 (23E261)" to false), rows)
    }

    @Test fun `unavailable simulators go through simctl, and other Xcode apps never include the one in use`() {
        val udid = "0F1E2D3C-4B5A-6978-8695-A4B3C2D1E0F9"
        file(home.resolve("Library/Developer/CoreSimulator/Devices/$udid/data/x"))
        val listing = "== Devices ==\n-- Unavailable: com.apple.CoreSimulator.SimRuntime.iOS-17-0 --\n    iPhone 14 ($udid) (Shutdown) (unavailable, runtime profile not found)\n"
        fun xcodeApp(name: String) = apps.resolve(name).also { file(it.resolve("Contents/Info.plist"), "<string>com.apple.dt.Xcode</string>") }
        val inUse = xcodeApp("Xcode.app")
        xcodeApp("Xcode-15.4.app")
        val e = env.copy(selectedXcode = inUse, unavailableSimulators = { listing })
        val xcode = DiskCleanup.scan(e).filter { it.category == "Xcode" }
        val sims = xcode.single { it.run != null }
        assertEquals(listOf("xcrun", "simctl", "delete", "unavailable"), sims.run)
        assertTrue(sims.recommended)
        assertEquals(listOf("Xcode-15.4.app"), xcode.filter { it.title.endsWith(".app") }.map { it.title })
        assertFalse(DiskCleanup.isSafe(inUse, e))
        // Cleaning runs the command rather than deleting the folder itself.
        val r = DiskCleanup.clean(listOf(sims.copy(run = listOf("true"))), e) { false }
        assertEquals(sims.sizeKb, r.deletedKb)
        assertTrue(sims.paths.single().exists())
    }
}
