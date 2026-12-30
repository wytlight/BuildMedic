# BuildMedic — build plan

Android Studio plugin that explains failed builds (out of memory, full disk, stuck locks) in plain words and offers a one-click fix. Also: memory config advice and safe disk cleanup.

## Decisions so far (2026-12-11)

| Topic | Decision |
|---|---|
| UI | Android Studio plugin first. Tray app / CLI maybe later, reusing the core. |
| Oldest Studio | 2026.1 (IntelliJ platform 261). User runs 2026.1.4. |
| License | Apache 2.0 |
| Name | BuildMedic (free on JetBrains Marketplace and as wytlight/BuildMedic) |
| Gradle Doctor | Don't rebuild its in-build checks (multiple daemons, JAVA_HOME, GC time, Kotlin daemon fallback). Suggest it when relevant. |

## Shape of the code

One Gradle repo, two modules:

- `core/` — plain Kotlin/JVM, **no IntelliJ dependencies** (so a tray app or CLI can reuse it later). Unit-tested.
  - `failure/` — rules: build output text → `Diagnosis(cause, explanation, fix)`.
  - `daemons/` — find Gradle and Kotlin daemons (`ps`/`jps`), read their JDK and heap flags, stop them.
  - `config/` — effective gradle.properties + memory budget check.
  - `disk/` — cleanup categories: scan → items with size, last used, why it's safe; delete only on confirm.
  - `system/` — RAM, swap, free disk (`sysctl`, `vm_stat`, `df`).
- `plugin/` — IntelliJ Platform Gradle Plugin 2.x, depends on the bundled Gradle and Android plugins. Only UI and wiring.
  - Hooks build failures, shows the diagnosis in the Build window with fix links.
  - "BuildMedic" tool window: Config tab, Disk tab.
  - Notifications: branch switch, cleanup reminder.

Later features slot in without restructuring: Xcode cleanup = more categories in `disk/`; live memory view = polling `daemons/` + `system/`.

## Technical notes that drive the design

- **Hooking failures (biggest unknown).** Candidates: the Gradle `issueChecker` extension point (`GradleIssueChecker`, gives a `BuildIssue` with quick-fix links right in the Build window) and `ExternalSystemTaskNotificationListener` (sees raw output + failure for every Gradle task run). Must confirm which of them fire for Android Studio's own builds (Run / Make / assembleDebug), not only Gradle sync. Step 1 proves this before anything else.
- **Failure rules (first set).** Matched on build output, daemon logs (`~/.gradle/daemon/<ver>/daemon-<pid>.out.log`), Kotlin daemon logs (`$TMPDIR/kotlin-daemon.*.log`), and `hs_err_pid*.log` crash files:
  - `OutOfMemoryError: Java heap space` / `GC overhead limit exceeded` → Gradle heap (or Kotlin daemon / worker, by where it appears)
  - `OutOfMemoryError: Metaspace` → metaspace limit
  - `Gradle build daemon disappeared unexpectedly` + no `hs_err` file + high swap → macOS likely killed it for lack of RAM
  - `Could not connect to Kotlin compile daemon` / `Daemon compilation failed` → Kotlin daemon crash
  - `No space left on device` → disk full (link to Disk tab)
  - `Timeout waiting to lock` / `currently in use by another Gradle instance` → stale lock held by another daemon
  - `N busy and M incompatible Daemons could not be reused` → second daemon started (Studio and terminal disagree on JDK or jvmargs)
- **Stopping daemons.** `./gradlew --stop` only stops daemons of that Gradle version; others get SIGTERM. Kotlin daemon: SIGTERM. UI must say: a running daemon's heap can't be shrunk, only stopped, and the next build will be slower (cold JIT).
- **JDK match.** Run `jcmd`/`jstat` from the daemon's own JDK: take the java binary path from the process command line, use the sibling tool.
- **Effective config.** Precedence: command line → `~/.gradle/gradle.properties` → project `gradle.properties` → Gradle install. Show the winner per key. `org.gradle.jvmargs` is one string, so the user-level value replaces the project's entirely. If `kotlin.daemon.jvmargs` is unset, the Kotlin daemon inherits Gradle's jvmargs: a common hidden doubling.
- **Secrets.** `~/.gradle/gradle.properties` often holds publishing passwords and signing keys. Read only the keys we need (`org.gradle.*`, `kotlin.daemon.*`, `kotlin.*`, `android.*`); never display, log or store any other value.
- **Memory budget.** Gradle -Xmx + metaspace + Kotlin -Xmx + Studio -Xmx (`studio.vmoptions`) + running emulators (AVD `hw.ramSize`) + ~4 GB for macOS, vs total RAM. Suggest heaps scaled to RAM.
- **Disk categories.** `~/.gradle/caches` (per Gradle version; note Gradle auto-cleans unused entries after 30 days), `~/.gradle/wrapper/dists`, old daemon logs, module `build/` folders (flag dirs holding only `build/`: leftover from a branch where the module existed), AVDs (size, last used; wipe or delete), old Studio folders in `~/Library/{Application Support,Caches,Logs}/Google/AndroidStudio*`, old Studio apps in `/Applications` and `~/Applications`, stray heap dumps (`java_pid*.hprof`) and crash files (`hs_err_pid*.log`) in project folders: Gradle daemons write a heap dump on every out-of-memory crash (step 1 left 2.8 GB from four failures). Always show size and "what this costs you" (e.g. next build re-downloads) before confirming.
- **Branch switch.** Listen to Git branch changes. Default: a notification offering to stop daemons; auto-stop is an opt-in setting.
- **Reminders.** Store last-cleanup date and last-seen Studio build; nudge after N weeks or a Studio update.

## Steps

Each step ends with something you can try in Studio. Nothing is committed without your review.

0. **Set up.** Repo skeleton (core + plugin), Apache license, README. Plugin runs in a sandbox copy of your installed Studio.
1. **Prove the hook.** Plugin notices a failed build and shows "BuildMedic saw this failure". Test by forcing an out-of-memory build. If neither hook sees Studio's builds, we stop and rethink here.
2. **Failure explainer.** Rules in core, tested against real output captured from forced failures. Diagnosis shown in the Build window.
3. **One-click fixes.** Stop daemons (+ retry the build). Branch-switch notification.
4. **Config advisor.** Config tab: effective values, which file won, risky combos, suggested heaps.
5. **Disk cleanup.** Disk tab, one category at a time, biggest wins first (old Studio folders and apps, then Gradle caches, build folders, emulators, logs).
6. **Cleanup reminder.**
7. **Big-project test.** Android Studio Poet project with hundreds of modules, then testers on a large real project.
8. **Publish** to the JetBrains Marketplace (changelog and your go-ahead first).

## Step 1 result: which hooks fire (Studio 2026.1.4)

| Hook | Sync failure | Studio build failure (Assemble) | What it gives |
|---|---|---|---|
| A. `ExternalSystemTaskNotificationListener` | yes | **no** | full Gradle output text |
| B. `GradleIssueChecker` (`order="first"`) | yes | yes (called twice, needs dedupe) | the exception; top message is generic, real cause is down the cause chain |
| C. Studio `GradleBuildListener` | n/a | yes | only "failed" + task names |

Decision for step 2: **B is the main hook.** It covers both cases and its result is shown in the Build window with fix links. Must be `order="first"`, or JetBrains' own out-of-memory checker answers first and ours never runs. Read the cause chain, then the Gradle daemon log (`~/.gradle/daemon/<ver>/daemon-<pid>.out.log`) and Kotlin daemon log for full detail. Drop C. Keep A only if B's information isn't enough for sync. If full build output turns out to be needed, try the platform `BuildViewManager`/`SyncViewManager` progress listeners next.

Note: when sync fails, Studio can't run a build at all ("Unable to find Gradle tasks to build: []"), so a sync failure is the one the user sees first.

## Step 3 decisions (2026-12-11)

- After "Stop daemons": a "Build again" / "Sync again" button, never an automatic retry (a slow build that fails the same way wastes minutes).
- Busy daemons: if any daemon uses CPU in a 1-second sample (`ps` time column; Java's ProcessHandle can't see other processes' CPU on macOS), ask first: Stop all / Only the idle ones / Cancel. A stuck out-of-memory daemon can look busy too, so "Never stop busy ones" was rejected.
- Never stop an ancestor of the IDE process (runIde's Gradle daemon is one while developing).
- Branch switch: pop-up with the memory held; "Always do this" turns on auto-stop, with Undo. Muting: Studio's notification settings, group "BuildMedic branch switch". Studio passes "HEAD" as the branch name for a new-branch checkout, so the pop-up doesn't show it.

## Step 4: measured Gradle defaults (Gradle 8.13 and 9.9.4, 32 GB Mac)

| gradle.properties | Gradle heap | Metaspace |
|---|---|---|
| `org.gradle.jvmargs` unset | 512 MB | 384 MB |
| set without `-Xmx` | Java default, ¼ of RAM (8 GB here) | no limit |
| `-Xmx…` set | as set | no limit unless set |

Kotlin daemon copies Gradle's jvmargs when `kotlin.daemon.jvmargs` is unset. Advisor flags: total limits over RAM, over 85% of RAM, missing `-Xmx`, Kotlin copying a ≥2 GB Gradle limit, user-level value replacing the project's. Suggestions are fixed shares of free RAM (Gradle ½, Kotlin ¼, Metaspace 1 GB): a starting point, not tuned for 1000+ module projects.

## Seen for real so far (step 1)

- Kotlin daemon "Not enough memory" → fallback to in-process compile → Gradle daemon `Java heap space`. Our own plugin build at the 512 MB default. One failure, two causes: the explainer must report the chain, not just the last line.
- `Cannot lock Build cache ... already locked by this process` on Gradle 9.9.4: fixed by `./gradlew --stop`.
- Kotlin daemon inherits Gradle's `-Xmx` when `kotlin.daemon.jvmargs` is unset (seen in `ps`).
- `2 incompatible Daemons could not be reused` printed when jvmargs differed.
- Every out-of-memory failure left a 650–750 MB `java_pid*.hprof` heap dump in the project folder. The explainer should mention it and offer to delete it.
- A daemon that ran out of memory during sync didn't exit: it kept the shared `~/.gradle/caches/journal-1` lock, so an unrelated build (other Gradle version) failed with `Timeout waiting to lock journal cache ... Owner PID: N`. The error names the owner PID, so the explainer can say which process to stop.
- That wedged daemon ignored SIGTERM. Step 3's stop button must fall back to a forced stop (SIGKILL) after a short wait, and say so.
- Step 2 UX: our Build window entry is listed last and Studio selects its raw error first, so we also show a sticky pop-up. Buttons must not close the pop-up.
- A Gradle client freezes if its stdout pipe closes early: our own scripts must never truncate Gradle output with `head`.

## How we force failures for testing

| Failure | How |
|---|---|
| Gradle heap | `org.gradle.jvmargs=-Xmx512m` (lower if needed) |
| Metaspace | `-XX:MaxMetaspaceSize=96m` |
| Kotlin daemon | `kotlin.daemon.jvmargs=-Xmx64m` |
| Disk full | Small disk image (`hdiutil create -size 300m`), build into it: safe, no real disk filled |
| Lock | Two builds at once from Studio and terminal with different JDKs |
| Second daemon | Terminal build with a different `JAVA_HOME` from Studio's |
| System out of RAM | Hard to force safely; rely on captured logs + testers |

## Step 5 decisions

- Delete or Trash depends on what it is: rebuildable things (caches, logs, heap dumps) are deleted for good; user data (old Studio settings, old Studio apps, emulators) goes to the Trash, and we say space only frees once it's emptied.
- Logs of running daemons aren't offered: the daemon holds the file open, so deleting it frees nothing.
- Ticked by default only when it's safe and cheap: Gradle versions unused for 14 days (never the open project's), leftover module folders that hold only build output. Shared downloads, project build output and emulators are never pre-ticked.
- Anything in Gradle's own folders stops the Gradle and Kotlin daemons first, and nothing is removed while a build is running.
- Emulators go to the Trash. Running ones aren't offered. Folders Device Manager doesn't list are shown as "not in Device Manager" (a manual 11 GB backup on the dev Mac).
- Entries under 1 MB are hidden.

## Step 6: cleanup reminder

- On project open, after an Android Studio update or 4 weeks since the last check, BuildMedic scans in the background.
- A pop-up appears only if at least 1 GB of ticked (safe) items is found. "Review in Disk Tab" opens the results; nothing is removed from the pop-up.
- Silent on the very first run. One check per period across all open projects. Off switch: "Don't Remind Me" or the tick box in the Disk tab.
- Tested by faking an older Studio build in the sandbox settings plus a 1.1 GB dummy old-Studio folder, then removing it through the Disk tab.

## Step 7: big-project test

Generated with `tools/bigproject.py` (our own stand-in for the archived Android Studio Poet): 300 Android library modules, 6,000 Kotlin files, memory settings left at Gradle's defaults.

| | Result |
|---|---|
| Sync at Gradle's default 512 MB | Failed in 20 s: "Gradle build daemon has been stopped: since the JVM garbage collector is thrashing" |
| Sync at 2 GB (BuildMedic's suggestion) | Worked, 35 s |
| Full build, 8,733 tasks | Worked, 2 min 26 s |
| Disk scan with 301 build folders | About 3 s |

- New failure seen for real: on big projects Gradle stops its own daemon for GC thrashing before any `OutOfMemoryError`. In Studio only that line reaches the issue checker (the console warning above it doesn't), so the explainer now treats "garbage collector is thrashing" as Gradle out of memory. Kept as a fixture.
- UI fixes from the test: the failure pop-up closes once "Stop daemons" is pressed (the result pop-up takes over); the Disk tab wraps all its text at any panel width (a form layout and a plain label both stopped the tab from narrowing).
- Still to do: testers on a large real project.

## Step 8: publish (2026-12-12)

- **Personal file first.** Memory fixes point at `~/.gradle/gradle.properties` (this Mac only). Gradle reads it over the project's file, and its `org.gradle.jvmargs` replaces the project's whole line (nothing merges), so suggested lines carry over the project's other options. The project's file only gets a team minimum (`-Xmx2g -Dfile.encoding=UTF-8`) when it sets nothing.
- **Secrets.** Opening the personal file asks first (it often holds publishing passwords and signing keys); "Copy line" is the main action.
- **macOS only, checked at runtime.** Studio has no `com.intellij.modules.os.mac` module to depend on (the verifier can't resolve it), so on other systems the tool window says "macOS only" and the hooks do nothing.
- **Verifier:** Compatible with AI-261.26222.65, 16 uses of experimental API (BuildIssueChecker and friends). A Studio update could change those.
- **Icon:** curly braces around a first-aid cross in Android green (#3DDC84) and navy (#073042). No robot: Google's brand rules keep it out of other logos.
- **Released:** source public at github.com/wytlight/BuildMedic (commits use the GitHub noreply address); 0.1.0 uploaded to the JetBrains Marketplace, waiting for JetBrains' review (up to 2 business days).

## 0.1.1 (in progress)

- **Seen for real:** 300 modules at the default 512 MB, the Gradle daemon wrote a heap dump into the project folder, then sat at 700% CPU for 10 minutes without failing. Killed, it only reports "daemon disappeared", which 0.1.0 blamed on the Mac's memory. Now a fresh `java_pid<id>.hprof` whose id matches a Gradle daemon log means "Gradle out of memory". BuildMedic still can't speak up while Gradle hangs, only once the build ends.
- **Dumps are only written** with `-XX:+HeapDumpOnOutOfMemoryError`: on by default, lost once `org.gradle.jvmargs` is set without it. Those builds still get the old message.
- **One source for limits:** the pop-up and the Memory settings tab both use `ConfigAdvisor.suggest`.
- **Tool window button:** Studio colours it blue only when something in the panel has focus, so the Memory settings tab is now focusable. Icon is 16x16 plus `@20x20`, light and dark; no icon mapping needed. Colours must sit on each `<path>`, not on `<svg>`: Studio only turns those white on the blue button.
- **Dependable out-of-memory for testing:** `ByteArray(1_500_000_000)` in testbed's build script with the 1 GB limit. Very low `-Xmx` values tend to hang in Studio instead of failing.

- **0.1.0 was sent back by the Marketplace**, so 0.1.1 is the first public version. We verified only against Studio 2026.1, but the open `untilBuild` promises later ones too. `GradleIssueData` became an interface in 2026.2, which breaks plugins compiled against the 2026.1 class. `FailureData` now reads it by method name. It also prefers 2026.2's `getFailure()`, because `getError()` there can turn an `OutOfMemoryError` into a plain `RuntimeException`.
- **Verify against new releases too:** `verifyPlugin` now includes the newest IntelliJ release (2026.3.1 for 0.2.0); add `-PverifyPreview=<build>` for a preview. On 263.9005.22 our local run also reports `BranchChangeListener` as unresolved. The Marketplace's own run didn't, and it loads fine in the real 2026.3, so it's treated as a false alarm.
- **Run for real** with a forced out-of-memory sync: Studio 2026.1.4, IntelliJ 2026.2.6 and the 2026.3.2 preview.

## Seen for real (step 5a)

- A binary `Info.plist` in /Applications broke a strict UTF-8 read and the scan hung silently. Metadata files are now read as raw bytes, and scan errors show in the Disk tab.
- First real clean-up on the dev Mac: freed 1.8 GB (AndroidStudio2026.1.3 caches and logs, 34 stopped daemon logs) and moved 3 MB of old settings to the Trash.

## 0.2.0: lessons from a very large app (one release, phase by phase)

Found on a 48 GB Mac building an app with hundreds of modules: Gradle 20 GB worked; 10 GB failed in D8 dex merging (`GC overhead limit exceeded`, only in the daemon log; the client said "Could not receive a message from the daemon"); 16 GB runs vanished silently because `-XX:+ExitOnOutOfMemoryError` was set. Builds ran from the Terminal, so BuildMedic saw none of them. Its Memory settings tab told the user to go from 20 GB down to 16 GB, cut Metaspace from 2 GB to 1 GB and wrote both `-Xms2g` and `-Xms6g` into one line. The user lost their earlier personal line (user-level gradle.properties isn't in Git).

0.1.1 has no other users yet, so everything ships together as 0.2.0, then gets tested on a large real project.

1. **Memory advice.** Warnings from the start ("Worth a look"); new numbers only with evidence. A limit is lowered when the total doesn't fit (over 85% of RAM), and raised only after a build ran out of memory at that limit (remembered app-wide, last 20), as far as still fits: the formula's number or 1.5x, whichever is higher. No fixed 16 GB ceiling for Gradle. An unset Kotlin limit is a warning, not a number (it copies Gradle's). The failure pop-up names the same limits as the tab, and the tab refreshes when a failure is recorded. Your own flags win over the project's by flag name (no `-Xms2g -Xms6g`); your Metaspace limit is kept. New "Worth a look": `ExitOnOutOfMemoryError` without `HeapDumpOnOutOfMemoryError` hides out-of-memory errors.
2. **Failure explanations.** "Daemon disappeared" with `ExitOnOutOfMemoryError` set = out of memory. "Could not receive a message from the daemon" → read the daemon log for the real error. "No connected devices!" in one line. Wording for limits above the suggestion.
3. **Terminal builds.** While Studio is open, notice failed builds in Gradle daemon logs (each log names the project folder per build: `Build{... currentDir=...}`), and show the same pop-up. Measured: the daemon log holds Gradle's whole failure report ("FAILURE: Build failed", "What went wrong", "BUILD FAILED") for Terminal and Studio builds alike, then "The daemon has finished executing the build." Logs are followed every 3 s from their end (older failures are history). A build is reported when its report ends, on the first out-of-memory line (a stuck daemon never finishes), or when its daemon is gone mid-build. Studio's own failures are claimed by the issue checker; the watcher waits 10 s and skips a project Studio just reported. Seen in the sandbox: a Terminal out-of-memory build was diagnosed about 18 s later, and a Studio sync failure got one pop-up, not two.
4. **Settings history.** Dated copies of the memory keys of the personal gradle.properties when they change (only `KEYS`, never other values), with Copy line: checked every 3 s while Studio is open (file date), kept app-wide, last 30. "Earlier Gradle runs": per daemon log, the start flags (first line: `jvm opts: [...]`, minus the locale and encoding flags Gradle adds), projects, builds that worked or failed (`BUILD SUCCESSFUL` / `BUILD FAILED`, `CONFIGURE ...` for syncs), out of memory, or stopped mid-build. Whole logs are read once per size, in the background, 10 newest.
5. **Disk tab.** Each row: what it is (a Gradle version names its folders, `wrapper/dists` and `caches/<v>`), then "If you remove it: deleted for good / moved to the Trash. You lose: …". Projects using a Gradle version = the wrapper version of Studio's recent projects (`options/recentProjects.xml`, `$USER_HOME$` filled in, missing folders dropped), open projects, and folders the daemon logs show built in the last 30 days (catches Terminal-only projects). A version in use is never pre-ticked and shows "Used by N projects ▸", opening to each folder with Show in Finder. A version no known project uses says how BuildMedic looked, since a project it can't see may still need it. Old daemon logs no longer pre-ticked: they're the evidence for 2 and 4. Checked on this Mac: 8.13, 9.7.1 and 9.9.4 each matched to their projects, none ticked.
6. **Running Gradle processes.** New "Gradle processes" tab, refreshed each time it's opened. Per Gradle daemon: version, memory in use and limit, process id, "Building <project> since …" or "Idle since …. Last built <project>" (from the log's last 8 MB: the last `Received command: Build{...}` with no "finished executing the build" after it), and every project in that stretch of log with Show in Finder. Gradle's log never says who asked for a build, so "Started by VS Code / Android Studio" appears only when the daemon runs on that app's own Java; otherwise nothing is guessed. Kotlin daemons listed separately as shared. Tick any, Stop Selected; a busy one still gets the "Stop All / Only the Idle Ones" question. Checked on this Mac: VS Code's Gradle and Kotlin daemons recognised as VS Code's.
7. **Release 0.2.0**, then update and test on a large real project. Built and checked: 69 tests pass; compatible with Studio 2026.1; against IntelliJ 2026.3.1 the only problem is the known `BranchChangeListener` false alarm (see 0.1.1). The 14 experimental-API notes are the Build window issue API, unchanged since 0.1.0. The zip holds only plugin-0.2.0.jar and core.jar, nothing private.

## 0.2.1

Compared against a typical manual disk-space checklist for mobile developers: BuildMedic covered every Android and general step it can, except that the "Disk full" pop-up explained the failure without a way to the fix. It now has **Open the Disk tab**, which opens the tab and starts a scan, and the fix text names what the Disk tab finds. Checked in the sandbox: a sync forced to fail with "No space left on device" was diagnosed as Disk full by 0.2.1. Not covered, by design: Xcode and simulators, building only some modules, removing macOS apps.

## 0.3.0: the rest of a typical mobile-developer cleanup checklist (one release, phase by phase)

1. **Emulators without losing the Google sign-in.** Per emulator in Device Manager, gentlest first, kept together:
   - "quick-start snapshot" (`snapshots/default_boot`, saved on closing): deleted, pre-ticked. Sign-in, apps and data aren't in it; the next start is a full boot.
   - snapshots saved by name: Trash, unticked.
   - "wipe data": everything Android Studio's own Wipe Data removes (all but `AvdManager.isFoundationalAvdFile`: config.ini, sdcard.img, user-settings.ini, boot.prop, environments, environment.ini, userdata.img). Trash, unticked, and it says it signs the emulator out of Google.
   - the whole emulator: Trash, unticked.
   Ticking one row unticks overlapping ones. Cleanup refuses any file of an emulator that started after the scan (removal had the same gap).
   Seen in the sandbox: wrapping text in a row of links (`Ui.row`) was squeezed into a narrow column (the "Used by" project folders since 0.2.0, the Gradle processes tab, the new emulator row): now `Ui.textAndLink`. And the Disk tab opened scrolled to the bottom after a scan: each read-only text area scrolled its caret into view once laid out; their caret no longer scrolls.
   Running emulators get their own section: storage free inside, and **Clear app caches** (`adb shell pm trim-caches 1000G`, no root needed; apps, data and sign-in stay).
   Tested on a temporary Android 14 emulator: its storage can't be grown after creation. A bigger `disk.dataPartition.size` (the emulator rewrites config.ini as `disk.dataPartition.size = <bytes>`) and even a bigger disk image (`qemu-img resize`) left /data at its first size, because Android encrypts it on disk; the data survived each try. Below the system image's own size (6 GB there) the setting is ignored. So the whole-emulator row advises plenty of Internal storage when creating one: it only takes Mac disk as it fills. Checked on this Mac: 3 quick-start snapshots of 1.9 to 2.6 GB, ticked.
2. **Shortcuts and an Emulators tab.** Tools > BuildMedic (also in Find Action): Free Disk Space…, Stop Gradle and Kotlin Daemons… (asks first, as the Memory tab's link does), Show Gradle Processes, Show Emulators. No default keyboard shortcuts and no toolbar buttons: people add their own in Settings > Keymap or the toolbar's customise menu.
   A status bar item shows free disk space, refreshed every 30 seconds: orange under 15 GB, red under 5 GB; clicking it opens the Disk tab and scans. Right-click the status bar to hide it.
   The **Emulators** tab lists each emulator in Device Manager with its size, last use and Show in Finder, then the same rows as the Disk tab, each with its own link: Delete… (quick-start snapshot), Move to Trash… (saved snapshots), Wipe Data… and Remove… (both marked as dangerous). Each one asks first, with what you lose. Running emulators come first with Clear app caches; leftover folders last. It measures again each time the tab is opened. The Disk tab keeps its emulator rows.
3. **Biggest folders in ~/Library**, read-only, with Show in Finder.
   At the end of the Disk tab, "Biggest folders in Library (look only)": up to 10 folders of 1 GB or more, biggest first, each with Show in Finder. Only Developer, Caches, Application Support, Android and Logs are measured, one level down (`du -k -d 1`), skipping Contacts' folders (`-I AddressBook -I CallHistoryDB`): other apps' containers, Mail and Messages are left out so measuring never brings up a macOS permission prompt. None appeared in the sandbox.
4. **Xcode**, only when installed: DerivedData, iOS DeviceSupport, unavailable simulators, other Xcode apps.
   A new "Xcode" category in the Disk tab:
   - DerivedData folders whose project (WorkspacePath in their info.plist) is confirmed gone: deleted, ticked. A project macOS won't let Studio check (Documents, Desktop, Downloads) counts as still there. All other DerivedData (command-line builds, shared caches): one unticked row. Both say a running build fails, so close Xcode first.
   - Each `* DeviceSupport` version: deleted; ticked when unchanged for 90 days.
   - Simulators Xcode can no longer start (`xcrun simctl list devices unavailable`): one ticked row, removed with `xcrun simctl delete unavailable`, not by deleting files (a new `run` field on a cleanup item). Only asked when `xcode-select` points at an Xcode app, so a Mac with only Apple's command-line tools never gets an install prompt.
   - Other Xcode apps: Trash, unticked; never the one `xcode-select` points at, nor a running one.
   Checked read-only on this Mac: 18.5 GB of build data for 5 moved projects (ticked), 12.3 GB for the rest, 5.7 GB of recent device support (unticked); no unavailable simulators or other Xcode apps.
5. **Reminder after Xcode updates.** On project open, the version of the Xcode `xcode-select` points at (version.plist: "27.3 (27C47)") is compared with the one seen last time; a change brings the cleanup reminder, "Xcode was updated, so its old build data and device files can go", under the same rules as after a Studio update (only when at least 1 GB can go safely). Xcode seen for the first time, or removed, isn't an update. Checked in the sandbox by setting the last-seen version to 27.2: the reminder offered 24.9 GB.

### 0.3.0 test round, before release

Run for real, each with the testbed project: Android Studio 2026.1 (built against), 2026.2.3 (newest stable), 2026.3.1 RC, and IntelliJ IDEA 2026.2.6 and 2026.3.2. In each: Tools > BuildMedic and its four items, Find Action, the status bar item and its click, the Emulators, Disk (with the Xcode section) and Gradle processes tabs. All worked.
- IntelliJ doesn't ship the Android plugin turned on, so BuildMedic waits until it's installed; 2026.3.2 also needs Android Design Tools. The Marketplace installs both. For a local run, `compatiblePlugins(listOf("org.jetbrains.android", "com.android.tools.design"))` in a `runIde` task.
- Status bar colours checked by raising both limits in a throwaway build: orange and red are readable in the dark and light themes.
- On a temporary emulator from the Emulators tab: Delete… (quick-start snapshot), Move to Trash… (a saved snapshot), Wipe Data… (only config.ini and userdata.img stayed, and it then booted fresh) and Remove…. Each was undone by the Trash or a new boot.
- Fixed during the round: each question now names the emulator once ("Wipe the data of <emulator> (843 MB)?" instead of repeating the row's title), and rows under 1 MB (an empty quick-start snapshot) are hidden.
- `verifyPlugin` now checks IntelliJ 2026.3.2 and Android Studio 2026.2.3 as well as 2026.1: both Studios compatible; IntelliJ only reports the known `BranchChangeListener` false alarm (see 0.1.1), and the plugin loaded fine in the real 2026.3.2. 75 tests pass.
- For real on this Mac, from the Disk tab with only the Xcode "projects that no longer exist" row ticked: freed 18.1 GB (5 DerivedData folders, each pointing at a project path that was confirmed gone). The current copy of the same app has its own DerivedData folder, keyed by its new path, and it stayed.
