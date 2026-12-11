// Android Studio plugin: UI and wiring only; logic lives in :core.
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

version = "0.1.0"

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
    compilerOptions { apiVersion = KotlinVersion.KOTLIN_2_3 }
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
    }
}
