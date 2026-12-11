package io.github.wytlight.buildmedic.core

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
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
}
