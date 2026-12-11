// Tiny Android app used to force build failures (out of memory, full disk, locks) while developing BuildMedic.
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories { google(); mavenCentral() }
}
rootProject.name = "testbed"
include(":app")
