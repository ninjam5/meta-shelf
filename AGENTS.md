# AGENTS.md - QuestShelf

This file is the entry point for AI coding agents. Read it fully before you change anything.
Depth lives in `docs/ARCHITECTURE.md`. The owner's on-device test list is `docs/HEADSET-TESTING.md`.
`README.md` is written for humans; when it and the code disagree, the code is right.

## 1. What this project is

QuestShelf is a Kotlin + Jetpack Compose Android app that runs on a Meta Quest headset as a normal
2D panel. It shows a library of titles read from a catalog JSON file, searches it, downloads APK and
OBB files (with resume), installs them through Android's PackageInstaller, and has a storage manager
(what uses space, delete downloads, uninstall apps). It also has **archive mode**: remove a game but
keep its saves, so reinstalling it brings them back. Archive mode is optional and needs a one-time
setup with a PC (see "Archive mode setup" in `README.md`); everything else works without it.

- Package `dev.questshelf`. Source `app/src/main/java/dev/questshelf/`, tests
  `app/src/test/java/dev/questshelf/`. Single Gradle module `:app`; minSdk 29, targetSdk 34,
  compileSdk 36 (`app/build.gradle.kts`). Not a git repository.
- No database. State is in memory (`StateFlow`), one `SharedPreferences` file (`data/Settings.kt`),
  a cached catalog, the archive records (`filesDir/archive/archived.json`), the helper's key
  (`filesDir/helper/`), and files on disk.

### Scope decisions you must respect

- **The game library source is deliberately not built.** The app reads a catalog JSON from a URL the
  user types in Settings, or a bundled demo catalog of open-source apps
  (`app/src/main/assets/demo_catalog.json`). The owner may later connect their own cloud folder of
  games they own. `CatalogSource` (`data/CatalogSource.kt:17`) is the plug-in point. **Ask the owner
  before choosing or building any library source.**
- **Archive mode exists but has never run on a headset.** It is built on `pm uninstall -k` run
  through a loopback ADB connection (`privileged/`, `archive/`). Research:
  `docs/research/archive-mode.md` (do not edit). Restore is a normal reinstall, not a special
  step. Deliberately left out: silent installs, Shizuku, wireless-debugging pairing,
  `WRITE_SECURE_SETTINGS`, bulk archive. Do not add them without asking the owner.

## 2. Hard rules: never do these

1. **Never add a connection to pirated-game sources or mirrors**, in code, catalogs, demo data, docs
   or tests. Allowed sources: the owner's own files and free/open-source titles.
2. **Never claim on-device behaviour works unless you ran it on a headset or emulator in this
   session.** Nothing has ever been run on a device. Tests on this PC, including those against the
   fake ADB server (`privileged/FakeAdbd.kt`, `DadbLinkOpenerTest`), are **not** on-device
   verification; say "unit/PC test" in your report.
3. **Never get to green by deleting, ignoring, `@Ignore`-ing or weakening a test, skipping Gradle
   tasks (`-x`), editing the build to hide a failure, or changing the environment.** Find the cause.
   `scripts/verify.ps1` fails on skipped tests on purpose.
4. **Never weaken an input-safety check** in section 5 without tests proving the replacement is at
   least as strict.
5. **Never write stubs, `TODO()` bodies, placeholders, commented-out code, or test-only shortcuts in
   production code** (for example debug-only bypasses of a check).
6. **Never add a dependency or bump a version** without stating the need in your report. Versions
   are pinned on purpose (section 3). `dev.mobile:dadb` was added for archive mode; the reason and
   its two excludes are in `app/build.gradle.kts`.
7. **Never swallow an error that matters.** Failures reach the user as UI state (a `TaskState.Failed`
   message, a `Banner`, a dialog, or `Notices`). `runCatching` that discards a failure is only for
   genuinely optional work (an icon, closing a connection); say why in a short comment.
8. **Nothing may reach the privileged shell except through a `ShellCommand` factory** (section 5).
   No `Runtime.exec`, `ProcessBuilder`, string-built command, or second shell path anywhere. No
   screen may hold a `PrivilegedShell`.
9. **The ADB key never leaves private storage and is never logged.** It lives only in
   `AdbKeyStore`'s folder (`filesDir/helper/`). Do not print, show, export, copy, put in a notice or
   exception message, or write it to shared storage. The app has no logging calls today; do not add
   any that could include key material or full shell output.
10. **UI text about archive must not promise that saves are safe.** Say what was done and what was
    checked; where something was not confirmed, say so. Words like "safe", "guaranteed", "always
    restored" are not allowed.
11. **Text that describes an archived game's record must come from the functions in
    `archive/ArchiveText.kt`** (`archivedSections`, `archivedStatusLabel`, `archivedDetailLine`,
    `archivedNotes`, `notInCatalogText`, `removedUnconfirmedText`, `archivedSummary`). They word a
    confirmed record (`keptConfirmed`: Android listed the package as uninstalled with data kept) and
    an unconfirmed one differently ("Archived, saves kept" vs "Removed, saves not confirmed"), so the
    two can never be worded alike. Do not write a second wording in a screen. A new place that
    describes an archived game takes the record and calls one of these (add a function there, with a
    test in `ArchiveTextTest.kt`, if none fits).
12. **System settings screens are opened only through `openSystemScreen(context, services,
    SystemScreen.X)`** (`ui/Common.kt:170`). No screen calls `startActivity` for a settings intent
    itself. A failure becomes a notice with an `adb` alternative (`systemScreenProblem`, `:154`). A
    new settings screen means a new `SystemScreen` entry, its problem text, and a test in
    `ui/SystemScreenTextTest.kt`.
13. **Never add a feature that needs a new Android permission or sends data somewhere new without
    asking the owner.** `AndroidManifest.xml` is part of the contract.

## 3. Environment and build facts (Windows 11; shells are PowerShell and Git Bash)

- Command-line builds need Java 17+. The system Java is version 8 and fails. Android Studio's bundled
  JDK is `C:\Program Files\Android\Android Studio\jbr`. The scripts in `scripts/` pick it
  automatically (`scripts/common.ps1`: keep `JAVA_HOME` if it is Java 17+, else use that folder).
  When you call `gradlew.bat` yourself, set `JAVA_HOME` in the shell session first. Do not change it
  permanently or edit Gradle files to work around it.
- Android SDK: `E:\AndroidSDK` (`local.properties`, git-ignored; leave it alone).
- Gradle wrapper 9.4.1; always use `gradlew.bat`.
- Dependency versions are pinned on purpose to match **Kotlin 2.2.10** and **Android Gradle Plugin
  9.2.1** (`build.gradle.kts`, `app/build.gradle.kts`). AGP 9 has Kotlin built in, so there is no
  `kotlin-android` plugin; only the `compose` and `serialization` plugins. Newer library versions
  were avoided because they may need a newer Kotlin. On a Kotlin metadata or version error, read it
  and pick a compatible version; do not simply upgrade, and tell the owner.
- Test-only dependencies: JUnit, MockWebServer, compose `ui-test-junit4`, Robolectric 4.18.1,
  Roborazzi 1.82.0 (library only, no Gradle plugin).
- Only `material-icons-core` is a dependency; other icons are drawn in `ui/QuestIcons.kt`.
- `usesCleartextTraffic="true"` is intentional (catalog served from a PC on the home network).

## 4. Where to work

| I want to... | Go to |
| --- | --- |
| Change the catalog model or its validation | `data/Catalog.kt`, `data/CatalogSource.kt` (`parseCatalog`, `sanitizeCatalog`), `CatalogTest.kt` |
| Add a new kind of library | Implement `CatalogSource` in `data/`, wire in `CatalogRepository.sourceFor` (`data/CatalogRepository.kt:108`). **Ask the owner first** |
| Load, cache, refresh the catalog | `data/CatalogRepository.kt` (`refresh` is latest-wins), `CatalogRepositoryTest.kt` |
| Change search ranking | `search/SearchIndex.kt`, `SearchIndexTest.kt` |
| Change downloads (resume, checksum, retry) | `download/FileDownloader.kt` (one file), `tasks/GameTaskManager.kt` (`downloadAll`) |
| Keep downloads alive in the background | `download/DownloadService.kt` (holds locks and a notification only) |
| Change the install flow and system prompt | `install/ApkInstaller.kt` (`ApkInstaller` and `InstallStatusReceiver` in one file) |
| Change how OBB files are placed | `install/ObbInstaller.kt` |
| Change what counts as installed | `install/InstalledApps.kt` |
| Change a task state or the whole job | `tasks/GameTaskManager.kt` (read `docs/ARCHITECTURE.md` section 4 first); install failure wording `tasks/InstallMessages.kt` |
| Change storage measuring or deleting | `storage/StorageRepository.kt` |
| Change any path check | `util/SafePaths.kt` (the only containment check) |
| Change archive steps, records, reconciliation | `archive/ArchiveManager.kt`, `archive/ArchiveStore.kt`, `ArchiveManagerTest.kt` |
| Change archive wording or restore rules | `archive/ArchiveText.kt` (rule 11), `ArchiveTextTest.kt`; the two confirmation dialogs in `ui/StorageScreen.kt` (`archiveDialogText`, `deleteKeptDialogText`) |
| Add a button that opens a system settings screen | `SystemScreen`, `systemScreenProblem`, `openSystemScreen` in `ui/Common.kt:145-182` (rule 12) |
| Add or change a shell command | `privileged/ShellCommand.kt` (factory + answer parser) and `ShellCommandTest.kt`. Section 5 and rule 8 |
| Change helper connection or advice text | `privileged/AdbShellHelper.kt`, `AdbShellHelperTest.kt`; real ADB only in `privileged/DadbLinkOpener.kt` |
| Change the ADB key | `privileged/AdbKeyStore.kt`, `AdbKeyStoreTest.kt` |
| Change a screen | `ui/LibraryScreen.kt`, `GameDetailScreen.kt`, `DownloadsScreen.kt`, `StorageScreen.kt`, `SettingsScreen.kt`; shared pieces (task buttons, progress, banners, theme, `statusOf`) `ui/Common.kt`; navigation and notice bar `ui/AppRoot.kt` |
| Give a screen something new to read or call | Add it to `AppServices.kt` **and** to `app/src/test/.../screenshots/FakeServices.kt` (section 7, rule 4) |
| Show a message that has no other place | `Notices.kt` (`Notices`, `launchReporting`, `uninstallProblem`) |
| Wire a new long-lived object | `AppContainer` in `QuestShelfApp.kt:68` (no DI framework; order matters, see ARCHITECTURE section 1) |
| Change permissions, service, receiver, window | `app/src/main/AndroidManifest.xml` |
| Change number, date formatting | `util/Format.kt` |
| Change the screenshots | `ui/` code, then `scripts/screenshots.ps1`; harness `app/src/test/.../screenshots/ScreenshotTest.kt` |
| Change docs | `AGENTS.md`, `docs/ARCHITECTURE.md`, `docs/HEADSET-TESTING.md`; `README.md` is kept current for the owner; `docs/research/` is not edited |

Not present: a database, DI, navigation library, instrumented (`androidTest`) tests, CI, a release
signing config.

## 5. Input-safety checks that must not be weakened

Catalog contents are untrusted. Their strings become file paths, package names and (for archive)
shell commands, and some code deletes things. Changing anything below needs tests in the same change,
including the hostile input.

**Catalog and paths**

| Where | What it defends against |
| --- | --- |
| `data/Catalog.kt:79-83` `PackageNames.isValid` | The **one** package-name rule, used by `Game.isValid` and by every shell command (`privileged/ShellCommand.kt:69`) and by `ArchiveStore` (`:84`, `:130`). Do not write a second regex. No space, quote, `/`, `..`, `-`, `$`, `;`, backtick or newline can pass. |
| `data/Catalog.kt:52-64` `Game.isValid` | Blank id/title, bad package name, files that fail `RemoteFile.isValid`, duplicate file names (case-insensitive), names clashing with working names `<name>.part` / `<name>.tmp`. |
| `data/Catalog.kt:111` `RemoteFile.isValid` | Only http/https URLs and non-negative size. |
| `data/Catalog.kt:96-104`, `:114` `RemoteFile.fileName` | One safe path segment (no `/`, no leading dot, never blank). |
| `data/Catalog.kt:42`, `:67` `Game.safeId` | Folder name for a game's downloads: one plain segment, no leading dot. |
| `data/CatalogSource.kt:57-81` `sanitizeCatalog` | Resolve links, then drop invalid entries, duplicate ids, and games whose folder (case-insensitive) is taken. Used for fresh catalogs **and** the cached copy (`data/CatalogRepository.kt:128`). |
| `util/SafePaths.kt:19-39` `isSingleSegment`, `childOf` | The single containment check (single segment, canonical parent equals canonical root). Used wherever a name becomes a written or deleted path: `install/ObbInstaller.kt:28,33,56,61`, `tasks/GameTaskManager.kt:113,117,196`, `storage/StorageRepository.kt:111`. |
| `storage/StorageRepository.kt:109-129` `deleteLeftover` | Deletes only a direct child of `Android/obb`; refuses while the installed list is empty or the package is installed; reports why. |
| `storage/StorageRepository.kt:147-153` | Leftover listing is empty until the installed list has loaded. |
| `tasks/GameTaskManager.kt:195-204` `deleteDownloadFolder`, `:153-165` `cancel` | Direct child of the download root only; failures are reported, `cancel` keeps the task as `Failed` if files remain. |
| `install/InstalledApps.kt:62-63` | System apps and QuestShelf itself are left out of the list the Storage screen can uninstall or archive. |
| `download/FileDownloader.kt:75-87` | A file reaches its final name only after size and optional SHA-256 checks; a wrong checksum deletes the part file and fails for good. Resume data lives in `<name>.part`. |
| `download/FileDownloader.kt:127-133` | 4xx (except 408/429) is permanent, not retried. |
| `install/ApkInstaller.kt:93` | Session bound to the catalog's package name; the system rejects another package. |
| `install/ApkInstaller.kt:53-55` | Install refused if a downloaded APK is missing. |
| `install/ObbInstaller.kt:51-102`, `putBack` `:111-123` | New OBB goes to `<name>.tmp` and is swapped in with one atomic rename; the old file survives any failure before that, and a download moved into `.tmp` is put back (or left as `.tmp`) if the swap fails, never deleted. |
| `tasks/GameTaskManager.kt:254-266` | Refuses a download without enough free space when sizes are known. |
| `ui/StorageScreen.kt:330-388` | Every delete, uninstall or archive action asks for confirmation first. |

**Privileged shell (archive helper)**

| Where | What it defends against |
| --- | --- |
| `privileged/ShellCommand.kt:15` | Private constructor. The only commands that can exist are the six factories (`:36,40,49,55,59,63`: `uninstallKeepingData`, `uninstallFully`, `listPackages`, `folderExists`, `removeFolder`, `identity`). No factory takes free text. |
| `privileged/ShellCommand.kt:66-76` `path`, `pkg`, `user` | Package names must pass `PackageNames.isValid`; user id must be a non-negative `Int`; the only paths are `/sdcard/Android/obb/<pkg>` and `/sdcard/Android/data/<pkg>` (`SharedFolder`, `:26`). |
| `privileged/ShellCommand.kt:94-129` `ShellAnswers` | Strict parsers: "Success" only on exit 0 with a line exactly `Success`; exact package match; folder exists only if `ls` printed exactly the path; anything else is `null` (unknown), never a guess. |
| `privileged/AdbShellHelper.kt:126-136` `openAndCheck` | `Connected` only after `id` shows uid 2000 (shell); anything else is refused and closed. |
| `privileged/PrivilegedShell.kt:37-53`, `QuestShelfApp.kt:97-100` | Only `ArchiveManager` gets the `PrivilegedShell`. `AppServices.helper` is a `HelperController` (connect/disconnect/state), wrapped by delegation so a screen cannot cast it back. |
| `ui/` imports | No file under `ui/` may import anything from `privileged/` except `HelperState` (`SettingsScreen.kt:37`, `StorageScreen.kt:70`). No screen can run a command. Check with a search before finishing UI work. |
| `archive/ArchiveStore.kt:86-89`, `:162-163` | Records with an invalid package name are dropped on load (reported once, the original kept as `archived.json.unreadable`); icon file names only for valid packages. A tampered file cannot smuggle text into a command or path. |
| `archive/ArchiveManager.kt:195-318` `archiveLocked` | **Order of the archive steps** (below). |
| `archive/ArchiveManager.kt:347-398` `deleteKeptDataLocked` | Full uninstall only for a finished record whose app is **confirmed not installed** (`:353-360`); refuses if installed again or unknown. |
| `privileged/AdbKeyStore.kt:15-56` | Key in the app's private folder; written under temp names then moved, private key last. |

The archive steps, in order, and what must be confirmed before anything is deleted
(`archive/ArchiveManager.kt:191-318`):
1. Package is in the user-installed list, valid, and not QuestShelf (`:196-201`).
2. Helper is `Connected` (`:204`).
3. Details read, icon saved (optional), `Android/data` folder checked **before** (`:207-241`).
4. Record saved as **unfinished** before the app is touched (`:243-248`).
5. `pm uninstall -k`; anything but a clear `Success` drops the record and stops (`:252-256`).
6. Verify: not listed as installed, **is** listed as kept (`pm list packages -u`), `Android/data`
   checked again (`:258-284`). Installed, or not kept, drops the record. Unreadable checks finish an
   **unconfirmed** record and **stop with no further delete**.
7. Only now `rm -rf Android/obb/<pkg>`; failing here is not fatal (`:286-294`).
8. Record finished, lists refreshed (`:296-309`).
Do not reorder these, do not delete anything before step 6 passes, and do not run a full uninstall
anywhere except `deleteKeptData`.

## 6. How to build and check your work

Run from the project root in PowerShell.

```powershell
.\scripts\verify.ps1          # the full check; exits non-zero on failure
.\scripts\screenshots.ps1     # re-render UI screenshots into docs\screenshots\
```

- `scripts/verify.ps1` runs `:app:testDebugUnitTest :app:assembleDebug :app:lintDebug` with
  `--continue`, then fails on: Gradle failure, no test results, failed tests, **skipped or ignored
  tests**, no screenshot tests, fewer PNGs than screenshot tests, no APK, no lint report, lint
  errors. It prints a summary ending in `RESULT: OK` or `RESULT: FAILED` with reasons. Quote that.
- `scripts/screenshots.ps1` re-renders only the screenshot tests (`--rerun`) into `docs/screenshots/`
  (14 PNGs today). After a UI change **open and look at the affected images**; a green build says
  nothing about layout.
- Single pieces while iterating: `.\gradlew.bat :app:testDebugUnitTest`, `.\gradlew.bat assembleDebug`
  (APK `app\build\outputs\apk\debug\app-debug.apk`).
- The headset checklist is `docs/HEADSET-TESTING.md`. Do not run `adb` against a connected headset
  unless the owner asked you to.

### What has and has not been verified

- Verifiable on this PC with `scripts\verify.ps1`: compilation, lint, and the JVM/Robolectric tests
  (214 test methods exist today, 14 of them screenshot tests). Run it; do not assume it still passes.
- **Never verified on a device:** the system install prompt flow (`InstallStatusReceiver`,
  `install/ApkInstaller.kt:123`); writing into `Android/obb` with only "Install unknown apps"
  (`install/ObbInstaller.kt`, including the atomic move); the foreground download service and its
  notification (no runtime notification-permission request exists); exact sizes via usage access;
  and **all of archive mode**: the loopback ADB connection, the approval prompt, `pm uninstall -k`
  keeping saves, how Android reports an archived package, reinstalling over kept data, deleting kept
  data, and `rm -rf` timing. Everything in `docs/HEADSET-TESTING.md` is still to do.
- No direct tests: `ApkInstaller`/`InstallStatusReceiver`, `InstalledApps`, `DownloadService`,
  `AndroidAppFacts`, the download pipeline in `GameTaskManager` (`start`, `pause`, retry, install
  order; only `restore`, `cancel`, `deleteDownloadFolder` are tested), `formatBytes`/`formatSpeed`/
  `formatEta`. Add a seam as part of your change if you need to test them.

## 7. Definition of done and working rules

A change is done only when **all** of these hold:

1. `scripts\verify.ps1` was run **by you, in this session, after your last edit**, and ended with
   `RESULT: OK`. Your report quotes its summary lines. Output from an earlier run does not count.
2. New or changed pure-JVM logic has tests in `app/src/test/java/dev/questshelf/`. A bug fix comes
   with a test that **fails without the fix**; say you saw it fail.
3. UI changes: screenshots re-rendered and looked at.
4. **Anything a screen reads or calls goes into both `AppServices` and `FakeServices`.** If you add a
   member to an `AppServices` interface (or a new interface), update
   `app/src/test/java/dev/questshelf/screenshots/FakeServices.kt` in the same change, or the tests
   will not compile. Keep screens reading through `LocalContainer.current`, never a concrete class.
5. A new shell command comes with: a factory in `ShellCommand`, tests with hostile package names
   and user ids in `ShellCommandTest.kt`, a strict answer parser if you read its output (unknown on
   anything unexpected), and a test in `ArchiveManagerTest.kt` for the step that uses it. Anything
   that deletes needs a test showing it does **not** run when the checks before it are unknown.
6. Anything in section 5 touched: tests cover the hostile input.
7. Docs in sync **in the same change**: new module, screen, task state, permission, shell command,
   archive step or rule-relevant behaviour means updating this file, `docs/ARCHITECTURE.md`, and, if
   it needs a device, `docs/HEADSET-TESTING.md`. Fix any `path:line` you moved.
8. Your report is honest: what you verified and how (command, result), and separately what you did
   **not** verify (anything on-device, anything you only read, anything tested only against
   `FakeAdbd`).

Working rules:

- **Read a file fully before editing it.** `GameTaskManager.kt`, `FileDownloader.kt`,
  `ApkInstaller.kt` and `ArchiveManager.kt` have ordering that matters.
- **Keep changes scoped.** No drive-by refactors; mention separate problems in your report.
- Errors go to the user through state: `TaskState.Failed(message)`
  (`tasks/GameTaskManager.kt:129`), `CatalogState.error`, `ArchiveResult` shown via notices
  (`ui/StorageScreen.kt:373,381`), and `launchReporting` for work started from a screen
  (`Notices.kt:51`). Follow `ui/Common.kt:389-395` for UI-started work.
- Never catch `CancellationException` without rethrowing it (`tasks/GameTaskManager.kt:126`).
- Blocking file or network work belongs on `Dispatchers.IO` (`withContext`). Callbacks run on the
  main thread. See `docs/ARCHITECTURE.md` section 5.
- UI text is plain and friendly for a headset: what happened and what to do next, no class names.
  Archive text follows rule 10: state what was checked, never promise.
- Archive wording today: rows, cards and the detail page take their text from `ArchiveText.kt`
  (`ui/StorageScreen.kt:226-256`, `ui/LibraryScreen.kt:255-257`, `ui/GameDetailScreen.kt:80-81`), so
  an unconfirmed record reads "Removed, saves not confirmed". Messages that are not about a record
  are still inline and must stay as careful: the archive result texts in
  `archive/ArchiveManager.kt` (for example `:273-275`, `:309`, which only follows a confirmed
  step 6), the two dialogs `archiveDialogText` / `deleteKeptDialogText` (`ui/StorageScreen.kt:680,691`;
  "Kept: its save data, on the headset" sits next to a warning that archive is untried) and
  `NEEDS_HELPER_TEXT` (`:674`). Do not make any of them stronger.
- Do not run commands that delete or overwrite the user's files outside the project.

## 8. Conventions seen in the code

- Kotlin official style, 4-space indent. KDoc explains **why**; keep comments true.
- Long-lived objects are plain classes built once in `AppContainer`, exposed to screens through
  interfaces in `AppServices.kt` (the real implementation is `AppContainer`; tests use
  `FakeServices`). `ArchiveController` and `HelperController` are declared next to their
  implementations (`archive/ArchiveManager.kt:80`, `privileged/PrivilegedShell.kt:46`).
- Seams for tests are constructor parameters with production defaults (`ObbInstaller(obbRoot, move)`,
  `deleteTree` in `GameTaskManager`/`StorageRepository`, `AdbLinkOpener`, `AppFacts`, `clock`, `io`).
- UI state is `StateFlow` read with `collectAsStateWithLifecycle()`.
- File and package names are never used raw from outside: go through `RemoteFile.fileName`,
  `Game.safeId`, `PackageNames.isValid` and `SafePaths.childOf`.
