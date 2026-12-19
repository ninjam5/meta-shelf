# QuestShelf architecture

Audience: AI coding agents (and people) changing this project. Read `AGENTS.md` first for the rules.
Every `path:line` below was read from the code; paths are relative to
`app/src/main/java/dev/questshelf/` unless they start with `app/` or `docs/`. Line numbers drift:
when you edit a file, fix the references here that moved.

Terms:

- **Catalog**: a JSON document listing games. Modelled by `Catalog`, `Game`, `RemoteFile` (`data/Catalog.kt`).
- **APK**: the Android app file (a game may have split APKs). **OBB**: a large game-data file that must
  end up in `Android/obb/<packageName>/`.
- **Task**: the download-then-install job for one game, held by `GameTaskManager` (`GameTask`).
- **Download root**: `context.getExternalFilesDir("downloads")`, falling back to `filesDir/downloads`
  (`tasks/GameTaskManager.kt:141`). Each game has a folder named `Game.safeId` inside it.
- **Part file**: `<final name>.part`, where a file is written until it is complete and verified.
- **Archive / archived app**: an app uninstalled with its data kept (`pm uninstall -k`). Android forgets
  its name and icon, so QuestShelf keeps a record (`ArchivedApp`).
- **Helper**: the "archive helper", a loopback ADB connection that gives QuestShelf shell rights
  (uid 2000) on the headset, used only for archive commands.
- **Update**: installing a catalog entry with a higher version code over an installed copy of the same
  package. It is the normal download-and-install job with a different plan (section 8).
- **Plan** (`UpdatePlan`): what a job downloads, skips, checks and removes, worked out by `planUpdate`.
- **Ledger**: QuestShelf's list of the user's installed apps, kept in a private file, shown at once at
  launch and replaced by a scan (section 9). **Fresh scan**: a successful scan of the current run.
- **Folder record**: `.questshelf-download.json` in a download folder, naming the one catalog entry its
  files belong to. **Install record**: what QuestShelf last installed per package, which game-data files
  it placed or checked, and which it placed for an unfinished update (`filesDir/updates/installed.json`).
- **Pending game data**: game-data files an update placed before it finished (`PendingUpdate`).
- **Quip**: an optional playful second line under a plain status (section 10).

## 1. Big picture and wiring

```
 Settings (catalog URL) --+
 demo_catalog.json -------+--> CatalogSource --> parseCatalog --> sanitizeCatalog --> CatalogRepository.state
                                 (load)                                                    |
 LibraryScreen / SearchIndex / UpdateCenter <----------------------------------------------+
        | user taps Download / Restore / Update
        v
 GameTaskManager.start(game)                                     TaskState.Preparing(CheckingInstalled)
        | 0. fresh scan of installed apps (refreshNow)
        | 1. wait for the download slot; prepare the folder (folder record), plan (planUpdate)
        | 2. check game data in place (Checking), then downloadAll: FileDownloader per file
        |      (Range + If-Range resume, size check, SHA-256 check = Verifying)
        | 3. check the downloaded APK (Checking(App)) before the system prompt
        | 4. wait for the install lock; installAll: new-named game data (PlacingData), APK copied to
        |      the installer (HandingOver), system prompt (Installing), same-named game data
        | 5. finish (Finishing): remove old data, delete the folder, wait for the installed list,
        |      save the install record, Done
        v
 TaskState flow --> taskStatus() words --> Downloads / detail / library cards / Updates / rail indicator

 InstalledApps: ledger (display) + fresh-scan lists versions/apps (decisions)  <-- package scan
 StorageRepository: measures; deletes download folders (via the task manager) and leftover OBB folders.
 ApkInstaller.uninstall: normal uninstall (system prompt, saves deleted).
 ArchiveManager --(PrivilegedShell, ShellCommand)--> loopback ADB: uninstall keeping data.
```

### Construction order and start-up (`QuestShelfApp.kt`)

`QuestShelfApp.onCreate` (`QuestShelfApp.kt:42`) builds one `AppContainer` (`:79`). Properties initialise
in this order, and later ones use earlier ones:

1. `notices` (`NoticeBoard`), then `scope` = `SupervisorJob() + Dispatchers.Default` plus a
   `CoroutineExceptionHandler` that turns an uncaught failure into a notice (`:80-90`).
2. `http` (`OkHttpClient`, 20 s connect, 30 s read), `foreground` = `AppForeground(app, onEnter =
   onAppVisible)` (`:98`; the class is `:52`). `onEnter` runs on the main thread each time a screen
   becomes visible after none was (`:64`).
3. `settings`, `catalog` (`:100-101`), `installedApps` (`:104-109`): at construction it registers the
   package-change receiver and, on IO, loads the saved ledger then scans (`install/InstalledApps.kt:91-109`).
4. `apkInstaller`, `obbInstaller`, `installRecords` = `InstallRecordStore(filesDir/updates/installed.json)`
   (read on first use), `packageFacts` = `AndroidPackageFacts` (`:110-116`).
5. `helperKeys` = `AdbKeyStore(filesDir/helper)`, `privilegedShell` (private), `helper` = a
   `HelperController` wrapper around it (`:119-124`).
6. `archive` = `ArchiveManager(...)` (`:126-140`): own package, `userId = Process.myUid() / 100000`, and a
   `refresh` callback that rescans installed apps and re-measures storage.
7. `tasks` = `GameTaskManager(...)` (`:142-155`), with `installRecords`, `packageFacts` and
   `archivedVersion` reading `archive.archived`.
8. `storage` (`:157`; it re-measures whenever a new scan publishes, `storage/StorageRepository.kt:93-96`),
   then `updates` = `UpdateCenter(...)` (`:159-167`), which starts combining catalog, ledger and install
   records at once (`SharingStarted.Eagerly`).
9. `init` (`:169-198`): `catalog.refresh()`; a collector that calls `tasks.restore(games)` for every
   published catalog; a collector that calls `installRecords.forgetUninstalled` whenever the fresh-scan
   `versions` change (`:175-183`); `archive.start()`; a loop that every 10 minutes, while a screen is
   visible, calls `refreshIfDue` (`:187-192`); and, if a key file exists, one quiet
   `privilegedShell.connectQuietly()` (`:195-197`).
10. `onAppVisible` (`:201`): `tasks.onAppVisible()` (announces downloads waiting for Install, section 4)
    and `refreshIfDue` (`:207`): rescans the installed apps if the ledger's last successful scan is older
    than `REFRESH_INTERVAL_MS` (3 h, `install/InstalledLedger.kt:176`) and none is running, and loads the
    catalog again by the same rule (`UpdateCenter.refreshIfDue`). So at start the ledger scan always
    runs, and later checks happen at most every three hours while the app is on screen, and when it
    comes back on screen. Nothing runs in the background.

`MainActivity` (`MainActivity.kt:11`) hands the container to Compose with `LocalContainer`
(`ui/Common.kt:67`, typed `AppServices`).

### Modules

| Package | Responsibility |
| --- | --- |
| root | `AppServices.kt` (interfaces the screens read), `Notices.kt` (user messages), `QuestShelfApp.kt` (`AppContainer`), `MainActivity.kt` |
| `data/` | catalog model and sanitising (`Catalog.kt`, `CatalogSource.kt`), `CatalogRepository` (and `catalogProblemText`), `Settings` (catalog address, last check time, playful switch, welcome seen) |
| `search/` | `SearchIndex` (in-memory ranked fuzzy search) |
| `download/` | `FileDownloader` (one file, resumable with `If-Range`, abortable, hashing with progress); `DownloadService` (foreground notification and locks only) |
| `install/` | `ApkInstaller` + `InstallProgress` + `InstallStatusReceiver`; `ObbInstaller` (place, list, delete game data); `InstalledApps` (scan, publish); `InstalledLedger.kt` (ledger rules and store); `AndroidPackageFacts` (APK and installed-app facts) |
| `update/` | `UpdatePlanner` (`planUpdate`), `PendingGameData.kt` (`resolveAbandoned`), `Updates.kt` (`updateAvailable`, `updateAllChoice`, list texts), `UpdateCenter`, `ApkCheck` (pre-install check), `DownloadFolderRecord`, `InstallRecordStore` |
| `tasks/` | `GameTaskManager`, `TaskState.kt` (states, flags, job steps, `GameTask`), `InstallMessages.kt` |
| `storage/` | `StorageRepository` (measure, delete leftovers) |
| `privileged/` | `ShellCommand` + `ShellAnswers`, `PrivilegedShell`/`HelperController`/`HelperState`, `AdbShellHelper`, `AdbKeyStore`, `DadbLinkOpener` (real ADB) |
| `archive/` | `ArchiveManager` (procedure, reconcile, step reports), `ArchiveStore`, `AndroidAppFacts`, `ArchiveText` |
| `ui/` | Compose screens (`AppRoot`, `Library`, `GameDetail`, `Downloads`, `Updates`, `Storage`, `Settings`), shared pieces (`Common.kt`, `Controls.kt`), and the pure wording files `TaskText.kt`, `ScreenText.kt`, `Quips.kt` |
| `util/` | `Format.kt` (bytes, speed, ETA, dates, `formatWhen`), `SafePaths.kt` (path containment), `UnreadableCopies.kt` (keep a damaged file) |

## 2. From catalog to installed game

1. **Pick a source** (`data/CatalogRepository.kt:169`): blank catalog URL means `AssetCatalogSource`;
   otherwise `UrlCatalogSource` (HTTP GET on IO, `data/CatalogSource.kt:91`).
2. **Parse and sanitise** (`parseCatalog`, `data/CatalogSource.kt:40`; `sanitizeCatalog`, `:61`). Bad JSON
   becomes a `CatalogFormatException` (`:31`) with a readable message. Relative links are resolved against
   the catalog URL, then entries failing `Game.isValid` are dropped, then duplicate ids, then games whose
   folder name (`safeId`, case-insensitive) is taken. Every file's `name` becomes its sanitised
   `fileName`. A picture address (icon, banner, screenshot) that is not http(s) is dropped, the game stays.
3. **Publish** (`CatalogRepository.refresh`, `data/CatalogRepository.kt:107`): latest-wins; a stale load is
   dropped. A successful load sets `CatalogState.checkedAt` and saves it in `Settings` (per source label);
   a failure shows the saved copy (same source label only, `fromSavedCopy = true`) plus an error written
   by `catalogProblemText` (`:52`): plain words for "offline" (`ConnectivityManager`, `:163`), unknown
   host, timeout, refused connection, never the raw exception text. The old error stays until the new
   load has a result. The cache is written only for `UrlCatalogSource` and read back through
   `sanitizeCatalog` (`:184-190`).
4. **Show and search**: screens build `SearchIndex`, filter and sort. Status comes from
   `statusOf(game, installedVersions, archivedVersions)` (`ui/Common.kt:142`), where the installed
   versions are the **ledger's** (`rememberInstalledVersions`, `:161`): an installed package wins; an
   update is `updateAvailable(catalogVersion, installed)` (`update/Updates.kt:13`); else an archive record
   gives `Archived`/`ArchivedCatalogOlder`; else `NotInstalled`. What the Library shows around the grid
   (loading, failed, empty, no match) is `libraryView` (`ui/ScreenText.kt:44`).
5. **Start** (`GameTaskManager.start`, `tasks/GameTaskManager.kt:153`): `Preparing(CheckingInstalled)`,
   then a job runs `runPipeline` (`:534`). Download, Restore, Update and Install all use it. The job kind
   (`JobKind`: Install, Update, Restore) is worked out at its start (`:542-546`) and only changes wording.
6. **Scan, wait, prepare, plan, download** (`runPipeline` `:540-551`, `downloadAll` `:647`): a fresh scan
   (`refreshNow`); abandoned update data of other entries is cleaned (`cleanUpPending`, `:548`); the job
   waits for the one download slot, saying whose turn it is (`withDownloadSlot`, `:595`); the download
   folder is made to belong to this exact entry (`prepareFolder`, `:447`, `Preparing(ClearingOldDownload)`
   if it deletes one); `Preparing(Planning)` then `currentPlan` (`:492`) runs `planUpdate` with the
   installed version (`installedKnowledge`, `:470`), the install record and the files in
   `Android/obb/<package>`; game data that might already be right is hashed once (`checkInPlace`, `:761`,
   `Checking(GameData)`) and the plan recomputed; free space is checked (`:671-682`, failure
   `NotEnoughSpaceException` becomes `Failed(kind = NotEnoughSpace)`); `plan.download` (plus anything
   still `toCheck`) is fetched one file at a time with up to 5 retries after an `IOException`; a
   `FatalDownloadException` (4xx other than 408/429, checksum mismatch) is not retried. An attempt that
   fails before its first byte counts towards the 5 (`:733-737`).
7. **Check the downloaded APK** (`:555-581`): if an APK step is needed (the catalog `versionCode` is not
   already installed), `checkDownloadedApk` runs in state `Checking(App)`. A block ends the job as
   `Failed(blocked = true)` with its message and changes nothing on the headset.
8. **Gate** (`:583-587`): if the app is not on screen or "Install unknown apps" is off, the task becomes
   `ReadyToInstall(NotOnScreen | NoPermission)` and waits for the user.
9. **Install** (`installAll`, `:798-865`; `withInstallLock`, `:628`: while another game installs the task is
   `WaitingForInstall(holder)`), the order that keeps a working game at every step: fresh scan again;
   pending cleanup of other entries; plan again; (update only) new-named game data placed into
   `Android/obb` first, recorded as pending (`PlacingData`); the APK copied into a PackageInstaller
   session (`HandingOver`, progress in bytes) and committed; Android shows its prompt (`Installing`);
   same-named game data swapped in (a first install places all game data here); then, from the moment
   Android has installed the app, **`finish` runs under `NonCancellable`** (`:864`): old game data the new
   version no longer uses removed (`Finishing(RemovingOldData)`, a failure is a notice, not a failed
   update), download folder deleted (`CleaningUp`), the task waits (up to 30 s) until a fresh scan shows
   the new version (`ConfirmingInstall`), the install record is saved (pending entries of this update
   become placed), then `Done`. If the list never shows it, `Done` still comes, with a notice saying so
   (`:901-906`). Failures: `InstallResult.Failure` becomes `Failed` through `installFailureMessage`
   (`tasks/InstallMessages.kt:30`; `blocked` per `isRefusedForGood`, `:66`); a closed prompt becomes
   `ReadyToInstall(PromptClosed)`.

The system install and uninstall prompts cannot be skipped by a normal app. The code asks for
`USER_ACTION_NOT_REQUIRED` on API 31+ (`install/ApkInstaller.kt:157`); whether Horizon OS honours it is
unverified.

## 3. The services seam (`AppServices.kt`)

Screens never see concrete classes. `LocalContainer` provides `AppServices` (`AppServices.kt:24`), whose
members are interfaces: `SettingsStore` (`:62`: `catalogUrl`, `playfulMessages`, `welcomeSeen` with
setters), `CatalogStore`, `AppInventory` (`:93`: `versions` and `apps` for decisions, `ledger` for display,
`refresh`, `launch`), `PackageActions` (`canInstall`, `permissionIntent`, `uninstall`), `TaskController`
(`:122`), `StorageController` (`:145`, with `measuringNow`), `ArchiveController`
(`archive/ArchiveManager.kt:92`, with `progress`: the step each running operation is at),
`HelperController` (`privileged/PrivilegedShell.kt:51`), `Notices` (`Notices.kt:52`: `post`, `dismiss`,
`dismissAll`), `UpdateController` (`AppServices.kt:50`: `state`, `checkNow`), plus `scope`. `AppContainer` is the
only production implementation.
`app/src/test/java/dev/questshelf/screenshots/FakeServices.kt` implements the same interface with fixed
state and records every call in `calls`; screenshot and UI tests render the real screens against it.

Consequence: a new thing a screen reads or calls must be added to the interface **and** to `FakeServices`.
`ApkInstaller.install` is not on `PackageActions` (screens never install directly).

The task manager and update code see even narrower interfaces, so tests can fake them: `AppInstaller`
(`install/ApkInstaller.kt:55`; `install` takes an `InstallProgress`, `:42`), `InstalledVersions`
(`install/InstalledApps.kt:34`: fresh-scan `versions` and `refreshNow`), `PackageFacts`
(`update/ApkCheck.kt:21`).

## 4. The task state machine (`tasks/TaskState.kt`, `tasks/GameTaskManager.kt`)

State is `GameTaskManager.tasks`: `StateFlow<Map<gameId, GameTask>>`. A game with no entry has no task. A
`GameTask` (`tasks/TaskState.kt:187`) holds the game, its `TaskState`, the job's `steps` (empty when not
running), `stopping` (Pause or Stop was pressed and the job has not stopped yet) and `job`
(`JobKind`). The map changes only through `setState` (`GameTaskManager.kt:386`), `replaceState` (`:399`,
sets a state only if the current one still allows it, so a late progress report cannot overwrite a stop)
or `_tasks.update` in `pause`, `cancel`, `dismiss`, `restore`, `followCatalog`, `deleteDownloadFolder`.
Nothing is persisted: after a restart, tasks are rebuilt from the files on disk (`restore`), and only
from folders that belong to the catalog's current entry.

Flags on `TaskState` (`tasks/TaskState.kt:143-167`): `isBusy` (a job is running: everything except
`Paused`, `ReadyToInstall`, `Done`, `Failed`); `isActive` = busy or `ReadyToInstall` (counts in the Downloads
badge); `keepsServiceRunning` (`Preparing`, `WaitingForDownload`, `Downloading`, `Verifying`, `Checking`: the
foreground service and its wake lock; waiting for an install does not); `canStop` (Pause or Stop works:
everything from `Preparing` to `Installing`, not `PlacingData`, `Finishing`); `stopsBeforeInstall`
(`WaitingForInstall`, `HandingOver`, `Installing`: the button says "Stop install" and the result is
`ReadyToInstall(Stopped)`).

| State | Meaning |
| --- | --- |
| `Preparing(step)` | Before the download: `CheckingInstalled` (fresh scan), `ClearingOldDownload` (deleting a folder of another version), `Planning` (what to download, free space). Busy bar. |
| `WaitingForDownload(holder, position)` | Waiting for the one download slot; `holder` is the title downloading now, `position` the place in line. |
| `Checking(done, total, kind)` | `GameData`: hashing game data already in `Android/obb`, measured bar; `App`: reading the downloaded APK, busy bar. |
| `Downloading(done, total, bytesPerSecond, retry, stalled)` | Files downloading. `total` is -1 if unknown. `retry` (`Retry(n, max, atMs)`) while a dropped connection waits; `stalled` after 5 s with no byte. |
| `Verifying(done, total, fileName)` | Checking a finished file against the catalog's SHA-256, measured; Pause works during it. |
| `Paused(done, total, toCheckBytes, byUser)` | Stopped, partial data kept. `byUser` false when QuestShelf closed (restored from disk). |
| `ReadyToInstall(why)` | Nothing left to download; waiting for the user. `why`: `Downloaded`, `NotOnScreen`, `NoPermission`, `PromptClosed`, `Stopped`. |
| `WaitingForInstall(holder)` | Downloaded and checked; another game holds the install lock. |
| `HandingOver(done, total)` | Copying the APK into Android's installer session (measured); when both are equal, waiting for Android's answer. |
| `Installing` | Android showed its install prompt (`InstallProgress.promptShown`); the user must answer. |
| `PlacingData(file, files, done, total)` | Moving game data into `Android/obb`; measured (a rename reports at once, a copy every block). |
| `Finishing(step)` | The app is installed: `RemovingOldData`, `CleaningUp`, `ConfirmingInstall`. Cannot be stopped. |
| `Done` | Finished. |
| `Failed(message, blocked, kind)` | An error; the message is shown. `blocked`: the same file will meet the same refusal; `kind`: `NotEnoughSpace` offers the Storage page. |

`GameTask.steps` come from `jobSteps` (`TaskState.kt:196`): `CheckData`, `Download`, `CheckApp`, `Install`,
`Finish`, only those the job runs. `stepText` (`:214`) turns the state into "Step 2 of 4: downloading"; the
list is fixed when the plan is known (`GameTaskManager.kt:653-666`, adjusted at `:557-561`).

| From | To | Trigger and location |
| --- | --- | --- |
| none, `Done`, `Paused`, `ReadyToInstall`, `Failed` | `Preparing(CheckingInstalled)` | `start(game)` (`GameTaskManager.kt:153`). Ignored while `isBusy`. Resume, Install, Try again, Check again, Update, Update all and Restore all use it. |
| `Preparing` | `WaitingForDownload` | Another job holds the slot (`withDownloadSlot`, `:595`; `showLine`, `:618` keeps `holder` and `position` current). |
| `Preparing(Planning)` | `Checking(GameData)` | Game data in place needs hashing (`checkInPlace`, `:761`); then on to `Downloading`. |
| `Preparing` | `Downloading` | First progress callback (`:713-721`); a complete file on disk reports at once. |
| `Downloading` | `Downloading(retry)` / `Downloading(stalled)` | Retry after `IOException` (`:739`); no byte for `stallAfterMs` (`markStalled`, `:751`). |
| `Downloading` | `Verifying` | A file with a checksum finished (`onVerify`, `:709-712`); back to `Downloading` for the next. |
| `Preparing`..`Verifying` | `Failed` | Any non-cancellation exception caught in `start` (`:163-167`): no files (`:535`), not enough storage (`:677`), `FatalDownloadException`, retries exhausted (`:736`), game data changed while it downloaded (`:812`), `UnsafePathException`, a stale folder that cannot be deleted, disk errors. |
| `canStop` states | `Paused`, `ReadyToInstall(Stopped)` or `Failed` | `pause(id)` (`:178`): sets `stopping` at once, cancels and joins, then `stateFromDisk` (`:515`) for a download phase (`ReadyToInstall` if every file of the plan is complete, `Paused(0, total)` if the folder is stale, else `Paused(bytesOnDisk, total)`) or `ReadyToInstall(Stopped)` for `stopsBeforeInstall` states (the prompt's session is abandoned). If the job ended on its own meanwhile, that result is kept. |
| `Downloading`/`Verifying` | `Checking(App)` | Download done and an APK step is needed (`:566`). |
| `Checking(App)` | `Failed(blocked)` | `checkDownloadedApk` blocks the file (`:575-578`); nothing was changed on the headset. |
| `Checking(App)` | `ReadyToInstall(NotOnScreen \| NoPermission)` | Check passed (or no APK step), app not on screen or "Install unknown apps" off (`:583-587`). |
| `Checking(App)` | `WaitingForInstall` | Another game holds the install lock (`withInstallLock`, `:628-631`). |
| `Checking(App)` / `WaitingForInstall` | `PlacingData` / `HandingOver` | `installAll` (`:798`): `PlacingData` for new-named game data of an update (`:927`), then `HandingOver` (`:825`). |
| `HandingOver` | `Installing` | `InstallStatusReceiver` started the system prompt (`install/ApkInstaller.kt:204-205`). |
| `HandingOver`/`Installing` | `ReadyToInstall(PromptClosed)` | The user closed the prompt (`InstallResult.Cancelled`, `:840-843`); new-named game data placed before stays beside the old (it is recorded as pending). |
| `HandingOver`/`Installing` | `Failed` | `InstallResult.Failure` (`:844-855`), message via `installFailureMessage` with `InstallFacts` (installed version, new version, archived version). |
| `Installing` | `PlacingData` / `Finishing` | Install succeeded; same-named game data swapped in (`:858-861`), then `finish` (`:868`). |
| `PlacingData` | `Failed` | `IOException` from `ObbInstaller` (caught in `start`). |
| `Finishing` | `Done` | `finish` (`:907`). |
| any with a task | removed, or `Failed` | `cancel(id)` (`:214`, "Delete download", always confirmed first): cancel and join, delete the game's folder, then `abandonUpdate`. Removed on success; `Failed("Could not delete ...")` if files remain. |
| `Done` | removed | `dismiss(id)` (`:250`). |
| any with a task | removed | `deleteDownloadFolder(folder)` (`:359`, from Storage). Throws `IOException` for an unsafe name or files that stay; then cleans up that entry's pending game data. |
| none | `Paused(byUser = false)`, `ReadyToInstall`, `Failed` | `restore(games)` (`:261`) for each catalog game with a folder and no task, via `restoreFromDisk` (`:276`): a stale folder is **deleted** (notice) and nothing is restored; otherwise `stateFromDisk`; a `Paused` with 0 bytes is skipped. `restore` ends with `sweepPending` (`:1052`). |
| any with a task | follows the catalog | `followCatalog` (`:307`), when the catalog lists the game with a different folder record: still busy before the install: stopped, started again with the new entry (notice); `Paused`/`ReadyToInstall`/`Failed`: its folder deleted, pending data abandoned, task removed (notice); `HandingOver`..`Done`: left alone. |
| `ReadyToInstall(NotOnScreen \| NoPermission)` | (notice) | `onAppVisible` (`:1146`), once per task: an Info notice with an "Open Downloads" button. |

Easy to get wrong:

- There is no "Uninstalling" or "Archiving" task state. A normal uninstall is `PackageActions.uninstall`
  from the UI (`ui/Common.kt:484-488`, `ui/StorageScreen.kt:509-516`); its failure goes to `Notices`.
  Archiving is `ArchiveManager` with its own `busy` set and `progress` map (section 7).
- Pressing Install on `ReadyToInstall` calls `start` again and re-runs the whole pipeline; finished files
  are skipped, so the state briefly goes through `Preparing`.
- After an install succeeded but the game-data step failed, a retry skips the APK only when the catalog
  `versionCode` is above 0 and equals the installed version (`:555-556`). `installedKnowledge`
  (`:470`) takes it from the fresh scan; if the scan is unavailable Android is asked about this one
  package, and that answer plans the job but **chooses nothing for removal** (`planUpdate(...,
  installedVersionConfirmed = false)`, `update/UpdatePlanner.kt:97`). Only if that fails too is the game
  treated as not installed.
- `Failed` keeps the downloaded files until Delete download, a successful retry, or Storage removes them.
  A `blocked` failure shows "Check again" instead of "Try again" and "Update all" leaves it out.
- A task is keyed by `Game.id`, its folder by `Game.safeId`; `sanitizeCatalog` keeps one game per folder.
- `Stop install` while the system prompt is open abandons the session, as closing the prompt does.

### Concurrency control inside the manager

- `downloadSlot = Semaphore(1)` (`:106`): one download at a time, held around `downloadAll`
  (`withDownloadSlot`). `slotHolder` and `slotLine` (`:111-112`, guarded by `synchronized`) say who holds it.
- `installLock = Mutex()` (`:107`): one install at a time, held for all of `installAll`
  (`withInstallLock`, `installHolder` `:116`), including waiting for the user to answer the system prompt.
  A prompt nobody answers blocks other installs (they show `WaitingForInstall`); there is no timeout.
- `folderLock = Mutex()` (`:127`): a download folder is checked, discarded or recorded under it
  (`restoreFromDisk`, `prepareFolder`, `followCatalog`).
- `jobs: ConcurrentHashMap<gameId, Job>` (`:105`): `pause`, `cancel`, `deleteDownloadFolder` do
  `jobs.remove(id)?.cancelAndJoin()` before touching state or files. Keep that order. `stopping` (`:121`)
  is the set of tasks being stopped; `announced` (`:124`) the ready tasks already announced.
- A collector in `init` (`:129-138`) runs `DownloadService` while any task `keepsServiceRunning`.

## 5. Threads and dispatchers

| Code | Runs on |
| --- | --- |
| Compose UI, button callbacks, `start/pause/cancel/dismiss` entry points | Main thread |
| `onReceive` of `InstallStatusReceiver` and of the package-change receiver in `InstalledApps` | Main thread |
| `AppContainer.scope` (`SupervisorJob + Dispatchers.Default + exception handler`, `QuestShelfApp.kt:87`): every `scope.launch` | Default dispatcher |
| `runPipeline`, state updates, awaiting `ApkInstaller` results, the stall watcher (`GameTaskManager.kt:698`) | Default (inside the job from `start`) |
| `FileDownloader.download` (OkHttp `execute`, writes, hashing) and its `onProgress` / `onVerify` callbacks | `Dispatchers.IO` (`FileDownloader.kt:55`); a watcher cancels the HTTP call as soon as the coroutine is cancelled (`:155-169`) |
| Disk work in the task manager (plan, hashing game data, OBB place and delete, deletes, `stateFromDisk`, folder records); reading the downloaded APK (`runInterruptible`) | `Dispatchers.IO` |
| `UpdateCenter` list building (`compute`: lists `Android/obb`, builds plans) | `Dispatchers.IO` (`mapLatest`) |
| `InstalledApps.refreshNow()` called by the pipeline | `Dispatchers.IO`, suspends until the scan published |
| `ApkInstaller.writeSession` (copy into the session, progress callbacks); catalog load and cache; `InstalledApps` scans and ledger saves; storage measure and `deleteLeftover` | `Dispatchers.IO` |
| `ArchiveManager`: the procedure and its mutex | Default (called via `launchReporting` on `scope`); file work (`store`, `facts`) on its `io` dispatcher (`Dispatchers.IO` in the app) |
| `AdbShellHelper`: connect and `link.shell(...)` | `io` dispatcher (`withContext(io)`, `privileged/AdbShellHelper.kt:92,151`); the "waiting for approval" hint timer on `scope` |
| UI-started deletes and archive actions | `container.scope.launchReporting(...)` (Default); the suspend functions switch to IO |

Consequences:

- State flows are written from several threads; `MutableStateFlow.update`/`.value =` are thread-safe, so
  keep all state changes going through them. Plain mutable fields read from other threads must be
  `@Volatile` or guarded by a lock (examples: `AppForeground.started`, `CatalogRepository.source`,
  `slotHolder`, `installHolder`, the `lock` in `CatalogRepository`, `InstalledApps` and `AdbShellHelper`).
- Cancelling a download aborts the HTTP call, so `pause`/`cancel` return promptly. Hashing a finished
  file, hashing game data and copying the APK into the session check for cancellation per block
  (`FileDownloader.kt:113-116`, `GameTaskManager.kt:773`, `install/ApkInstaller.kt:113`).
- The step after Android installed the app is not cancellable (`withContext(NonCancellable)`,
  `GameTaskManager.kt:864`): a Pause or Delete pressed then waits for it, because cutting it short would
  leave an installed game with a task that vanished and an install record with the old version.
- Never block the main thread with file, package-manager or shell work. Reading an APK's signature or hashing
  a multi-gigabyte game-data file reads the whole file; both run on IO and are cancellable.
- The system confirmation can only be started while one of our activities is visible: `AppForeground`
  (`QuestShelfApp.kt:52`) and the check at `GameTaskManager.kt:583`.
- A command to the helper can take up to the socket timeout, `HelperState.APPROVAL_WINDOW_MS` = 120 s
  (`privileged/PrivilegedShell.kt:31`, used at `privileged/DadbLinkOpener.kt:19`), which also bounds the wait
  for the user's answer to the "Allow USB debugging?" prompt and the countdown on the Settings page.

## 6. Invariants each module relies on

### data/

- After `sanitizeCatalog`, every `Game` has a valid package name (`PackageNames`), non-blank id and
  title, files that are http(s) with non-negative sizes, unique non-clashing file names, a unique folder
  name; every `RemoteFile.name` is already its `fileName`; every picture address is http(s) or null.
  Downstream code uses these without re-checking (except path joins, which still go through `SafePaths`).
  Hand-built `Game` objects (tests) skip this.
- `RemoteFile.size <= 0` means unknown; `Game.totalBytes` sums sizes. `versionCode` 0 means "not given".
- `CatalogSource.headersFor(url)` is asked for every file download (`QuestShelfApp.kt:150`); images load
  without these headers. Nothing yet limits which host receives them.
- `CatalogState.checkedAt` is set only by a successful load of the current source; `error` is plain text.
- `Settings` holds four things: the catalog address, the last successful check per source, the playful
  switch (default on) and whether the welcome card was dismissed.

### download/

- A file at its final name is complete and verified: it is created only by renaming the part file, last
  (`FileDownloader.kt:122`). `stateFromDisk` and the early return at `:56` rely on this. That holds only
  inside a folder whose folder record matches (section 8): the record, not the file name, says which
  version the file belongs to.
- Resume sends `Range: bytes=<have>-` and, when a validator was saved, `If-Range: <validator>`
  (`FileDownloader.kt:82-87`). The validator is the strong ETag, else Last-Modified, of the response that
  started the part file; it lives in `.<name>.validator` next to it (`validatorFile`, `:243`;
  `saveValidator`, `:141`, written before the first byte). A 200 answer, a 206 whose validator differs or
  a 416 means the file changed: the part is discarded and the download starts over once (`:197-205`).
  A part with no validator is resumed only if the catalog gives a size or a checksum to verify the result;
  otherwise it is dropped (`:75-80`). Unreadable validator counts as missing. Never tested against a real
  server.
- `DownloadService` does not download; it holds a foreground notification, a partial wake lock (12 h cap,
  `DownloadService.kt:74`) and a Wi-Fi lock. Downloads run in the app scope and continue, unprotected, if
  the service cannot start.

### install/

- `InstallStatusReceiver` keeps a process-wide map of waiting requests and prompt callbacks
  (`ApkInstaller.kt:229-236`). Each `newRequest()` must be matched by one `complete()` or `forget()`. If the
  process dies during a prompt the result is lost; the task is rebuilt from disk at the next start.
- The result `PendingIntent` must stay mutable on API 31+ (`:260`); it targets the receiver explicitly,
  which is `exported="false"`.
- `ObbInstaller` takes only validated names (`SafePaths.childOf` throws otherwise). `install` keeps an
  existing file until one atomic swap and never deletes the download before it is in place (`:79-137`,
  `putBack` `:157`); it reports bytes placed through `onProgress` but is not stopped part way.
  `listFiles` returns only plain files; `fileFor` and `deleteFile` (`:46`, `:54`) act on one plain file
  directly in `Android/obb/<package>`.
- `InstalledApps.versions` (every package, system ones too) and `.apps` (user apps, not system, not
  QuestShelf) are the **decision** lists and are empty unless the latest scan succeeded (section 9). The
  ledger is the display list.
- A package archived with data kept does **not** appear in a scan (assumed: Android's package manager does
  not return a package uninstalled with data kept; unverified on a headset).

### update/

- `planUpdate`, `checkDownloadedApk` and `resolveAbandoned` are pure and never read the disk or Android; the
  task manager and `AndroidPackageFacts` feed them. Keep them pure.
- Only these may be deleted from a game's data folder by an update (rule 15 in `AGENTS.md`):
  `UpdatePlan.superfluous` (recorded-placed files the entry drops, replaced expansion numbers) and the
  files of an abandoned unfinished update (`resolveAbandoned`). The first two come from the plan, built
  from the installed version; the plan's list is empty unless that version is confirmed by a fresh scan.
  The third needs a fresh scan too (section 8).
- The install record is advice about what is safe to skip or remove; a missing or unreadable one only
  means more checking or downloading, never more deleting (`placed` and `pending` are what authorise
  deletion, and only under the rules above).

### tasks/ and storage/

- One job per game id; entries are created by `start`, `restore` and `followCatalog` (restart), and
  removed by `cancel`, `dismiss`, `deleteDownloadFolder` and `followCatalog`.
- A game's download folder contains only files of the entry its folder record names, their `.part` files,
  their `.validator` files and the record (`.questshelf-download.json`, `.tmp`). `deleteTree` on it is safe
  because `safeId` is one plain segment and `SafePaths.childOf` checks the canonical parent.
- Pipeline order is fixed (section 2, step 9). Game data moved out of the download folder is no longer
  there; a retry plans from what is in `Android/obb` and does not download it again.
- `StorageRepository` deletes only `deleteLeftover` targets and, through the task manager, download
  folders; both decide from the fresh-scan lists. Folder sizes leave out the record file
  (`StorageRepository.kt:229`). `measuringNow` is true while any measurement runs or waits
  (`:118-125`); a newly published scan triggers a measurement (`:93-96`).
- `exactSizes` is true only with usage access **and** every per-app stats call succeeding. With exact
  stats the OBB size is inside the app's figures and `obbBytes` is 0.
- The leftover list shows every `Android/obb` folder whose package is not installed (fresh scan), which
  includes the OBB of an archived app if its removal failed.

### ui/

- Screens hold no business logic beyond filtering and sorting. Words come from pure functions
  (section 10). `GameActions` (`ui/Common.kt:368`) is the one place mapping a `TaskState` (or none, plus
  `InstallStatus`) to buttons. A new `TaskState` or `InstallStatus` needs a branch in `GameActions`,
  `stateStatus`, `shortTaskLabel`, `taskStatusBar`, `activitySummary`'s ranking and the users of `statusOf`
  (`LibraryScreen`, `GameDetailScreen`); the `when` expressions are exhaustive.
- Screens read installed state from the **ledger** (`rememberInstalledVersions`, `Common.kt:161`;
  `StorageScreen.kt:140`). Buttons that act (Update, Archive, Uninstall, delete leftover) call code that
  decides from a fresh scan itself; where the row came from the saved or last-good list the button first
  calls `whenListChecked` (`Common.kt:262`), which shows why it cannot act yet instead of a refusal that
  has nothing to do with the row.
- Work started from a screen uses `container.scope.launchReporting(container.notices, ...)`
  (`Notices.kt:91`) so a failure becomes a notice. `AppRoot` shows the oldest pending notice in a bar below
  the page, never over it, until the user presses OK (`ui/AppRoot.kt:285`).
- The detail page is an overlay in `AppRoot` keyed by game id, looked up in the current catalog and then
  in the tasks (so a task whose game left the catalog still opens); a page that cannot be shown is
  forgotten (`ui/AppRoot.kt:90-92`).
- The only `privileged/` import under `ui/` is `HelperState`; no screen can run a command.
- Every button that leads to a system settings screen calls `openSystemScreen` (`ui/Common.kt:230`) with a
  `SystemScreen` entry (`:204`). Any failure but a cancellation gives a notice naming an
  `adb shell appops set <package> ...` alternative (`systemScreenProblem`, `:213`). The install-permission
  alternative has never been run on a headset. `openApp` (`:254`) does the same for an app that cannot
  be started.
- Text about an archived record comes from `archive/ArchiveText.kt` only.
- No text may suggest uninstalling to fix a refused update (rule 13 in `AGENTS.md`).

## 7. Archive mode

Archive mode removes a game but keeps its saves. It relies on Android's "uninstall but keep data"
(`pm uninstall -k`), which needs shell rights, which QuestShelf gets from a connection to the headset's
own `adbd` on `127.0.0.1:5555`. The user starts that listener from a PC with `adb tcpip 5555` (needed
again after each headset restart), then presses Connect in Settings and approves a prompt. Restore needs
nothing special: Android re-attaches the kept data when the same package (same signer, same or newer
version) is installed again, so restore is the normal download and install (`JobKind.Restore`).

### The helper's connection (`privileged/`)

`AdbShellHelper` (`privileged/AdbShellHelper.kt:46`) owns the state `HelperState` (`PrivilegedShell.kt:7`).
Only the app container and `ArchiveManager` hold the full `PrivilegedShell`; screens get `HelperController`.

| State | Meaning |
| --- | --- |
| `NotConnected` | Never tried, or the user disconnected. |
| `NotConnectedAtStart(advice)` | The quiet try made at app start-up did not reach the helper. Not an error: the user did not ask for it. `advice` is calm text (after a headset restart: run `adb tcpip 5555` again and press Connect). Shown without the error colour; Connect is offered. |
| `Connecting` | An attempt is running. |
| `WaitingForApproval` | Still connecting after 1.5 s: the headset is probably showing "Allow USB debugging?". Settings shows a bar that runs down over `APPROVAL_WINDOW_MS` (`ui/SettingsScreen.kt:260`). |
| `Connected` | Connected and `id` showed uid 2000. |
| `Failed(reason)` | The last attempt failed or the link broke; `reason` is advice for the user. |

Transitions:

- `connect()` (`:64`, the user pressed Connect) and `connectQuietly()` (`:72`, called once at start-up when a
  key file exists) share one routine (`:74`): from `NotConnected`/`NotConnectedAtStart`/`Failed` to
  `Connecting` (ignored in the other three). Each attempt has a generation number; a result from an old
  attempt is discarded and its link closed.
- `Connecting` to `WaitingForApproval`: a timer (`approvalHintDelayMs`, default 1500 ms) if still connecting.
- To `Connected`: `DadbLinkOpener.open()` succeeded (key loaded or created, `shell_v2` supported) **and**
  `openAndCheck` saw `uid=2000` (`:126-136`). Any other uid fails with `WRONG_IDENTITY`.
- To `Failed` (a user-pressed Connect that failed): the cause picks the advice (`describeConnectFailure`,
  `:195`): refused connection means run `adb tcpip 5555`; `AdbAuthException` or end-of-stream means the key
  was not allowed; socket timeout means the prompt was not answered; anything else gets a generic line with
  the reason.
- To `NotConnectedAtStart` (a quiet try that failed): the same cause analysis through `describeQuietFailure`
  (`:213`), except that "nothing is listening" gets the calm `START_NOT_LISTENING` text. A later Connect
  that fails gives a real `Failed`.
- `disconnect()` (`:138`): any state to `NotConnected`, invalidates a running attempt, closes the link.
- `run(command)` (`:147`): one command at a time (mutex). Without a `Connected` state it throws
  `HelperNotConnectedException`. If the link breaks while running, state becomes `Failed(CONNECTION_LOST)`
  (only if that link is still the current one) and the exception is rethrown to the caller.

### Records (`archive/ArchiveStore.kt`)

An `ArchivedApp` has: package name, label, version code and name, archive time, `freedBytes`, `hasIcon`,
and the facts of the procedure: `finished`, `keptConfirmed` (Android listed it as uninstalled-with-data),
`dataFolderBefore` and `dataFolder` (`Check` = Yes/No/Unknown for `Android/data/<pkg>`), `obbRemoved`,
`internalDataRemains`. The file `filesDir/archive/archived.json` is rewritten whole under a temp name and
moved over the old one atomically; icons are PNGs in `archive/icons/<package>.png`. An unreadable file is
moved aside to a new numbered copy (`archived.json.unreadable`, `-2`, ... via `UnreadableCopies`, never over
an earlier copy) and the user is told (`:77-110`). Records dropped on load for an invalid package name are
reported too, once: the original file is copied to a new numbered copy and the list is saved without them
(`:88-89`, `:119-136`). `ArchiveController.archived` shows only `finished` records.

### The archive procedure (`ArchiveManager.archiveLocked`, `archive/ArchiveManager.kt:221`)

One archive operation runs at a time (`mutex`), and `busy` holds the package so the UI shows progress.
`report` (`:148`) writes the step reached into `ArchiveController.progress` (`ArchiveProgress(work, label,
step, of)`; 8 steps for archiving, 4 for "Delete kept data", `:474-475`); it is only a report and decides
nothing. `archiveProgressText` (`archive/ArchiveText.kt:133`) words it ("Archiving Echo Caverns: checking
what Android kept (step 6 of 8)"), plain, with no promise about saves. `whileBusy` clears both on exit.

| Step | What happens | What it decides |
| --- | --- | --- |
| 1 | The package must be in `inventory.apps` (user-installed, not system, not QuestShelf), valid, and not the own package | Otherwise `Refused`, nothing touched |
| 2 | Helper state must be `Connected` | Otherwise `Refused` with setup advice |
| 3 | `facts.details` (name, version, sizes) read; icon saved if possible; `Android/data/<pkg>` checked | Not installed any more: `Refused`. Helper error on the data check: `Failed`, nothing changed. Icon failure is ignored (cancellation is not) |
| 4 | Record saved with `finished = false` | If it cannot be saved: `Failed`, nothing changed |
| 5 | `pm uninstall -k --user <id> <pkg>` | Only a clear `Success` continues; otherwise the record is dropped and `Failed` reports the system's words |
| 6 | `pm list packages` (installed?), `pm list packages -u` (kept?), `Android/data` checked again | Still installed: drop record, `Failed`. Not kept: drop record, `NotKept`. Either check unreadable: record finished as **unconfirmed** (`keptConfirmed = false`), `Unverified`, **nothing else deleted** |
| 7 | `rm -rf /sdcard/Android/obb/<pkg>` | Only reached if step 6 passed. A failure (exit status or lost connection) is not fatal: the files stay and Storage lists them as leftover data |
| 8 | Record saved as `finished = true`, `keptConfirmed = true`, with sizes; lists refreshed | `Archived` with a message; the freed figure counts the OBB only if it was removed |

If anything throws between steps 5 and 8 (for example the connection drops), `settle` (`:354`) asks Android
what is true now: still installed means the record is dropped and nothing was archived; not installed
means the record is kept as finished but unconfirmed; unknown leaves the record for the next start.
`archive()` is documented as never throwing for an expected problem; anything unexpected reaches the
screen's `launchReporting` and becomes a notice.

### Reconciliation and reinstall

- At every start `ArchiveManager.start` (`:163`) loads the records (a message if unreadable), then
  reconciles: for each record ask Android whether the app is installed (null means unknown, so the
  record is left for next time). Installed: the record is removed. Not installed and unfinished: the
  record becomes finished but unconfirmed (the archive got past the uninstall before the app stopped).
  Not installed and finished: unchanged.
- Afterwards `start` keeps collecting `inventory.versions`; when a finished record's package appears and
  `facts.isInstalled` agrees, the record is removed (`forgetReinstalled`, `:191`). It is skipped while the
  list is empty, and it takes the same mutex, so it never runs inside an archive.
- Restore (`GameActions`, `ui/Common.kt:445`; the archived row on Storage, `ui/StorageScreen.kt:872`):
  `tasks.start(game)`. While the restore task runs the archived row shows the task's own buttons and
  progress (`GameActions`, `TaskProgress`) instead of a bare label. If the install fails with a conflict
  while the package is archived, the message explains the signer/older-version rule
  (`tasks/InstallMessages.kt`). `restoreOption` (`archive/ArchiveText.kt:112`) decides what the Storage row
  offers: `Available` (catalog has the same or newer, or does not say), `CatalogOlder` (explanation, no
  button), `NotInCatalog` (explanation; QuestShelf cannot reinstall it).
- An app archived without being in the catalog is allowed (any user-installed app can be archived); it can
  only be restored by installing it some other way, which removes the record.

### "Delete kept data" (`deleteKeptDataLocked`, `archive/ArchiveManager.kt:380`)

Allowed only for a finished record with the helper connected, and only when Android says the app is **not
installed** (installed again: the record is removed and nothing is deleted; unknown: refused). Then, in
order: full uninstall (`pm uninstall`, outcome not trusted on its own), `rm -rf` of the OBB folder, `rm -rf`
of the data folder (an exit status other than 0 from either: `Failed`, record stays), then `pm list packages
-u` decides the ending:

- Not listed: `KeptDataDeleted`, the record is removed.
- Still listed: `KeptDataPartlyDeleted`. The shared-storage files are gone but Android still holds the
  app's internal data; the record stays with `internalDataRemains = true`, `obbRemoved = true`,
  `dataFolder = No`, and the row says to reinstall and uninstall normally to clear it.
- Unreadable: `Failed` ("could not check"), record unchanged. Try again.

### What the UI offers (`ui/StorageScreen.kt`, `ui/SettingsScreen.kt`)

Storage lists user-installed apps with Open, Archive and Uninstall (Uninstall is a `DangerButton`, 24 dp
from the others); the Archive dialog (`archiveDialogText`) says what is removed, what is kept, how to bring
it back, and that it has not been tried on every software version. Without a connected helper, Archive and
Delete kept data open an explanation with a button to Settings. The archived list is split by
`archivedSections` (`archive/ArchiveText.kt:49`): confirmed records under "Archived, saves kept",
unconfirmed ones in their own group "Removed, saves not confirmed", each with its own intro
(`ui/StorageScreen.kt:332-360`). Rows show date, size, icon (`ArchivedIcon`), notes from `archivedNotes`,
Restore and Delete kept data. A running archive shows its step text and a bar on the app's row, and, if
Android removed the app from the list part way, on its own placeholder row (`archivingGone`,
`ui/StorageScreen.kt:188-190,327-329`), so the progress does not vanish; the same line is the rail's
activity indicator. Library cards and the detail page word archived titles with `archivedStatusLabel` and
`archivedDetailLine` (looked up through `rememberArchivedRecords`, `ui/Common.kt:190`), and offer Restore
instead of Download. Settings has the helper card with the setup steps, state line, Connect/Disconnect
and the approval countdown (`ui/SettingsScreen.kt:189-284`). Only the confirmation dialogs, the
helper-needed text and the archive result messages in `ArchiveManager` are worded outside `ArchiveText.kt`.

## 8. The updater (`update/`, `GameTaskManager`)

An update is the normal job (`start`, section 2) for an installed game whose catalog entry has a higher
version code. What is new is the planning, the folder and install records, the APK check, and the order.

### When an update exists (`update/Updates.kt`)

`updateAvailable(catalogVersion, installedVersion)` (`:13`) is the one rule: installed, catalog version
above 0, installed version lower. Used by `statusOf`, the Library "Updates" filter, the rail badge and the
Updates page. `availableUpdates` (`:22`) lists the games, newest entry per package, sorted by title; an
archived game is restored, never listed. "What version is out there" is only the catalog.

`UpdateCenter` (`update/UpdateCenter.kt:33`) exposes `state: UpdatesState` (items, `checking`,
`lastCheckedAt`, `error`), built by combining `catalog.state`, the **ledger** and the install records
(`:45-48`); each item has the `UpdatePlan`, the installed version and `installedByAnotherApp`
(`packageFacts.installerOf != own package`; true also when no installer is named, for example `adb install`).
`checkNow()` loads the catalog and rescans (`:51-54`); `refreshIfDue()` loads the catalog if the last
success is older than 3 h (`:57-60`). The page only describes; Update runs the normal job, which decides
from a fresh scan.

"Update all" (`ui/UpdatesScreen.kt:70-85`) asks `updateAllChoice` (`update/Updates.kt:37`): updates already
busy are left alone; those whose task is `Failed(blocked = true)` for exactly this catalog entry are left
out (a retry would meet the same refusal; a newer entry may work) and `updateAllLeftOutText` (`:43`) tells
the user which, never suggesting an uninstall; the rest start through the normal job.

### The plan (`planUpdate`, `update/UpdatePlanner.kt:97`)

Inputs: the `Game`, the installed version (null = not installed), the `InstallRecord` (or null), the plain
files in `Android/obb/<package>` (`DiskFile`: name, size, modified time) and `installedVersionConfirmed`
(true only when the version comes from a fresh scan). Output `UpdatePlan` (`:17`): `isUpdate`, `download`
(all APKs, then new-named data, then same-named data), `skipped`, `toCheck`, `placeBeforeApk`,
`placeAfterApk`, `superfluous`, and figures (`downloadBytes`, `skippedBytes`, `freeSpaceNeeded(alreadyDownloaded)`;
-1/null when a size is unknown). APKs are always downloaded in full. For each game-data file (names
compared case-insensitively):

| On the headset | Catalog gives | Result |
| --- | --- | --- |
| no file of that name | any | download; placed **before** the APK when updating, after it otherwise |
| file, size differs from a known catalog size | size | download; placed **after** the APK (replaces) |
| file, no checksum, catalog size known (matches) | size | `skipped` |
| file, no checksum, no size | none | download (a name alone proves nothing) |
| file, checksum given, a recorded hash for this exact file (same size; same modified time, or recorded 0) | sha256 | `skipped` if equal, else download after the APK |
| file, checksum given, no usable recorded hash | sha256 | `toCheck`: hashed first (`Checking`), then planned again |

Recorded hashes include those of pending files, so game data an unfinished update already placed is
skipped on a retry, not downloaded again.

`superfluous` (updates only, `:148-163`, empty unless `installedVersionConfirmed`): names in the folder that
the new entry does not list (any case) and that are (a) recorded as placed by QuestShelf, only if the
entry lists game data at all, or (b) an expansion file `main.<n>.<package>.obb` / `patch.<n>.<package>.obb`
of this exact package when the entry lists the same kind with another number (`ExpansionName`, `:166`,
strict pattern, big numbers compared as numbers). Anything else is never chosen. `freeSpaceNeeded` (`:58`)
= rest of the download + a second copy of the APKs + the largest game-data working copy + 256 MB; files
still `toCheck` count as downloads.

### Game data of an update that did not finish (`update/PendingGameData.kt`)

New-named game data is placed before the APK (step 9 of section 2) so a refused or closed prompt leaves a
working game. Those files are written to the install record as `pending` (`PendingUpdate`: the catalog
entry, its folder, the version installed at that moment, the files as placed with size and modified time;
`placeObbs`, `GameTaskManager.kt:915-956`), not as `placed`. When the update finishes (`saveInstallRecord`,
`:1067`) they become `placed`. When it is abandoned they are resolved by `resolveAbandoned` (`:78`), a
pure function the task manager calls from `cleanUpPending` (`GameTaskManager.kt:995`):

| Installed now | Result |
| --- | --- |
| `Unknown` | entry kept as it is; nothing decided |
| not installed, or still the version recorded in `installedVersion`, and the scan is fresh | the update never went in: delete each file that is a single plain name, is exactly as placed (size and non-zero modified time), and is not in `placed`, `checked` or another pending entry; the entry is resolved |
| not installed or same version, but **not** a fresh scan (Android asked about one package) | entry kept; nothing deleted |
| another version | the update went in after all (or something else was installed): nothing is deleted; files still as placed are adopted as `placed`; the entry is resolved |

A file that could not be deleted stays pending for a later try (`applyTo`, `:37`). Triggers: Delete download
(`cancel`, `abandonUpdate` `:240`, not while the prompt may be open or after install), a deleted folder
(`deleteDownloadFolder`), a catalog entry that changed under a task (`followCatalog`), the start of a job
for another entry of the same package and the start of `installAll` (`:548`, `:807`), and the sweep after
every catalog publish for entries nobody can finish (`sweepPending`, `:1052`; `folderHolds`, `:978`).
Nothing runs while another job of the package is busy. With a `title` the user is told when something
could not be removed, could not be checked, or the record could not be saved (`:1028-1044`).

### Checking the downloaded APK (`checkDownloadedApk`, `update/ApkCheck.kt:58`)

Android remains the final judge; this only explains a refusal before the system prompt and keeps a wrong
file from being offered. Facts come from `AndroidPackageFacts` (`readApk` reads and verifies the whole file
once; `installed` reads the installed copy directly from the package manager).

| Downloaded APK | Installed copy | Verdict |
| --- | --- | --- |
| cannot be read | any | proceed (Android will say what is wrong, if anything) |
| package name differs from the catalog entry | any | **blocked**, `WrongPackage` (the catalog entry is wrong) |
| readable | not installed | proceed |
| signed by another publisher (`samePublisher` false) | installed | **blocked**, `DifferentPublisher` |
| rotated key either way, or certificates unreadable | installed | proceed (left to Android) |
| version code lower than installed | installed | **blocked**, `OlderVersion` |
| otherwise | installed | proceed |

The publisher test runs before the version test, so an older file from another publisher is reported as
another publisher. `samePublisher` (`:78`): equal signer sets are the same; with a single signer on both
sides a key lineage that contains the other key counts as the same; several signers must match exactly.
A block sets the task `Failed(blocked = true)` with the text from `ApkCheck.kt:90-102`.

### The folder record (`update/DownloadFolderRecord.kt`)

A download folder holds `.questshelf-download.json` (`FILE_NAME`, written via `.tmp` and an atomic move by
`prepareFolder` before any download): a `FolderRecord` of package name, version code and the sorted files
(name, URL, size, normalized checksum) of the entry. `matches(record, game)` is plain equality with
`recordFor(game)`. `isStale` (`:66`): the folder holds anything besides the record and its temp file and the
record is missing, unreadable or different. Stale folders are deleted before downloading
(`discardIfStale`, `GameTaskManager.kt:432`), never restored as ready, and `followCatalog` handles a
catalog that changes under a running task. The record name starts with a dot, which no catalog file name
can (`RemoteFile.fileName`); the same holds for the resume validators.

### The install record (`update/InstallRecordStore.kt`)

`InstallRecord(packageName, versionCode, placed, checked, pending)` per package, in
`filesDir/updates/installed.json` (an unreadable file is set aside as a numbered `.unreadable` copy and
reported once; invalid names are dropped and reported once). `placed`: game-data files QuestShelf put in
`Android/obb/<package>` for an installed version (name, size, known checksum, modified time); `checked`:
files it found there and hashed; `pending`: see above. Written as files are placed (`placeObbs`,
`GameTaskManager.kt:915`), after hashing (`checkInPlace`, `:781`) and at the end (`saveInstallRecord`,
`:1067`); a failed save is one notice per run (`saveRecord`, `:1105`). `forgetUninstalled`
(`InstallRecordStore.kt:134`) drops records of packages that are gone, only when the fresh list is loaded
and Android confirms. A record with `versionCode` 0 describes files only and is kept.

### What a failure leaves

- Blocked APK, system refusal, cancelled or stopped prompt: the installed game and saves are untouched;
  game data placed before the APK stays next to the old files (recorded as pending); the old data is not
  removed. Delete download later removes the pending files if a fresh scan shows the update never went in.
- Failure while swapping or removing: a retry plans from what is in `Android/obb`; a removal failure is
  a notice and the update is still done.
- Saves: an update goes through `PackageInstaller` as an update, which keeps app data; QuestShelf does not
  back saves up. Unverified on a headset.

## 9. The installed-apps ledger (`install/InstalledLedger.kt`, `install/InstalledApps.kt`)

Two kinds of list, on purpose:

| List | Where | Used for |
| --- | --- | --- |
| `ledger: StateFlow<InstalledLedger>` (entries, `scannedAt`, `source`, `scanning`, `error`) | `AppInventory.ledger` | display: statuses, rows, the Updates list, the scan line |
| `versions` (all packages) and `apps` (user apps) | `AppInventory`, `InstalledVersions` | every decision that installs, deletes, removes old data or archives |

`LedgerSource` (`install/InstalledLedger.kt:46`): `None` (no saved list, no scan), `Saved` (the file from an
earlier run, until the first scan), `Fresh` (the latest scan of this run succeeded), `ScanFailed` (the
latest scan failed; the list is the last good one). **Freshness rule** (`installedForDecisions`, `:84`):
`versions`/`apps` hold the scan only while the source is `Fresh`; `Saved`, `ScanFailed` and `None` give
empty lists, which every decision already treats as "not loaded yet". Actions on ledger rows wait for
`Fresh` and say why otherwise (`listNotCheckedProblem`, `:95`; `whenListChecked`, `ui/Common.kt:262`).

Scan (`InstalledApps.scan`, `install/InstalledApps.kt:141-187`): `androidScan` (`:219`) calls
`getInstalledPackages(0)` and keeps user apps (no system flag, not QuestShelf) with label, version,
installer. An exception, or an empty answer, is a failure (`publishFailure`, `:193`): the ledger keeps its
entries, `versions`/`apps` are emptied, and **one notice per streak of failures** says so (`failureShown`,
reset by the next success, `:166,201`). A success is merged by `mergeScan` (`InstalledLedger.kt:119`: new
apps get `firstSeenAt`, a changed version code `versionChangedAt`, vanished apps are removed), saved to
`filesDir/installed/ledger.json` **before** it is shown (an unsaved result is one notice; the list in
memory is still right), then published. Each scan takes a number; a scan started earlier that finishes
after a later one published is dropped (`:162`), so an old answer cannot bring back a replaced version.
`scanning` stays true until the last of several running scans ends (`running`, `:74,148`).

Timing: at start (saved list first, then a scan: `:104-108`); on package added/removed/replaced broadcasts
(`:93-101`); on the Storage refresh button (`ui/StorageScreen.kt:224-229`) and "Check for updates"
(`UpdateCenter.checkNow`); inside a running job (`refreshNow` before planning, before installing, and polling
until the new version shows); after archive steps; and `refreshIfDue` (3 h; ticked every 10 min while a
screen is visible, and when the app comes back to the front: `QuestShelfApp.kt:64,187-211`). The scan line
(`scanStatus`, `InstalledLedger.kt:154`; `InstalledScanLine`, `ui/Common.kt:169`, re-read every 30 s) on
Storage, Updates and the Library with a status filter says which source the list is and when it was
scanned. `AndroidAppFacts` and `AndroidPackageFacts` are separate, direct package-manager reads for single
packages. A damaged ledger file is moved aside to a numbered `.unreadable` copy (`InstalledLedgerStore`,
`:197`; `UnreadableCopies`, `util/UnreadableCopies.kt:14`).

## 10. The user interface: words, states and components (`ui/`)

### Navigation and always-visible feedback (`ui/AppRoot.kt`)

Five rail tabs (`ui/AppRoot.kt:64`): Library, Updates, Downloads, Storage, Settings, plus the detail
overlay (`Back` is a 48 dp tonal button). The rail is 128 dp wide (`:73`). Badges: Downloads counts tasks
that are active **or failed** and turns red with "!" when any failed, so a failure never lowers the number
(`:87-88,150-159`); Updates shows the number of available updates (`rail-badge-Updates`).

**Activity indicator** (`ActivityIndicator`, `:213`), at the bottom of the rail on every page: built by
`activitySummary` (`ui/TaskText.kt:388`) from all tasks and the archive progress map. It names the job that
needs the user first (the system prompt), then running work, then waiting, then ready-to-install, then a
failure; with several jobs it says "N jobs"; a failure is shown in the error colour and counted
("1 failed") and is never drawn as a success. It shows a measured bar only when the task has a number.
Pressing it opens Downloads (or Storage for archive work).

**Notices** (`Notices.kt`): `NoticeKind` Problem, Info, Success; an optional button (`NoticeAction`
OpenDownloads / OpenStorage); `Cheer` (Installed, Updated, Freed) only on a Success. `NoticeBar`
(`ui/AppRoot.kt:285`) sits **below** the page in the same column, so it never covers a button; it shows the
oldest notice until OK, "N more" and "Dismiss all" when several are waiting; problems, information and good
news differ by icon and colour; only a Success notice with a `Cheer` can carry a playful line
(`noticeQuip`, `:328`). Jobs that end while the user is elsewhere are announced by the effect at
`AppRoot.kt:105-125` through `outcomeNotice` (`ui/TaskText.kt:340`): "X is installed", "X is updated to 1.1",
"X did not finish: ..." (with an Open Downloads button; a restore is worded plainly and gets no cheer);
nothing when the task's own page, Downloads, or the Updates page (for an update) is on screen.
`TaskController.start` announcements for downloads waiting for Install come from `onAppVisible`.

### How task state becomes words (`ui/TaskText.kt`, all pure and tested by `TaskTextTest`)

`taskStatus(task, now, inStateMs)` (`:76`) returns a `TaskStatus`: `line` (plain status, always shown),
`detail` (plain second line), `bar` (`Bar.None`, `Bar.Busy`, or `Bar.Measured(fraction)`), `tone`
(`Normal`, `Muted`, `Good`, `Error`) and `quip` (the `QuipSituation`, null where humour is forbidden).
`stateStatus` (`:86`) has one branch per `TaskState`; the detail of a task that has steps is prefixed
"Step 2 of 4: downloading" (`stepText`). While `stopping`, the detail says "Pausing. What is downloaded is
kept." or "Stopping the install. The download is kept." and no quip is shown. Rules the branches follow:

- A bar is measured only where bytes exist: `Checking(GameData)`, `Downloading`, `Verifying`, `HandingOver`,
  `PlacingData` and `Paused` (its progress, muted). Everything else that works is a busy bar with text
  saying on what; waits with no amount (`WaitingForDownload`, `WaitingForInstall`, `Installing`) have none.
- `Installing` is plain only: "Confirm the install in the system prompt"; after `PROMPT_HINT_AFTER_MS`
  (15 s, `:56`) the detail adds "Can't see it? Look behind this window. Or press Stop install". The task
  card ticks every second only in `Installing` and during a retry countdown (`ui/Common.kt:339`).
- `Downloading` with a retry says "Connection dropped. Trying again in 3 s (retry 2 of 5)"; `stalled` says
  "Waiting for the server"; a speed under 1 MB/s picks the slow-download quip.
- `ReadyToInstall(why)` explains why it waits (not on screen, permission missing, prompt closed, stopped).
- `Finishing(RemovingOldData)` and `Failed` have no quip; `Done` is "Installed" or "Updated to <name>".

`shortTaskLabel` (`:250`) gives the few words for library cards and the indicator ("Downloading 38%",
"Failed. Open for details"); `measuredFraction` (`:275`) drives the thin bar on a card's art. The wording of
confirmations is here too: `deleteDownloadText` (`:299`: how much it deletes, "Nothing that is installed is
touched", that Pause keeps it, and for an update that game data placed for the unfinished update is removed
too) and `uninstallDialogText` (`:315`: names the apps, what it frees only when known, that saves on the
headset are deleted). `downloadedBytes` (`:288`) tells the dialog the size.

### Page states (`ui/ScreenText.kt`, tested by `ScreenTextTest`)

- `libraryView` (`:44`) chooses what the Library shows: `Loading` ("Loading your library from <host>..."
  with a "Use the demo catalog instead" button for an own catalog), `LoadFailed` (the plain reason, "Try
  again", "Open Settings"), `EmptyCatalog` (says entries may have been dropped by the checks), `NoMatch`
  (a search names what was searched and offers "Clear search"; a filter alone says so about the filter,
  `filterEmptyText`, and offers "Clear filters") or `Grid`. A reload with titles shown puts a spinner in
  the refresh button and says "Library updated: N titles" for 3 s; a failed reload keeps the list, shows
  the error banner with "Try again" and `savedCopyText` ("Showing the copy saved today at 09:05").
- `updatesEmptyState` (`:104`): "Looking at what is installed..." until the ledger has any source; then
  "Checking for updates..." while checking or while no catalog has loaded; "Couldn't check for updates" if
  there is none and an error; "Everything is up to date" only when a catalog is loaded, no check runs and
  the installed apps were scanned. Each row shows a one-line summary ("Downloads 1.2 GB · skips 7.3 GB ·
  needs 2.7 GB free", `updateSummaryLine`) with the full plan behind "Details".
- `catalogUrlProblem` (`:116`): Settings refuses an address that is not http(s) before saving.
- Storage says "Measuring storage..." (`MEASURING_TEXT`, `:127`) first and while it re-measures; sizes of
  apps from a saved list say they are not known yet and no amount is claimed in confirmations;
  "No installed apps" is never shown while the list is still being read. A delete in progress shows
  "Deleting..." on its row; several uninstalls show "Uninstalling 2 of 5: <app>" with a bar.
- Downloads: sorted by what needs the user (`downloadGroup`, `ui/DownloadsScreen.kt:38`), a header sum
  (`downloadsSummary`, `:51`), "Clear finished" for several Done rows, an empty state with "Go to Library".
- The Library's first start shows a welcome card (`WelcomeCard`, `ui/LibraryScreen.kt:302`; the flag is
  `SettingsStore.welcomeSeen`): what QuestShelf is, that the library is a demo until a catalog address is
  set, the one permission it needs; "Got it" dismisses it for good. The install-permission banner shows
  after it.

### Playful lines (`ui/Quips.kt`, tested by `QuipsTest`, `UxTest`)

`QuipSituation` (`:24`) is an enum of situations, each with its lines (at most 70 characters; no promises,
nothing about saves, deleting or uninstalling). There is deliberately no situation for archive, kept data,
saves, failures, refusals, deletes, permissions, the helper or the system prompt. `quipLine` (`:274`) picks
a line from shuffled bags: no repeat until all were shown, never twice in a row, the same seed and slot
give the same line. `rememberQuip` (`:310`) returns a line only when `LocalPlayful` (the Settings switch,
provided by `AppRoot` at `:127`) is on, after `QuipConfig.delayMs` (2 s), rotating every 8 s; `Quip` draws it
as a small italic muted second line (`QuipText`, tag `QUIP_TAG`). Where they appear: library loading,
scanning, measuring, checking updates, task phases (`TaskStatus.quip`), empty Downloads, "up to date",
empty search or filter, a tidy Storage, and Success notices for install, update and a deleted download.
Screenshot tests use no delay, no rotation and a fixed seed (`QuipConfig`). "Playful messages" is a switch
on the Settings page (`ui/SettingsScreen.kt:139-157`, `Settings.setPlayfulMessages`); the plain lines carry all
the information.

### Controls and sizes (`ui/Controls.kt`, theme in `ui/Common.kt`)

`PrimaryButton`, `SecondaryButton`, `TonalButton`, `QuietButton` (all at least `TargetHeight` 48 dp),
`DangerButton` (outlined in the error colour; placed `DangerGap` 24 dp from the safe one),
`DangerConfirmButton` (a dialog's confirm that deletes or uninstalls), `ProgressBar` / `BusyBar` (8 dp,
`BarHeight`; a neutral track), `Spinner`. `LocalClock` and `rememberNow` (`:32,42`) feed every
time-dependent text so it ticks (every 30 s, every second where a countdown runs); `LocalStillMotion`
(`:38`) freezes animation in screenshot tests. The typography is larger than Material's (`Common.kt:98`):
secondary text 14 sp, body and buttons 16 sp. Dialog buttons: "Keep" on a dialog whose confirm deletes
something, "Cancel" on the others. "Delete download" is the only wording for removing downloaded files and
always asks (`DeleteDownloadDialog`, `ui/Common.kt:513`) with "Keep", "Pause instead" when pausing is
possible, and the red "Delete download". Uninstall from a game's page uses `UninstallDialog` (`:535`), the
same as Storage, and offers "Archive instead" when the helper is connected.

## 11. Manifest facts that code depends on

(`app/src/main/AndroidManifest.xml`; unchanged by archive mode, the updater and the UX upgrade; no permission was added)

- Permissions: INTERNET, ACCESS_NETWORK_STATE (used by `catalogProblemText`'s offline check),
  REQUEST_INSTALL_PACKAGES, REQUEST_DELETE_PACKAGES, UPDATE_PACKAGES_WITHOUT_USER_ACTION,
  QUERY_ALL_PACKAGES, FOREGROUND_SERVICE, FOREGROUND_SERVICE_DATA_SYNC, POST_NOTIFICATIONS, WAKE_LOCK.
  `MANAGE_EXTERNAL_STORAGE` is not requested.
- `DownloadService` is `foregroundServiceType="dataSync"`, not exported; `InstallStatusReceiver` is not
  exported; `MainActivity` handles configuration changes itself and asks for a 1280x800 dp panel.
- `allowBackup="false"` (so the ADB key and records are not backed up); `usesCleartextTraffic="true"`.
- `POST_NOTIFICATIONS` is declared, but nothing in the code requests it at runtime.

## 12. Tests (what protects what)

`:app:testDebugUnitTest` runs 545 test methods (JUnit 4; Robolectric for UI). `scripts/verify.ps1` fails
if any is skipped. All under `app/src/test/java/dev/questshelf/`:

| File (tests) | Covers |
| --- | --- |
| `CatalogTest` (12), `CatalogRepositoryTest` (6), `CatalogProblemTextTest` (3) | link resolving, dropping invalid/duplicate/non-http/negative/clashing entries, picture addresses, folder uniqueness, file-name safety, broken JSON, bundled demo catalog (expects 5 games); latest address wins, saved copy sanitised, last check time; plain network-failure wording and the offline case |
| `FileDownloaderTest` (18) | whole download, resume, `If-Range` and validator handling, Range ignored, 416, skip complete, checksum with progress, 404 not retried, unknown size, cancellation |
| `SearchIndexTest` (10), `SafePathsTest` (3) | matching and ranking; single-segment and canonical-parent checks |
| `ObbInstallerTest` (10) | move, replace by copy, progress, old data survives, a failed swap puts the download back, listing, `deleteFile` only plain files, hostile names |
| `StorageRepositoryTest` (8) | leftover delete rules (fresh list only, not installed, direct child), record file not counted, measuring flag, re-measure on a new scan |
| `GameTaskManagerTest` (9) | download-folder delete, outside-root refusal, delete failure, data-only restore state, cancel with undeletable files |
| `UpdatePipelineTest` (34) | the whole job with fakes: stale and part files discarded, the order (new-named data, APK, same-named data, removal), skipping unchanged data, hashing once, blocked APKs change nothing, refusal and cancelled prompt leave a working game, no removal without a working scan (and with Android asked about one package), pending game data kept, adopted or removed, `Done` waits for the installed list |
| `TaskPhasesTest` (10), `tasks/TaskStateTest` (5) | the phases a job goes through (getting ready, which game it waits for, hand-over then prompt then finishing, stall, retries that really fail, Verifying and Pause, stop during the prompt, a delete during finishing), flags and job steps |
| `update/UpdatePlannerTest` (34) | every row of the plan table, superfluous rules (the two categories, hostile names), unconfirmed installed version, figures, free space |
| `update/PendingGameDataTest` (10) | `resolveAbandoned`: deletes only the abandoned entry's files, as placed, never the installed game's, nothing without a fresh scan, adoption when the version changed |
| `update/ApkCheckTest` (13), `update/UpdatesTest` (15) | the pre-install verdicts and key lineage; `updateAvailable`, `updateAllChoice` and list texts |
| `update/DownloadFolderRecordTest` (7), `update/InstallRecordStoreTest` (9), `update/UpdateCenterTest` (3) | folder record matching and staleness; install record persistence, numbered unreadable copies and forgetting; the Updates list and check timing |
| `InstalledAppsTest` (11), `install/InstalledLedgerTest` (13) | first-launch ledger, saved list not used for decisions, failed and empty scans, one notice per streak, rescans, a stale ledger never makes data deletable; merge, status line, `listNotCheckedProblem`, refresh timing, store |
| `InstallMessagesTest` (10), `InstallStatusReceiverTest` (2) | failure wording (never advises uninstalling; downgrade, publisher, archived cases) |
| `AppContainerTest` (1, Robolectric) | an uncaught failure in the app scope becomes a notice |
| `privileged/ShellCommandTest` (11), `AdbShellHelperTest` (19), `DadbLinkOpenerTest` (7), `AdbKeyStoreTest` (4) | commands and hostile input; connection states and advice; real `dadb` against `FakeAdbd` (**PC only**); key store |
| `archive/ArchiveManagerTest` (33), `ArchiveStoreTest` (12), `ArchiveTextTest` (15) | every archive step and ending, step reports, reconcile, reinstall, delete kept data; records and unreadable copies; wording of confirmed vs unconfirmed and the step text |
| `ui/StatusTest` (5), `StorageTextTest` (2), `SystemScreenTextTest` (3) | `statusOf`; size and name-list text; system-screen notices |
| `ui/TaskTextTest` (26), `ScreenTextTest` (10), `QuipsTest` (8) | every state's words and bar, confirmations, outcome notices, the activity summary; page states; the playful lines (short, no promises, no forbidden subject, no repeats, seeded) |
| `ui/UxTest` (35) | the UX behaviours end to end on real screens: confirmations, danger buttons, Stop vs Delete, the badge and indicator, announcements, Updates and Library states, welcome card, playful switch and forbidden surfaces, notices, Storage measuring and archive placeholder |
| `ui/UiBehaviourTest` (27), `ArchiveUiTest` (18), `UpdatesUiTest` (17), `InstalledScanUiTest` (5) | Robolectric UI behaviour: notices, system-screen and Open failures, "list not checked" refusals, archive flows, the Updates page and rail badge, "Update all" leaving blocked ones out, the scan line |
| `screenshots/ScreenshotTest` (32) | renders the screens with `FakeServices` into `docs/screenshots/` (`15-updates.png` and `16-updates-empty.png` are the updater's, `17`-`32` the UX states) |

Helpers, not tests: `privileged/FakeAdbd.kt`, `screenshots/FakeServices.kt`, `screenshots/UpdatesWorld.kt`.

No direct tests: `DownloadService`, `AndroidAppFacts`, `AndroidPackageFacts`, `androidScan`, the number
formatters and the exact timing of the download retry loop. The on-device behaviour of everything in
sections 2, 7, 8, 9 and 10 is listed in `docs/HEADSET-TESTING.md` and has not been checked.
