// Android Studio plugin: UI and wiring only; logic lives in :core.
import java.util.Properties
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
            <ul>
              <li>The failure pop-up and the Memory settings tab now suggest the same limits.</li>
              <li>When Gradle hangs and vanishes after hitting its own memory limit, BuildMedic now says so instead of blaming the Mac's memory.</li>
              <li>BuildMedic has its own icon on the tool window bar, and the button is highlighted while you use the panel.</li>
            </ul>
        """.trimIndent()
    }
    pluginVerification {
        ides { local(file(studioPath)) }
    }
}
