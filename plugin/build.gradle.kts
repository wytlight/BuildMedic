// Android Studio plugin: UI and wiring only; logic lives in :core.
import java.util.Properties
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

version = "0.3.0"

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

// Path to a local Android Studio install, from local.properties (not committed), e.g.
// studioPath=/Applications/Android Studio.app
val studioPath: String = Properties()
    .apply { rootProject.file("local.properties").takeIf { it.exists() }?.reader()?.use { load(it) } }
    .getProperty("studioPath")
    ?: error("Set studioPath=/path/to/Android Studio.app in local.properties")

kotlin {
    jvmToolchain(21)
    compilerOptions {
        apiVersion = KotlinVersion.KOTLIN_2_3
        // No compatibility bridges for interface defaults: they show up as "deprecated API overridden" in the verifier.
        jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
    }
}

dependencies {
    implementation(project(":core"))
    intellijPlatform {
        local(studioPath)
        bundledPlugins("com.intellij.gradle", "org.jetbrains.android", "Git4Idea")
    }
}

intellijPlatform {
    projectName = "BuildMedic"
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "261"
            untilBuild = provider { null }
        }
        changeNotes = """
            <p>0.3.0: more of a mobile developer's disk cleanup, and quicker ways in.</p>
            <ul>
              <li>Emulators: free space without losing the Google sign-in. Delete the quick-start snapshot, clear app
                caches on a running emulator, or wipe data as a last step. New Emulators tab with each emulator's options.</li>
              <li>Xcode, when installed: build data for projects that no longer exist, old device support files,
                simulators Xcode can no longer start, and other Xcode apps. Cleanup reminder after Xcode updates.</li>
              <li>The biggest folders in Library, to look at in Finder (nothing there is removed).</li>
              <li>Tools &gt; BuildMedic menu, also in Find Action: Free Disk Space, Stop Gradle and Kotlin Daemons, Show
                Gradle Processes, Show Emulators.</li>
              <li>Free disk space in the status bar: orange under 15 GB, red under 5 GB. Click it to open the Disk tab.</li>
            </ul>
            <p>0.2.1: the "Disk full" pop-up has an Open the Disk tab button, which starts a scan.</p>
            <p>0.2.0: lessons from building a very large app.</p>
            <ul>
              <li>Memory settings suggests new limits only when they don't fit this Mac, or after a build ran out of
                memory at that limit. No fixed 16 GB ceiling; your own flags and Metaspace limit are kept.</li>
              <li>Finds the real error in Gradle's daemon log when a build only says "Could not receive a message from
                the daemon" or "daemon disappeared", and explains -XX:+ExitOnOutOfMemoryError hiding out-of-memory errors.</li>
              <li>Catches failed builds run outside Android Studio (Terminal, scripts, agents) while Studio is open.</li>
              <li>Keeps dated copies of your personal gradle.properties memory settings, and lists the settings each
                earlier Gradle run started with.</li>
              <li>Disk tab says what each item is and which projects use each Gradle version, with Show in Finder;
                versions in use are never pre-ticked.</li>
              <li>New Gradle processes tab: what each daemon is building, for which project; stop any of them.</li>
              <li>Explains "No connected devices!".</li>
            </ul>
        """.trimIndent()
    }
    pluginVerification {
        ides {
            local(file(studioPath))
            // untilBuild is open, so the Marketplace also checks the newest IntelliJ release and preview. Keep this one
            // current; check a preview with -PverifyPreview=<build number> (previews get deleted, so none is pinned).
            create(IntelliJPlatformType.IntellijIdea, "2026.3.2")
            // The newest stable Android Studio: most people run it, and it's newer than the one built against.
            create(IntelliJPlatformType.AndroidStudio, "2026.2.3.7")
            providers.gradleProperty("verifyPreview").orNull?.let { create(IntelliJPlatformType.IntellijIdea, it) }
        }
    }
}
