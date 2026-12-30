# BuildMedic

An Android Studio plugin for big Android projects. When a build fails because of memory, a full disk or a stuck lock, BuildMedic explains why in plain words and offers a one-click fix. It also shows your effective Gradle memory settings, lists the Gradle processes running and what they build, and helps you safely free disk space: Android Studio, Gradle, emulators (without losing their Google sign-in) and Xcode. Find it in the BuildMedic tool window, under Tools → BuildMedic, or click the free space shown in the status bar.

macOS only for now. Needs Android Studio 2026.1 or newer.

## Install

In Android Studio, open **Settings → Plugins → Marketplace**, search for **BuildMedic** and click **Install**, or get it from its [Marketplace page](https://plugins.jetbrains.com/plugin/37281-buildmedic). Then open the **BuildMedic** tool window on the right.

How it was built and why: [PLAN.md](PLAN.md).

## Develop

Needs JDK 21 and a local Android Studio 2026.1 or newer.

1. Create `local.properties` in the repo root:
   ```
   studioPath=/Applications/Android Studio.app
   ```
2. Run `./gradlew :plugin:runIde` to start a sandbox copy of Android Studio with the plugin installed.
3. Run `./gradlew test` to run the core tests.

## License

Apache 2.0, see [LICENSE](LICENSE).
