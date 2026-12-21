# AGENTS.md - QuestShelf

This file is the entry point for AI coding agents. Read it fully before you change anything.
Depth lives in `docs/ARCHITECTURE.md`. The owner's on-device test list is `docs/HEADSET-TESTING.md`.
`README.md` is written for humans; when it and the code disagree, the code is right.
Several agents may work at the same time: section 9 says how.

## 1. What this project is

QuestShelf is a Kotlin + Jetpack Compose Android app that runs on a Meta Quest headset as a normal
2D panel. It shows a library of titles read from a catalog JSON file, searches it, downloads APK and
OBB files (with resume), installs them through Android's PackageInstaller, and has a storage manager.
It also has **updates** (an installed game whose catalog entry has a higher version code is updated by
the normal download-and-install job, keeping saves), a **ledger** of installed apps (shown at once at
launch, then rescanned), and **archive mode** (remove a game but keep its saves; optional, needs a
one-time setup with a PC, see "Archive mode setup" in `README.md`). The UI always says what a job is
doing (task phases, measured bars, an activity indicator on every page) and has optional playful lines.

- Package `dev.questshelf`. Source `app/src/main/java/dev/questshelf/`, tests
  `app/src/test/java/dev/questshelf/`. Single Gradle module `:app`; minSdk 29, targetSdk 34,
  compileSdk 36 (`app/build.gradle.kts`). Paths in this file are relative to the source folder.
- No database. State is in memory (`StateFlow`), one `SharedPreferences` file (`data/Settings.kt`: catalog
  address, last check times, "Playful messages", "welcome seen"), and private files: cached catalog,
  `filesDir/archive/archived.json`, `filesDir/helper/` (ADB key), `filesDir/installed/ledger.json`,
  `filesDir/updates/installed.json`, `filesDir/vrp_catalog_cache.json` (the mirror's saved
  list; the mirror's scratch archive goes in `cacheDir` and is deleted whatever happens), and `.questshelf-download.json` inside each download folder.

### Scope decisions you must respect

- **Two library sources are built.** The app reads a catalog JSON from a URL the user types in
  Settings, or the bundled demo catalog of open-source apps, or - when the "Rookie mirror" switch on
  Settings is on - the list that lives inside the mirror's protected `meta.7z`. `CatalogSource`
  (`data/CatalogSource.kt:17`) is the plug-in point. **Ask the owner before choosing or building any
  library source.** "What version is out there" is only ever the catalog; do not add another source.
- **Archive mode, the updater, the ledger, the UX upgrade and the install pipeline's stop, delete and
  commit rules (`JobGate`) have not been observed on a headset.** What has been observed there is
  listed as on-device facts at the top of section 6: two demo apps, and mirror releases of every size
  from 91 MB to 6.5 GB downloaded, unpacked, installed and run. Research:
  `docs/research/archive-mode.md`, `docs/research/game-updates.md`, `docs/research/ux-audit.md` (do not
  edit any). Deliberately not built: silent installs, Shizuku, wireless-debugging pairing,
  `WRITE_SECURE_SETTINGS`, bulk archive, patch or delta downloads, background or scheduled checks,
  notifications, backing up saves before an update, automatic uninstall-and-reinstall. Do not add them
  without asking the owner.

## 2. Hard rules: never do these

1. **Never add a game-library source without the owner's say-so.** Sources are plug-ins
   (`data/CatalogSource.kt`) and "what version is out there" is only ever the catalog: do not add a
   second one on your own initiative. Allowed sources: the owner's own files, free/open-source titles,
   and the Rookie (VRP) mirror the owner asked for. (The old ban on pirated sources was removed here on
   the owner's instruction — this app exists to be Rookie Sideloader on a Quest.)
2. **Never claim on-device behaviour works unless you ran it on a headset or emulator in this
   session.** What has been observed on a device is listed at the top of section 6; everything else
   has never been run there. Tests on this PC, including those against the
   fake ADB server (`privileged/FakeAdbd.kt`), are **not** on-device verification; say "unit/PC test".
3. **Never get to green by deleting, ignoring, `@Ignore`-ing or weakening a test, skipping Gradle
   tasks (`-x`), editing the build to hide a failure, or changing the environment.** Find the cause.
   `scripts/verify.ps1` fails on skipped tests on purpose.
4. **Never weaken an input-safety check** in section 5 without tests proving the replacement is at
   least as strict.
5. **No stubs, `TODO()` bodies, placeholders, commented-out code, or test-only shortcuts in production
   code** (for example debug-only bypasses of a check).
6. **Never add a dependency or bump a version** without stating the need in your report. Versions
   are pinned on purpose (section 3). `dev.mobile:dadb` was added for archive mode (reason in
   `app/build.gradle.kts`). The updater and the UX upgrade added none.
7. **Never swallow an error that matters.** Failures reach the user as UI state (a `TaskState.Failed`
   message, a `Banner`, a dialog, or `Notices`). `runCatching` that discards a failure is only for
   genuinely optional work (an icon, closing a connection); say why in a short comment.
8. **Nothing may reach the privileged shell except through a `ShellCommand` factory** (section 5). No
   `Runtime.exec`, `ProcessBuilder`, string-built command, or second shell path. No screen may hold a
   `PrivilegedShell`. A new command needs tests with hostile input (rule 7 of section 7).
9. **The ADB key never leaves private storage and is never logged.** It lives only in `AdbKeyStore`'s
   folder (`filesDir/helper/`). Do not print, show, export, copy, put in a notice or exception message,
   or write it to shared storage. The app has no logging calls; do not add any that could include key
   material or full shell output.
10. **UI text about archive must not promise that saves are safe.** Say what was done and what was
    checked; where something was not confirmed, say so. No "safe", "guaranteed", "always restored".
    This holds for the step texts too (`archive/ArchiveText.kt:223` `archiveProgressText`). An archive whose own check found `Android/data/<package>` there before and gone after ends as `ArchiveResult.ArchivedDataFolderGone`: it is told as what was checked and found (`archivedResultText`, `archive/ArchiveText.kt:154`) and posted as a problem, **never as a success** (`archiveNoticeKind`, `ui/StorageText.kt:25`).
11. **Text that describes an archived game's record must come from `archive/ArchiveText.kt`**
    (`archivedSections`, `archivedStatusLabel`, `archivedDetailLine`, `archivedNotes`,
    `notInCatalogText`, `removedUnconfirmedText`, `archivedSummary`, `archivedResultText`, `dataFolderLost`,
    `olderCatalogText`). They word a record by its **standing** (`archiveStanding`, `archive/ArchiveText.kt:25`:
    `Kept`, `FolderLost`, `NotConfirmed`), never by `keptConfirmed` alone: "Archived, saves kept" vs
    "Removed, some saves may be lost" (Android lists the data as kept but its `Android/data` folder that
    was there before is gone) vs "Removed, saves not confirmed", so the three can never be worded alike
    and only a record that stands as kept is ever said to have its saves kept. A new place that describes an archived game takes
    the record and calls one of these (add a function there, with a test in `ArchiveTextTest.kt`).
12. **System settings screens are opened only through `openSystemScreen(context, services,
    SystemScreen.X)`** (`ui/Common.kt:252`). No screen calls `startActivity` for a settings intent. Any
    failure except a cancellation becomes a notice with an `adb` alternative (`systemScreenProblem`,
    `ui/Common.kt:235`). A new screen means a new `SystemScreen` entry, its problem text, and a test in
    `ui/SystemScreenTextTest.kt`. An Open button for an installed app goes through `openApp`
    (`ui/Common.kt:276`), which reports an app that cannot be started.
13. **No UI text, task message or notice may suggest uninstalling (or "removing the installed game")
    as the way to fix a refused update.** For an installed game that is the one action that deletes the
    saves. Say what Android refused and why (older version, different publisher), that nothing was
    changed, and that the installed game and its saves are untouched. A fact such as "removing it would
    delete its saves" may be stated; an instruction may not. Wording lives in `installStatusMessage`
    (`install/ApkInstaller.kt:95`), `installFailureMessage` (`tasks/InstallMessages.kt:31`),
    `installedChangedText` (`tasks/InstallMessages.kt:83`), `dataOnlyRefusedText` and
    `sameVersionDataRefusedText` (`update/UpdatePlanner.kt:223,236`) and the texts in
    `update/ApkCheck.kt:93-105`;
    `InstallStatusReceiverTest`, `InstallMessagesTest` and `UpdatePlannerTest` check it. Only an archived
    game's "Delete kept data" may be named as a way forward, with its cost.
14. **Screens read the ledger; destructive or installing code reads only the fresh-scan lists.**
    `AppInventory.ledger` (saved list at launch, last good list after a failed scan) is for display:
    statuses, rows, the Updates list. `AppInventory.versions` / `.apps` and
    `InstalledVersions.versions` are empty unless the latest scan of this run succeeded
    (`installedForDecisions`, `install/InstalledLedger.kt:84`). Anything that deletes, installs,
    removes old game data, archives or decides "is it installed" uses only those, with one exception:
    the task manager may ask Android about one package (`GameTaskManager.installedKnowledge`,
    `tasks/GameTaskManager.kt:783`), and then **nothing is deleted on that answer**. Never feed the
    ledger into a decision, and never make `versions`/`apps` hold saved or stale data
    (`install/InstalledApps.kt:153-209`). A button on a ledger row that acts waits for a successful scan
    of this run and says why if there is none (`whenListChecked`, `ui/Common.kt:284`, text from
    `listNotCheckedProblem`, `install/InstalledLedger.kt:95`).
15. **An update may delete from `Android/obb/<package>` in exactly three ways, always one plain file at a
    time via `ObbInstaller.deleteFile` (`install/ObbInstaller.kt:54`).** (a) Files QuestShelf recorded as
    placed that the new entry no longer lists (only when the entry lists game data at all). (b)
    `main.<n>.<package>.obb` / `patch.<n>.<package>.obb` replaced by the same kind with another number
    (a and b: `superfluous`, `update/UpdatePlanner.kt:257`). Never anything the new entry lists, never a
    folder, never a name that is not a single plain file name. (a) and (b) are chosen only for a job that
    installs the entry's APK (the value the job acts on: `planUpdate(..., installsApk, otherInstaller)`),
    or for a game whose install record says QuestShelf installed the installed version while Android names
    no other installer. `gameDataRefusal` (`update/UpdatePlanner.kt:200`) is the **one rule for every job
    that installs no APK** (the entry has none, or that exact version is already installed): it may touch
    `Android/obb/<package>` only under that same condition (`installedByQuestShelf`, `:181`, with
    `installedByAnother`, `:168`; QuestShelf's record also stops counting when both its `installedAt`
    and Android's `lastUpdateTime` are known and Android's is later: the package was installed again
    since); otherwise the job is refused before anything is downloaded and again
    before it installs, the entry is not offered as an update (`UpdateCenter` uses the same function) and
    nothing is chosen as superseded. A job also stops, touching nothing, if what is installed changed while
    it waited (`installedNotAsDecidedText`, `installedChangedText`). (c) Game data an update placed for itself
    and did not finish (`InstallRecord.pending`), when that update is abandoned (Delete download, a
    deleted folder, a changed catalog entry, or the sweep at start): only when a successful scan of this
    run shows the update never went in (package not installed, or still at the version installed when
    the file was placed), the file is exactly as it was placed (same size and non-zero modified time),
    and its name is not one the installed version uses (`placed`, `checked`, another pending entry)
    (`resolveAbandoned`, `update/PendingGameData.kt:83`). At an unchanged version that is not enough: Android's
    `lastUpdateTime` of the package (`InstalledFacts.updatedAt`, passed as `installedUpdatedAt`) must be
    **earlier** than the earliest modified time of the entry's files, because a version code alone cannot
    tell that an APK of the same version went in; a later or equal time means it went in (nothing is
    deleted, the files are adopted as placed), and no time from Android keeps the entry. And only when
    `ApkInstaller.hasOpenInstall` (`install/ApkInstaller.kt:176`) says Android holds no committed install
    of the package (a prompt left open by an earlier run may still go in). Without a fresh scan, or with an open or unknown
    install, the entry stays pending and nothing is deleted. Pending game data is recorded **before** the
    file is placed, and becomes the installed app's as soon as Android accepts the APK (`adoptPending`).
    Do not add a fourth way without asking the owner.
16. **A download folder belongs to one exact catalog version.** Never use files in it unless
    `.questshelf-download.json` matches the entry (`update/DownloadFolderRecord.kt`); a folder with
    files and no matching record is deleted, never resumed or offered for install.
17. **Never add a feature that needs a new Android permission or sends data somewhere new without
    asking the owner.** `AndroidManifest.xml` is part of the contract.
18. **Playful lines are added only through `QuipSituation` (`ui/Quips.kt:28`), with a case in
    `ui/QuipsTest.kt`, and never on a forbidden surface:** archive, kept data or saves; any
    `TaskState.Failed`, refused update or install failure; delete, uninstall and archive confirmations
    and notices; a retry or a stalled download; permissions, the helper, ADB advice; the system install
    prompt wait; deleting downloaded files or removing old game data; a restore or any archived game's
    package; the scan-failed line; any problem notice. A playful line is always a second line under a
    plain status, never in its place, shown only after a 2 s wait, and off when "Playful messages" is
    off. A task's line is chosen only in `taskStatus` (`ui/TaskText.kt:111`), and `mustStayPlain`
    (`ui/TaskText.kt:167`, an exhaustive `when` with no `else`: a new `PrepStep`, `FinishStep`,
    `ReadyWhy`, `CheckKind` or `TaskState` does not compile until someone decides) takes it away for
    every forbidden state whatever a branch names; a notice's
    line is chosen only in `noticeQuip` (`ui/AppRoot.kt:371`), which gives one only to a Success notice
    for an install or an update (the `Cheer.Freed` of a deleted download never gets one). There is no
    `QuipSituation` for a retry or a delete. `QuipsTest`, `TaskUiTest` and `UxTest` prove the forbidden
    surfaces stay plain.
19. **Words for task states, page states, Storage rows and confirmations come from the pure functions**
    in `ui/TaskText.kt`, `ui/ScreenText.kt`, `ui/StorageText.kt`, `tasks/JobMessages.kt` and
    `catalogProblemText` (`data/CatalogRepository.kt:52`), not from strings inside composables. How many
    tasks there are (rail badge, Downloads header, activity indicator) is `taskCounts`
    (`ui/TaskCounts.kt:74`) only; no screen counts on its own. A new `TaskState` needs a branch in
    `stateStatus` (`ui/TaskText.kt:206`), `shortTaskLabel`, `taskGroup` (`ui/TaskCounts.kt:40`),
    `GameActions` and its flags in `tasks/TaskState.kt`, with tests (`TaskTextTest`, `TaskStateTest`).
20. **Every action that deletes or uninstalls asks first**, in a dialog whose confirm button is a
    `DangerConfirmButton`, and its trigger is a `DangerButton` placed `DangerGap` away from the safe
    button (`ui/Controls.kt:60,148,162`). "Delete download" never runs without the dialog from
    `deleteDownloadText` (`ui/TaskText.kt:433`) offering "Pause instead" where pausing is possible, on a
    game's page and on Storage alike (one `DeleteDownloadDialog`, `ui/Common.kt:608`; the Storage row
    follows its task through `folderOffer`, `ui/StorageText.kt:62`). A delete is never offered, and is
    refused if pressed anyway, once the task's job is past its point of no return (the APK is with
    Android, or game data is being placed or the job is finishing) and while the task waits for another
    game's install (Stop install comes first). **One rule** decides it, `deleteRefusal(state, committed)`
    in `tasks/JobMessages.kt:156`: the pages call it with `committed = false`, the task manager adds the
    committed fact when `cancel` or `deleteDownloadFolder` runs, and every refusal is worded by
    `deleteRefusedReason` / `deleteRefusedText` there, so no page can be less strict or word it differently.

21. **A release packed as an archive is unpacked into its own download folder, and nowhere else.** Only
    `unpack/ReleaseUnpacker.kt` writes files out of an archive, and only into `downloads/<safeId>`: each to
    a temporary name then one move, checked against the archive's CRC, so a damaged download fails before
    anything is installed (the same rule `install/ObbInstaller.kt` follows). What reaches Android still
    goes through `ApkInstaller` / `ObbInstaller`, so rule 15 gains no fourth way to delete game data, and
    the archive and its unpacked output go with the download folder at `FinishStep.CleaningUp` — the step
    that already deleted it for every source, which is why no rule-20 carve-out was needed. Which entry
    means what belongs to `releaseLayout` / `releaseLayoutFromInstructions` (`unpack/ReleaseLayout.kt`,
    `unpack/ReleaseInstructions.kt`), and every release they do not understand is **refused whole**
    (`TaskState.Failed(blocked = true)`) before a byte is written; nothing is half-installed. Names out of
    an archive are untrusted like catalog names: one plain segment each (`SafePaths.isSingleSegment`),
    never one that collides with the archive's own part names, and a game-data name that the catalog's
    file-name rules would have to clean is a refusal rather than a rename. The archive is opened by no second path
    (`unpack/VolumeChannel.kt` is the only reader) and its password never reaches a message, a notice or a
    log (rule 9, extended to it). The unpack step is `TaskState.Unpacking` / `JobStep.Unpack`, entered
    after the download and before the downloaded APK is checked.

## 3. Environment, build and git facts (Windows 11; shells are PowerShell and Git Bash)

- Command-line builds need Java 17+; the system Java is version 8 and fails. Android Studio's JDK is
  `C:\Program Files\Android\Android Studio\jbr`. `scripts/common.ps1` keeps `JAVA_HOME` if it is
  Java 17+, else uses that folder. When you call `gradlew.bat` yourself, set `JAVA_HOME` in the shell
  session first; do not change it permanently or edit Gradle files to work around it.
- Android SDK `E:\AndroidSDK` (`local.properties`, git-ignored). Gradle wrapper 9.4.1 (`gradlew.bat`).
- The **release signing key** is not in the repository: `keystore/` and the four `questshelf.*` lines in
  `local.properties` are both git-ignored. Keep a backup elsewhere — a lost key means every installed
  copy must be uninstalled and reinstalled. It is PKCS12, whose key password *is* its store password.
  Without the key `assembleRelease` still builds, unsigned.
- Versions are pinned to **Kotlin 2.2.10** and **Android Gradle Plugin 9.2.1** (`build.gradle.kts`,
  `app/build.gradle.kts`). AGP 9 has Kotlin built in, so there is no `kotlin-android` plugin. On a
  Kotlin metadata or version error, pick a compatible version; do not simply upgrade; tell the owner.
- Test-only dependencies: JUnit, MockWebServer, compose `ui-test-junit4`, Robolectric 4.18.1,
  Roborazzi 1.82.0 (library only). Only `material-icons-core`; other icons are in `ui/QuestIcons.kt`.
- `usesCleartextTraffic="true"` is intentional (catalog served from a PC on the home network).
- **Environment note: drive C: on this PC is nearly full, and the tests' temp folders live there by
  default.** With under about 256 MB free, pipeline tests fail with `NotEnoughSpace` or timeouts, and
  that says nothing about the code. The accepted way to run the check then is to point Java's temp folder
  at the project for that run only, with the folder created first:
  `$env:JAVA_TOOL_OPTIONS = '-Djava.io.tmpdir="<project>\app\build\tmp-tests"'` (PowerShell, in the same
  session as `scripts\verify.ps1`). It is a setting of that run, never an edit of a test, the build or the
  script, and it does not change the definition of done in section 7.

**Git.** The project is a git repository with remote `origin`; the default branch is `main`. Do not
assume which branch is checked out; look with `git status` / `git branch --show-current`.
- Review your work with `git status` and `git diff`. Read-only commands (`status`, `diff`, `log`,
  `show`) are always fine.
- **Do not commit, push, pull, fetch, rebase, merge, reset, stash, tag, force anything, or create,
  delete or switch branches unless the owner or your brief asked for that exact thing in this session**
  (what a code agent in a parallel run may do is in section 9). If asked to commit, stage named files,
  not `git add -A`.
- Never commit `local.properties`, `.gradle/`, `build/`, `.kotlin/`, `.idea/`, or anything copied from
  the app's private storage (`filesDir`: the ledger, install records, archive records, the ADB key, the
  catalog cache). If a file under `docs/screenshots/` changed, that is expected after `screenshots.ps1`.
- Git on this machine warns that LF will become CRLF; do not "fix" line endings.

## 4. Where to work

| I want to... | Go to |
| --- | --- |
| Change the catalog model or its validation | `data/Catalog.kt`, `data/CatalogSource.kt` (`parseCatalog`, `sanitizeCatalog`), `CatalogTest.kt` |
| Add a new kind of library | Implement `CatalogSource`, wire in `CatalogRepository.sourceFor` (`data/CatalogRepository.kt:169`). **Ask the owner first** |
| Load, cache, refresh the catalog; "last checked"; load-error wording | `data/CatalogRepository.kt` (`refresh` is latest-wins; `CatalogState`; `catalogProblemText`), `data/Settings.kt`, `CatalogProblemTextTest.kt` |
| Read the Rookie mirror: its request, its list, its `meta.7z` | `data/VrpMirror.kt` (request identity, address rule), `data/VrpList.kt` (the mirror's list -> `Catalog`), `data/VrpCatalogSource.kt` (fetch and decode), `data/VrpVolumes.kt` + `CatalogSource.volumesOf` (how many split parts a release has,
  asked once per job in `GameTaskManager.prepareDownload`; `VrpVolumesTest`) the switch is `data/Settings.kt` + `CatalogRepository.sourceFor`. `docs/plan-vrp-catalog.md` is the plan and the measurements |
| Change where a library's own cover pictures live, or which tiles show one | `data/Thumbnails.kt`, `data/VrpCatalogSource.kt` (`readExtras`), `ui/Common.kt` (`GameArt`), `ThumbnailCacheTest.kt` |
| Change the release build, its shrinking or its signing | `app/build.gradle.kts` (`buildTypes.release`, the `local.properties` read above it), `app/proguard-rules.pro`, `scripts/verify.ps1` |
| Change search ranking | `search/SearchIndex.kt`, `SearchIndexTest.kt` |
| Change downloads (resume, checksum, retry, size limit) | `download/FileDownloader.kt` (one file, `If-Range`, `FileSizeMismatchException`), `tasks/GameTaskManager.kt` (`downloadAll`), `FileDownloaderTest.kt`, `PipelineSafetyTest.kt` |
| Change what an update downloads, skips or removes, or which entries are refused | `update/UpdatePlanner.kt` (`planUpdate`, `gameDataRefusal`, pure), `UpdatePlannerTest.kt`; rule 15 |
| Change what a packed release means, or how it is unpacked | `unpack/ReleaseArchive.kt` (what the archive holds, from its header), `unpack/ReleaseLayout.kt` + `unpack/ReleaseInstructions.kt` (which entry is the app, which is game data, what is refused), `unpack/VolumeChannel.kt` + `unpack/ReleaseUnpacker.kt` (read and write), `GameTaskManager.unpackRelease` (the job step); tests `ReleaseArchiveTest`, `ReleaseLayoutTest`, `ReleaseInstructionsTest`, `VolumeChannelTest`, `ReleaseUnpackerTest`, `UpdatePipelineTest` (section F). Rule 21 |
| Change what happens to game data of an abandoned update | `update/PendingGameData.kt` (`resolveAbandoned`, pure), `GameTaskManager.cleanUpPending`, `PendingGameDataTest.kt`; rule 15 |
| Change when an update is available, "Update all" | `update/Updates.kt` (`updateAvailable`, `updateAllChoice`), `UpdatesTest.kt` |
| Change the Updates list (including entries not offered), check, refresh timing | `update/UpdateCenter.kt`, `ui/UpdatesScreen.kt`, `install/InstalledLedger.kt` (`refreshDue`), `AppContainer` init |
| Change the check of a downloaded APK | `update/ApkCheck.kt` (pure), `install/AndroidPackageFacts.kt` (Android side), `ApkCheckTest.kt` |
| Change the download folder's version record | `update/DownloadFolderRecord.kt`, `GameTaskManager` (`prepareFolder`, `discardIfStale`) |
| Change what QuestShelf remembers it installed | `update/InstallRecordStore.kt`, `GameTaskManager.saveInstallRecord` |
| Change the installed-apps ledger or scan | `install/InstalledLedger.kt` (pure rules, store), `install/InstalledApps.kt` (scan, publish), `InstalledAppsTest.kt`, `InstalledLedgerTest.kt`; rule 14 |
| Change the install flow, the commit point and the system prompt | `install/ApkInstaller.kt` (`ApkInstaller`, `InstallProgress`, `InstallStatusReceiver` in one file); the stop rules are in `GameTaskManager`'s `JobGate` (read `docs/ARCHITECTURE.md` section 4) |
| Change how OBB files are placed, listed, deleted | `install/ObbInstaller.kt` |
| Change a task state or the job's order | `tasks/TaskState.kt` (states, flags, steps), `tasks/GameTaskManager.kt` (read `docs/ARCHITECTURE.md` section 4 first: the point of no return, `JobGate`, `deleteRefusal`); install failure wording `tasks/InstallMessages.kt` |
| Change the words of a download failure, a lack of space, a cut-off download, or which deletes are refused and why | `tasks/JobMessages.kt` (`downloadFailure`, `deleteRefusal`, `deleteRefusedReason`), `JobMessagesTest.kt` (rule 13: never advise uninstalling) |
| Change the notification text of the foreground service | `download/WorkNotification.kt` (`workPhase`, the title and text), `WorkNotificationTest.kt`; `download/DownloadService.kt` only holds it |
| Change what a task says on screen | `ui/TaskText.kt` (`taskStatus`, `mustStayPlain`, `finishStillTrue`, `shortTaskLabel`, `outcomeNotice`, `activitySummary`), `TaskTextTest.kt`; rules 18, 19 |
| Change how tasks are counted (rail badge, Downloads header, activity indicator) | `ui/TaskCounts.kt` (`taskGroup`, `taskCounts`, `downloadsHeader`, `TaskStateTimes`), `TaskTextTest.kt`, `TaskUiTest.kt`; rule 19 |
| Change a page's loading, empty or error wording | `ui/ScreenText.kt`, `ScreenTextTest.kt`; the page itself in `ui/` |
| Change what the Storage page offers or says (download-folder rows, missing sizes, the kind of an archive notice, uninstall notices) | `ui/StorageText.kt` (pure), `StorageTextTest.kt`; the page itself `ui/StorageScreen.kt`, `StorageUiTest.kt` |
| Add or change a playful line | `ui/Quips.kt` (`QuipSituation`), `QuipsTest.kt`; `mustStayPlain` and `noticeQuip` keep the forbidden surfaces plain; rule 18 |
| Change buttons, bars, sizes | `ui/Controls.kt` (`PrimaryButton`, `DangerButton`, `ProgressBar`, `BusyBar`, `TargetHeight`...) |
| Change storage measuring or deleting | `storage/StorageRepository.kt` |
| Unpack a mirror release: its parts as one stream, its files out | `unpack/VolumeChannel.kt` (split | | volumes, `unpack/ReleaseUnpacker.kt`) | volumes read as one, `unpack/ReleaseUnpacker.kt` (entries -> files, CRC checked, temp name then one `unpack/ReleaseLayout.kt` (which entry is the app, which is game data, and when to refuse the release whole - from the Windows client's own rules; `ReleaseLayoutTest`), `unpack/ReleaseInstructions.kt` (an `install.txt` release read as two requests - copy this file, install this app - never as commands to run; `ReleaseInstructionsTest`) |
| (`ReleaseUnpackerTest`, `VolumeChannelTest`) | move; the caller decides where each entry goes and checks the place). Nothing calls it yet: the |
|  | job step is the next slice. |
| Change any path check | `util/SafePaths.kt` (the only containment check) |
| Keep a damaged private file | `util/UnreadableCopies.kt` (used by the ledger, install record and archive stores) |
| Change archive steps, records, reconciliation | `archive/ArchiveManager.kt`, `archive/ArchiveStore.kt`, `ArchiveManagerTest.kt` |
| Change archive wording or restore rules | `archive/ArchiveText.kt` (rule 11; `archivedResultText`, `dataFolderLost`, `olderCatalogText`); dialogs in `ui/StorageScreen.kt` (`archiveDialogText`, `deleteKeptDialogText`) |
| Add a button that opens a system settings screen | `SystemScreen`, `systemScreenProblem`, `openSystemScreen` in `ui/Common.kt:226-267` (rule 12) |
| Add or change a shell command | `privileged/ShellCommand.kt` (factory + answer parser), `ShellCommandTest.kt`. Section 5, rule 8 |
| Change helper connection or advice text | `privileged/AdbShellHelper.kt`; real ADB only in `privileged/DadbLinkOpener.kt`; key `privileged/AdbKeyStore.kt` |
| Change a screen | `ui/LibraryScreen.kt`, `GameDetailScreen.kt`, `DownloadsScreen.kt`, `UpdatesScreen.kt`, `StorageScreen.kt`, `SettingsScreen.kt`; shared pieces (`TaskProgress`, `GameActions`, dialogs, banners, `statusOf`, `InstalledScanLine`) `ui/Common.kt`; rail, activity indicator, notice bar `ui/AppRoot.kt` |
| Give a screen something new to read or call | `AppServices.kt` **and** `app/src/test/.../screenshots/FakeServices.kt` (section 7, rule 4) |
| Show a message that has no other place | `Notices.kt` (`Notices.post`, `launchReporting`, `uninstallProblem`); its kind (Problem, Info, Success) decides how it looks and whether it may carry a cheer |
| Wire a new long-lived object | `AppContainer` in `QuestShelfApp.kt:79` (no DI framework; order matters, ARCHITECTURE section 1) |
| Change permissions, service, receiver, window | `app/src/main/AndroidManifest.xml` |
| Change number or date formatting | `util/Format.kt` (`formatBytes`, `formatEta`, `formatWhen`) |
| Change the screenshots | `ui/` code, then `scripts/screenshots.ps1`; harness `screenshots/ScreenshotTest.kt`, sample data `screenshots/UpdatesWorld.kt` |
| Change docs | `AGENTS.md`, `docs/ARCHITECTURE.md`, `docs/HEADSET-TESTING.md`, `README.md`, `CLAUDE.md`; `docs/research/` is not edited |

Not present: a database, DI, navigation library, instrumented (`androidTest`) tests, or CI. A release signing config exists (section 3).

## 5. Input-safety checks that must not be weakened

Catalog contents are untrusted. Their strings become file paths, package names, picture addresses and
(for archive) shell commands, and some code deletes things. Changing anything below needs tests in the
same change, including the hostile input.

**Catalog and paths**

| Where | What it defends against |
| --- | --- |
| `data/Catalog.kt:79-82` `PackageNames.isValid` | The **one** package-name rule, used by `Game.isValid`, every shell command (`privileged/ShellCommand.kt:69`), `ArchiveStore` (`archive/ArchiveStore.kt:106`), `InstallRecordStore` (`update/InstallRecordStore.kt:156,250`) and `InstalledLedgerStore` (`install/InstalledLedger.kt:224`). Do not write a second regex. |
| `data/Catalog.kt:52` `Game.isValid`, `:111` `RemoteFile.isValid` | Blank id/title, bad package name, non-http(s) or negative-size files, duplicate file names (case-insensitive), names clashing with `<name>.part` / `<name>.tmp`. |
| `data/VrpVolumes.kt` `siblingUrl` (and §4) | Only a file name ending `.001`, with something before it, gets siblings: `.002`, `.003`, … at most 999. A name ending in digits (`movie.007`), a bare `.001`, a query or a fragment gets none, so a stray address cannot probe another release. A mirror that will not answer a probe is a failure, never "the release ends here": a rude mirror cannot silently download half a game. |
| `data/Thumbnails.kt` `ThumbnailCache` | A cover that arrives inside a source's archive becomes a file only when its name is a valid package name (`PackageNames.isValid`) taken through `SafePaths.childOf`; it is written as `<package>.jpg.part` and moved in one rename, so the loader is never handed half a JPEG; a file whose size differs from the archive's stated size is written again, an unstated size means leave it alone. Covers are never put in `Game.iconUrl` — see the row above. |
| `unpack/ReleaseInstructions.kt` | An install list is untrusted text from the mirror: only `push` into *this* package's game-data folder and one `install` of one `.apk` are followed; a command QuestShelf has no answer for, save data in `Android/data`, another package's folder, a nested `.7z` or a name the archive holds twice turns the whole release down, saying nothing was changed. | | `data/Catalog.kt:42` `safeId`, `:96` `fileName` | One safe path segment each (no `/`, no leading dot, never blank). `fileName` replaces a **blacklist** now - separators, control characters and the characters some filesystems reserves (`: * ? " < > \|`) - because game data must be written under exactly the name the game reads it by, and an allow-list of ASCII refused a real release whose Unity data files are named `localizations-asset-tables-arabic(ar)_assets_all.obb`. Containment is still decided only by `SafePaths.kt`. |
| `data/CatalogSource.kt:61-85` `sanitizeCatalog` | Resolve links, drop invalid entries, duplicate ids and taken folder names; **a picture address that is not http(s) is dropped** (`picture`, `:69`), so the image loader never opens `file:` or `content:` addresses. Used for fresh catalogs **and** the cached copy (`data/CatalogRepository.kt:189`). |
| `util/SafePaths.kt:19,31` `isSingleSegment`, `childOf` | The single containment check. Used wherever a name becomes a written or deleted path: `install/ObbInstaller.kt:31,46,94,98`, `tasks/GameTaskManager.kt:257,261,723,730,734,1599` and `deleteDownloadFolder`, `storage/StorageRepository.kt:157`. |
| `storage/StorageRepository.kt:155-180` `deleteLeftover` | Deletes only a direct child of `Android/obb`; refuses while the installed list is empty (not loaded, or the scan failed), the package is installed, or a job of that game runs or just finished (`GameDataJobs.isUsingGameData`, `:72,164`, implemented by `GameTaskManager`: Android's list may not show a game yet that is already installed, and its data is in use); reports why. |
| `GameTaskManager.cancel` and `deleteDownloadFolder`; `tasks/JobMessages.kt:156` `deleteRefusal` | They touch only a direct child of the download root; failures are reported; both are refused, with the reason, once the job is past its point of no return (or waits for another install), by the one rule in `JobMessages.kt` that the pages use too (`GameTaskManager.deleteRefusalNow`). `stopForDelete` decides and stops the job in one step (`JobGate.stopIfNotCommitted()`) and `start` ignores a game whose folder is being deleted (`withFolderClaimed`, `deletingFolders`), so a normal return always means the folder was deleted. |
| `install/InstalledApps.kt:219-236` `androidScan` | System apps and QuestShelf are left out of `apps`, the list archive and the Storage deletes may use. |
| `download/FileDownloader.kt:133-153`, `:228-233` | A file reaches its final name only after size and optional SHA-256 checks (a wrong checksum deletes the part file, fails for good); 4xx except 408/429 is permanent. |
| `download/FileDownloader.kt:99-112`, `:171-179`, `:392` | **Resume** sends `If-Range` with the saved validator (strong ETag, else Last-Modified), kept in `.<name>.validator` next to the part file; a changed file or a server that ignores it starts over; a 206 is joined only if its `Content-Range` starts where the part ends (`:236-243`); a part with no validator and no size or checksum to verify by is dropped; the old part is removed before a new file's validator is saved. |
| `download/FileDownloader.kt:93-96`, `:256-330`, `:364` | **The catalog size is a limit.** Nothing is written past it, and the byte that completes it is written only after the answer has ended. A server file certainly of another size (announced length, `Content-Range` total of a 206 or 416, a byte past the size, a short answer with a definite end) is a permanent `FileSizeMismatchException` and the part is discarded; a short answer with no definite end stays retryable. Progress never passes the total. |
| `install/ApkInstaller.kt:214`, `:138-140` | Session bound to the catalog's package name; install refused if a downloaded APK is missing. |
| `install/ApkInstaller.kt:137-182`, `:206-264`; `tasks/GameTaskManager.kt:80-143,310-314,1346-1351` | **Point of no return.** `mayCommit` asks the job's `JobGate` right before `session.commit`; after the commit the job is never cancelled and the installer abandons or forgets it only when the whole app scope ends: Stop only asks Android to drop it (it may ignore that), and the job ends with Android's real answer. `hasOpenInstall` (`:176`) tells whether Android still holds a committed install of a package. |
| `install/ApkInstaller.kt:283-388`, `:227` | **An answer counts only for its own request** (`InstallStatusReceiver.ownerOf`): an answer that carries a session id goes only to the install request bound to that session (`bindSession`, before the commit); an answer with no session id goes to the request whose package it names (or any, if it names none); an uninstall rejects any answer with a session id; request ids start at a random number. An answer no live request owns is never turned into a job's outcome. The prompt is still shown for a session of an earlier run. |
| `install/ObbInstaller.kt:79-137`, `putBack` `:157` | New OBB goes to `<name>.tmp`, swapped in by one atomic rename; the old file survives any failure; a download moved into `.tmp` is put back, never deleted. |
| `tasks/GameTaskManager.kt:1083-1090`, `update/UpdatePlanner.kt:58` | Refuses a download without enough free space (rest of the download, APK copy, largest game-data working copy, 256 MB); failure kind `NotEnoughSpace`. |
| `ui/StorageScreen.kt:516-701`, `ui/Common.kt:522-593` | Every delete, uninstall or archive action asks for confirmation first, on Storage and on a game's page (rule 20). |

**Packed releases (rule 21)**

| Where | What it defends against |
| --- | --- |
| `unpack/VolumeChannel.kt:34-49` | The parts are all there, or the archive is not opened at all: a missing part is named, not read as a shorter archive (a shifted stream would otherwise be reported as a wrong password). |
| `unpack/ReleaseUnpacker.kt` (`writeEntry`, `moveIntoPlace`) | An entry is written to `<name>.tmp` next to its target and moved in one step, checked against the archive's CRC, and two entries wanting one place is a failure, not a coin toss. A damaged download never becomes an installed game. |
| `unpack/ReleaseLayout.kt` `releaseLayout`, `unpack/ReleaseInstructions.kt` `releaseLayoutFromInstructions` | A release that asks for more than QuestShelf can do (save data in `Android/data`, game data in sub-folders, no app or two of them, an `install.txt` command with no answer here, a nested archive) is refused whole, before a byte is written. `installListName` is the one rule for "this release has a sheet". |
| `tasks/GameTaskManager.unpackRelease` `claim` | Names out of an archive are untrusted: one plain segment each (`SafePaths.isSingleSegment`), no two alike, and none colliding with the archive's own part names (writing the app must not overwrite bytes still being read). A **game-data** name must also survive `RemoteFile.fileName` unchanged — a game looks its own data up by name, so a name that needs cleaning refuses the release instead of installing it with the data renamed. An APK's name may be cleaned: nothing reads it after the install. |
| `tasks/GameTaskManager.unpackRelease` (room) | The bytes the archive's header promises are checked against the folder's free space **before** anything is written; a shortage is `NotEnoughSpace` with `notEnoughSpaceToUnpackText`, which says nothing was installed and the archive is kept. |

**Updates and the ledger**

| Where | What it defends against |
| --- | --- |
| `update/DownloadFolderRecord.kt:66-67` `isStale`; `GameTaskManager.kt:745-768` (`discardIfStale`, `prepareFolder`), `:466-503` (`restoreFromDisk`), `:841-856` (`stateFromDisk`) | **Folder staleness.** A folder with files and no record matching exactly this catalog entry is deleted before anything is downloaded into it; restore never offers it as ready; a `.part` from another version is never resumed. Held under `folderLock` (`:217`); `followCatalog` deletes a folder only while no job of that task has started since it decided (`startLock`, `retiring`, `retire`). |
| `update/UpdatePlanner.kt:107-157` `planUpdate`, `:245-255` `inPlace` | A game-data file is "in place" only if name, size and (when the catalog gives one) checksum match; a checksum without a known hash means hash first; no size and no checksum means download again. |
| `update/UpdatePlanner.kt:257-273` `superfluous`, `install/ObbInstaller.kt:54` `deleteFile`, `GameTaskManager.kt:1579-1587` `removeSuperfluous` | **Superfluous-file rule** (rule 15 a, b): only recorded-placed files no longer listed, and other-numbered expansion files of this package; never a listed name (case-insensitive), never a non-single-segment name; `deleteFile` removes one plain file via `SafePaths`, never a folder. Removal is last and a failure is a notice. |
| `update/PendingGameData.kt:83-137` `resolveAbandoned`, `GameTaskManager.kt:1617-1678` `cleanUpPending`, `:1686` `installedUpdatedAt` | **Abandoned-update rule** (rule 15 c): deletes only with a fresh scan showing the update never went in (at an unchanged version: Android's `lastUpdateTime` earlier than the files' earliest modified time; no time keeps the entry), only files exactly as placed, never a name the installed version or another pending entry uses; nothing while another job of the package runs or while `hasOpenInstall` is true or unknown; `Unknown` or an unconfirmed answer keeps the entry. |
| `update/ApkCheck.kt:61-74`, `:81-91`; `GameTaskManager.kt:940-958` | **Pre-install check** of the downloaded APK, before the system prompt: wrong package, older version, different publisher key block it (`Failed(blocked = true)`). A key rotation or anything unreadable goes on to Android, which stays the judge. |
| `install/InstalledLedger.kt:84` `installedForDecisions`; `install/InstalledApps.kt:153-209` | **Fresh-scan rule** (rule 14): `versions`/`apps` are filled only by a successful scan of this run and emptied by a failed one; an empty scan answer counts as a failure (`:155`); an older scan that finishes late is dropped (`:162`); one notice per failure streak (`:201`). |
| `GameTaskManager.kt:783-802` `installedKnowledge`, `update/UpdatePlanner.kt:107,143` | With no working scan Android is asked about the one package; that answer is marked unconfirmed and `planUpdate(..., installedVersionConfirmed = false)` chooses nothing for removal. |
| `GameTaskManager.kt:912,1293-1307` | The update's decisions rest on `refreshNow()` scans made at job start and again before installing; if the second scan (or the plan made after it) shows something other than what the job decided on (`decidedOn`), the job stops before placing, installing or removing anything (`installedChangedText`). |
| `ui/Common.kt:284` `whenListChecked`, `install/InstalledLedger.kt:95` | Uninstall, archive and delete actions on ledger rows wait for a successful scan of this run and say why (re-checked when the dialog is confirmed). |
| `update/Updates.kt:37` `updateAllChoice`, `tasks/TaskState.kt:164` | "Update all" leaves out updates whose task is `Failed(blocked)` for this exact entry (a refusal by Android or the pre-install check, a refused game-data job, or a server file of another size than the catalog's), and says so. |
| `update/InstallRecordStore.kt:156,191,204,231`, `util/UnreadableCopies.kt:14,23` | Records are keyed by valid package names; a record is forgotten only when the fresh list is loaded, Android confirms the package is gone **and nothing was written for that package since it was looked at** (`removeIfUnchanged`, write stamps); a damaged store file is kept under a numbered `.unreadable` name, never over an earlier copy; **a file that could not be read is never saved over**: changes read it again first and throw if it still cannot be read (the same in `ArchiveStore`, `archive/ArchiveStore.kt:145`). A store that dropped records and could not keep a **copy** of the original also stays not-loaded and refuses changes until a copy can be made. `InstalledLedgerStore` moves such a file aside before saving and refuses to save if it cannot (`install/InstalledLedger.kt:258-277`), and throws a save failure once per streak. `UnreadableCopies` has at most 1000 names and then throws; the stores leave the file untouched. |
| `update/UpdatePlanner.kt:168,181,200`; `tasks/GameTaskManager.kt:1053-1056,1313-1316`; `update/UpdateCenter.kt:74` | **Jobs that install no APK** (an entry with game data and no APK, or the APK step skipped because that exact version is installed): `gameDataRefusal` is the one rule. Such a job may touch `Android/obb/<package>` only if QuestShelf's own install record shows it installed the installed version, Android names no other installer, **and** Android does not say it was installed again since (`InstallRecord.installedAt` against `lastUpdateTime`; `installedByQuestShelf`, `installedByAnother`); otherwise it is refused before anything is downloaded and again before it installs, the entry is not offered as an update (kept in `UpdatesState.notOffered`, shown on the Updates page with its reason), and nothing is chosen as superseded. `planUpdate` gets the `installsApk` the job acts on. |
| `tasks/GameTaskManager.kt:1381-1388,1396,1420-1445,1515-1550` | After Android accepts the APK nothing cuts the job short (`NonCancellable`): pending game data becomes the installed app's at once (`adoptPending`), and the install record is saved at the start of `finish`, before old data is removed, before the download is deleted and before waiting for Android's list. Pending data is recorded before the file is placed (`placeOne`); a record that cannot be saved stops the placing. |

**Privileged shell (archive helper)**

| Where | What it defends against |
| --- | --- |
| `privileged/ShellCommand.kt:15` | Private constructor; only the six factories (`:36,40,49,55,59,63`) can make a command. No factory takes free text. |
| `privileged/ShellCommand.kt:66-76` | Package names pass `PackageNames.isValid`; user id is a non-negative `Int`; the only paths are `/sdcard/Android/obb/<pkg>` and `/sdcard/Android/data/<pkg>`. |
| `privileged/ShellCommand.kt:88-129` `ShellAnswers` | Strict parsers: "Success" only on exit 0 with a line exactly `Success`; exact package match; anything unexpected is `null` (unknown). |
| `privileged/AdbShellHelper.kt:130-140` | `Connected` only after `id` shows uid 2000. |
| `privileged/PrivilegedShell.kt:47-61`, `QuestShelfApp.kt:122-124` | Only `ArchiveManager` gets the `PrivilegedShell`; `AppServices.helper` is a `HelperController` wrapped by delegation. The only `privileged/` import under `ui/` is `HelperState` (`ui/Common.kt:63`, `SettingsScreen.kt:40`, `StorageScreen.kt:80`). |
| `archive/ArchiveStore.kt:96-125`, `:209-210` | Invalid package names dropped on load (reported once, original kept under a numbered `.unreadable` name); icon file names only for valid packages. |
| `archive/ArchiveManager.kt:406-461` | Full uninstall only for a finished record whose app is **confirmed not installed** (`:412-419`). |
| `privileged/AdbKeyStore.kt:15-56` | Key in the app's private folder; temp names then moved, private key last. |

Archive steps (`archive/ArchiveManager.kt:244-375`; the table is in `docs/ARCHITECTURE.md` section 7): do
not reorder them, delete nothing before step 6 (verify: not installed, listed as kept) passes, delete the
large game files only at step 7, and run a full uninstall nowhere except `deleteKeptData`. The `report`
calls only feed the progress text.

## 6. How to build and check your work

```powershell
.\scripts\verify.ps1          # the full check; exits non-zero on failure
.\scripts\screenshots.ps1     # re-render UI screenshots into docs\screenshots\
```

- `verify.ps1` runs `:app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:assembleRelease` with
  `--continue` — the release APK is built and reported too, because that is the file to hand to someone
  else. A machine with no signing key gets it unsigned and the summary says `UNSIGNED`; that is a note,
  not a failure, so a worktree without the key still checks clean. And
  fails on: Gradle failure, no test results, failed tests, **skipped or ignored tests**, no screenshot
  tests, fewer PNGs than screenshot tests, no APK, no lint report, lint errors. It ends with
  `RESULT: OK` or `RESULT: FAILED` and reasons. Quote that.
- `screenshots.ps1` re-renders the screenshot tests (`--rerun`) into `docs/screenshots/` (34 PNGs
  today). After a UI change **open and look at the affected images**. Screenshots freeze animation,
  the clock and the playful-line seed (`LocalStillMotion`, `LocalClock`, `QuipConfig`).
- While iterating: `.\gradlew.bat :app:testDebugUnitTest`, `.\gradlew.bat assembleDebug`.
- Do not run `adb` against a connected headset unless the owner asked.

### What has and has not been verified

- **On-device facts, all of them** (read over `adb` from the owner's Quest 3, Android 14 / SDK 34, on the
  build of commit `02dc1cb`): QuestShelf (`dev.questshelf`, installed with `adb install -r`) was started
  by the owner and its process was running. Android's package manager shows two of the demo catalog's
  apps installed with `installerPackageName=dev.questshelf`: `org.fossify.clock` 1.6.0 (versionCode 10)
  and `org.fossify.notes` 1.7.0 (versionCode 13), each with `firstInstallTime` equal to `lastUpdateTime`,
  and both apps' activities were opened afterwards. So on that headset a download and install through
  QuestShelf's PackageInstaller session went through to an installed app at least twice, and Android
  names QuestShelf as the installer of what it installs, while an adb-installed package (`dev.questshelf`
  itself) shows `installerPackageName=null`. That build accepted an install answer only when it carried
  the session id, so the installs are *consistent with* the status intents carrying it; nobody read the
  intents. **Not observed:** what QuestShelf's own screens showed (whether the task ended as "Installed",
  any text, bar, notice or the system prompt), updates, archive, Storage deletes, `Android/obb`
  placement (the demo apps have no game data), resume, the foreground service, or anything on the
  `528cb8f` build or later.
- **On-device facts from the Rookie mirror** (owner's Quest 3, 2026-12-21, builds of this branch, read
  over `adb` and seen on screen by the owner). The headset's own OkHttp client passes the mirror's guard
  (key + `rclone` identity + HTTP/2): `meta.7z` (66,924,884 bytes) was fetched, its `GameList.txt`
  parsed into 3,085 entries and cached in `vrp_catalog_cache.json`, and 2,984 cover files were written
  to `cache/thumbnails` and shown. Two releases went all the way through - a 91 MB one
  (`com.ZynkSoftware.SecondsMatter`) and a **6.48 GiB** one (`com.Iconik.LittleNightmaresVR`, 14 split
  volumes) whose 601 game-data files (7.3 GiB) were unpacked and placed in `Android/obb` **under their
  own names, brackets and accents included** - then installed and run. The system install prompt
  appeared and the owner accepted it. A refused release left its download folder in place; a successful
  job deleted it (`FinishStep.CleaningUp`). The **signed release build** (0.1.0, versionCode 1, R8
  shrunk) then replaced the debug build on the same headset and the owner turned the mirror on and
  fetched the whole list, so the shrink keeps OkHttp's platform integration and HTTP/2 working. Note for
  the next person at a device: a release build is not debuggable, so `run-as` cannot read its private
  files - what it did there is read off the screen or from `dumpsys package`. What the big one cost: **~40 minutes for 7.9 GB out
  (~3.3 MB/s)**, with **one thread at 103% of one core while 473% of the device sat idle**, and peak
  memory **168 MB** against this device's 256 MB growth limit (steady 141 MB - the unpack streams, so
  archive size does not move it). `docs/plan-vrp-catalog.md` section 18.
- On this PC `verify.ps1` covers compilation, lint and the JVM/Robolectric tests (953 test methods
  measured 2026-12-21: 0 failed, 0 skipped, 34 of them screenshot tests, 34 PNGs, 0 lint errors, and a
  signed release APK). Run it; do not assume it still passes.
- **Never verified on a device** (beyond the facts above): how the very first install prompt reads to a new user (that one appears and
  can be accepted has since been seen, above), **what Android's install status intents carry (a session id or not, for the prompt and for the final result: nobody read them; the installs above are only consistent with the session id being there)**, what uninstall answers carry, what `getInstallSourceInfo` names as the installer for store installs and for `adb`/PC installs other than the single `null` seen for `dev.questshelf` (`installedByAnother`), whether `lastUpdateTime` changes on an accepted same-version install and a moved OBB keeps its modified time (`resolveAbandoned`), and whether "Stop install" makes Android drop a committed install, and what the task then says; whether Delete download and Pause are refused at the right moments; writing into `Android/obb` with only "Install
  unknown apps" has been seen for files that are new (601 of them, placed from an unpack); **not** the
  atomic swap of a file that already exists, nor the deleting of an old or abandoned one; the foreground service
  and notification; exact sizes via usage access; **all of archive mode**; **all of the updater and
  ledger** (Android accepting an update over the installed copy and keeping saves, what
  `AndroidPackageFacts` reads, how long hashing or reading a multi-gigabyte file takes, what the package
  scan returns); `If-Range` resume against a real server, and a server file of another size than the catalog's; **the parts of the mirror that were never exercised** (a part resumed after an interruption, a release the mirror stops serving mid-download, the word "unpacking" in the service notification, and a bar that steps over files already written on a resumed unpack); and **all of the UX upgrade as seen in a
  headset** (legibility, target sizes, whether bars move on huge files, timing of the stall and retry
  texts, the notice bar at the panel edge). `docs/HEADSET-TESTING.md` is the list.
- No direct tests: `DownloadService`, `AndroidAppFacts`, `AndroidPackageFacts`, `androidScan`,
  `formatBytes`/`formatSpeed`/`formatEta`, and the exact timing of the retry loop in `downloadAll`
  (its outcomes are covered by `TaskPhasesTest` and `PipelineSafetyTest`). Add a seam as part of your change if you need one.

## 7. Definition of done and working rules

A change is done only when **all** of these hold:

1. `scripts\verify.ps1` was run **by you, in this session, after your last edit**, and ended with
   `RESULT: OK`. Your report quotes its summary lines.
2. New or changed pure-JVM logic has tests. A bug fix comes with a test that **fails without the fix**;
   say you saw it fail.
3. UI changes: screenshots re-rendered and looked at (in a parallel run, see section 9).
4. **Anything a screen reads or calls goes into both `AppServices` and `FakeServices`**
   (`app/src/test/java/dev/questshelf/screenshots/FakeServices.kt`), in the same change, or the tests
   will not compile. Screens read through `LocalContainer.current`, never a concrete class.
5. A new or changed update step comes with a `UpdatePipelineTest` case for the order of events (what is
   placed, installed, removed, in which order) and one for the failure at that step. A new task phase
   comes with a `TaskPhasesTest` case for when it is entered and left.
6. Anything in section 5 touched: tests cover the hostile input.
7. A new shell command: a factory in `ShellCommand`, hostile package names and user ids in
   `ShellCommandTest.kt`, a strict parser if you read its output, and an `ArchiveManagerTest.kt` case.
   Anything that deletes needs a test showing it does **not** run when the checks before it are unknown.
8. Docs in sync **in the same change**: a new module, screen, task state, permission, shell command,
   update or archive step, or rule-relevant behaviour means updating this file, `docs/ARCHITECTURE.md`,
   and, if it needs a device, `docs/HEADSET-TESTING.md`. Fix any `path:line` you moved. (In a parallel
   run the brief says who edits the documents; see section 9.)
9. Your report is honest: what you verified and how (command, result), and separately what you did
   **not** verify (anything on-device, anything you only read, anything tested only against fakes).

Working rules:

- **Read a file fully before editing it.** `GameTaskManager.kt`, `UpdatePlanner.kt`, `InstalledApps.kt`,
  `FileDownloader.kt`, `ApkInstaller.kt`, `ArchiveManager.kt` have ordering that matters.
- **Keep changes scoped.** No drive-by refactors; mention separate problems in your report.
- Errors go to the user through state: `TaskState.Failed(message)` (`start`, `tasks/GameTaskManager.kt:290-298`; a failure worded for the user travels as `JobFailedException`, `:71`),
  `CatalogState.error`, `ArchiveResult` via notices, and `launchReporting` (`Notices.kt:95`) for work
  started from a screen; follow `ui/Common.kt:560-575`.
- Never catch `CancellationException` without rethrowing it (`tasks/GameTaskManager.kt:290-291`).
- Blocking file, network or package-manager work belongs on `Dispatchers.IO`. See ARCHITECTURE section 5.
- UI text is plain and friendly for a headset: what happened and what to do next, no class names.
  Status and secondary text is at least 14 sp, body text and buttons 16 sp (`ui/Common.kt:100-115`), buttons at
  least `TargetHeight` (48 dp), bars `BarHeight` (8 dp). Messages not about an archive record are inline and
  must stay as careful: the archive results in `ArchiveManager.kt` (`:309-318`, `:345-352`) and `archivedResultText`, `archiveDialogText` /
  `deleteKeptDialogText` (`ui/StorageScreen.kt:1067,1078`), `NEEDS_HELPER_TEXT` (`:1061`). Do not make any
  of them stronger.
- Do not run commands that delete or overwrite the user's files outside the project.

## 8. Conventions seen in the code

- Kotlin official style, 4-space indent. KDoc explains **why**; keep comments true.
- Long-lived objects are plain classes built once in `AppContainer`, exposed to screens through the
  interfaces in `AppServices.kt` (`UpdateController` `:50`; `ArchiveController` and `HelperController`
  sit next to their implementations). The task manager sees only narrow interfaces so tests can fake
  them: `AppInstaller` (`install/ApkInstaller.kt:70`), `InstalledVersions` (`install/InstalledApps.kt:34`),
  `PackageFacts` (`update/ApkCheck.kt:24`).
- Seams for tests are constructor parameters with production defaults (`ObbInstaller(obbRoot, move,
  remove)`, `deleteTree`, `hash`, `clock`, `retryDelayMs`, `stallAfterMs`, `fetch`, `onStateChange`,
  `installedListTimeoutMs` (those on `GameTaskManager`), `FileDownloader(hash)`, the stores' `read`,
  `InstalledApps(scanner, clock)`, `AdbLinkOpener`, `AppFacts`, `io`, `CatalogRepository(isOnline)`).
- UI state is `StateFlow` read with `collectAsStateWithLifecycle()`. Time-dependent text reads
  `rememberNow()` (`ui/Controls.kt:42`), never the clock directly, so it ticks and tests can freeze it.
- Names from outside go through `RemoteFile.fileName`, `Game.safeId`, `PackageNames.isValid` and
  `SafePaths.childOf`; nothing is used raw.

## 9. Working in parallel

From now on several agents work at the same time. These rules are checkable with `git status`,
`git worktree list` and `git branch --show-current`.

1. **Own worktree, own branch, own files.** Each code agent gets its own git worktree and branch and
   owns the named set of files in its brief. It edits nothing outside that set; if it needs a change
   elsewhere it says so in its report instead. `git status` in its worktree lists only owned files.
2. **No `local.properties` in a worktree** (it is git-ignored). Before building, copy it from the main
   checkout or set `ANDROID_HOME` to the SDK path (`E:\AndroidSDK`). Never commit it.
3. **Commits.** A code agent commits only on its own worktree branch (stage named files), never on `main`
   or the shared feature branch, and never pushes. The lead merges.
4. **`docs/screenshots/` is generated.** A code agent in a worktree does not commit those files; it may
   render them to look at its own change. The lead re-renders after merging.
5. **Documentation.** The documentation agent edits only the five documents (`AGENTS.md`, `CLAUDE.md`,
   `README.md`, `docs/ARCHITECTURE.md`, `docs/HEADSET-TESTING.md`) and may run at the same time as code
   agents. A code agent leaves those files alone unless its brief names them.
6. **Checking.** Every code agent's work is checked by `scripts\verify.ps1` in its own worktree, then
   again by the lead after merging, and reviewed by a separate agent that did not write it.
7. **One build at a time per folder.** Gradle holds locks in `.gradle/` and `app/build/`; never start a
   second `gradlew` or `verify.ps1` in a folder where one is running (a background build counts).
