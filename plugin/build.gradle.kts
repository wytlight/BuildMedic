// Android Studio plugin: UI and wiring only; logic lives in :core.
import java.util.Properties
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

version = "0.1.1"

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
            <p>First release.</p>
            <ul>
              <li>Explains out-of-memory, vanished-daemon, full-disk and lock failures, with a one-click fix.</li>
              <li>Memory settings tab: effective limits, where they come from, suggestions for this Mac.</li>
              <li>Disk tab: safe cleanup of old Studio versions, Gradle caches, build folders, emulators and logs.</li>
              <li>Cleanup reminder after Studio updates and every 4 weeks.</li>
            </ul>
        """.trimIndent()
    }
    pluginVerification {
        ides {
            local(file(studioPath))
            // untilBuild is open, so the Marketplace also checks the newest IntelliJ release and preview. Keep this one
            // current; check a preview with -PverifyPreview=<build number> (previews get deleted, so none is pinned).
            create(IntelliJPlatformType.IntellijIdea, "2026.2.6")
            providers.gradleProperty("verifyPreview").orNull?.let { create(IntelliJPlatformType.IntellijIdea, it) }
        }
    }
}
