# QuestShelf architecture

Audience: AI coding agents (and people) changing this project. Read `AGENTS.md` first for the rules.
Every `path:line` below was read from the code at commit `8fdfe4d`; paths are relative to
`app/src/main/java/dev/questshelf/` unless they start with `app/` or `docs/`. Line numbers drift:
when you edit a file, fix the references here that moved.

Terms:

- **Catalog**: a JSON document listing games. Modelled by `Catalog`, `Game`, `RemoteFile` (`data/Catalog.kt`).
- **APK**: the Android app file (a game may have split APKs). **OBB**: a large game-data file that must
  end up in `Android/obb/<packageName>/`.
- **Task**: the download-then-install job for one game, held by `GameTaskManager` (`GameTask`).
- **Download root**: `context.getExternalFilesDir("downloads")`, falling back to `filesDir/downloads`
  (`tasks/GameTaskManager.kt:249`). Each game has a folder named `Game.safeId` inside it.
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
- **Point of no return** (`JobGate`): the moment a job's APK is committed to Android (or, for a job with no
  APK to install, the moment it starts putting game data into the installed game). Before it a stop
  cancels the job; after it the job is never cancelled (section 4).
- **Data-only entry**: a catalog entry with game data and no APK. QuestShelf puts its data only into a game
  it installed itself (section 8).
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
        | 0. fresh scan of installed apps (refreshNow); clean up other entries' abandoned game data
        | 1. prepare the folder (folder record), plan (planUpdate); a data-only entry for a game
        |      QuestShelf did not install ends here, refused
        | 2. check game data in place (Checking); if anything is left to fetch, wait for the download
        |      slot, then downloadAll: FileDownloader per file (Range + If-Range resume, catalog size
        |      is the limit, SHA-256 check = Verifying). A ready game skips the slot.
        | 3. check the downloaded APK (Checking(App)) before the system prompt
        | 4. wait to be able to show the system prompt, then wait for the install lock (the first is
        |      re-checked after the lock too); installAll:
        |      new-named game data (PlacingData), APK copied to the installer (HandingOver), then
        |      POINT OF NO RETURN: the APK is committed; system prompt (Installing); Android's answer
        | 5. after Android installed it, never cut short: pending data adopted, same-named game data
        |      placed, finish (Finishing): save the install record, remove old data, delete the
        |      folder, wait for the installed list, Done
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
8. `storage` (`:157-158`, given the task manager as its `GameDataJobs`; it re-measures whenever a new scan publishes, `storage/StorageRepository.kt:111-115`),
   then `updates` = `UpdateCenter(...)` (`:160-168`), which starts combining catalog, ledger and install
   records at once (`SharingStarted.Eagerly`).
9. `init` (`:170-199`): `catalog.refresh()`; a collector that calls `tasks.restore(games)` for every
   published catalog; a collector that calls `installRecords.forgetUninstalled` whenever the fresh-scan
   `versions` change (`:176-184`); `archive.start()`; a loop that every 10 minutes, while a screen is
   visible, calls `refreshIfDue` (`:188-193`); and, if a key file exists, one quiet
   `privilegedShell.connectQuietly()` (`:196-198`).
10. `onAppVisible` (`:202`): `tasks.onAppVisible()` (announces downloads waiting for Install, section 4)
    and `refreshIfDue` (`:208`): rescans the installed apps if the ledger's last successful scan is older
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
| `data/` | catalog model and sanitising (`Catalog.kt`, `CatalogSource.kt`), the Rookie mirror (`VrpMirror.kt`, `VrpList.kt`, `VrpCatalogSource.kt`), the covers a library ships itself (`Thumbnails.kt`), `CatalogRepository` (and `catalogProblemText`), `Settings` (catalog address, last check time, playful switch, welcome seen) |
| `unpack/` | a mirror release read as one archive from its split parts (`VolumeChannel.kt`), and the files inside it written out - temp name first, one move into place, CRC checked against the archive (`ReleaseUnpacker.kt`). Which entry goes where, and whether a place is allowed, is the caller's job (`util/SafePaths.kt`); nothing calls this module yet |
| `search/` | `SearchIndex` (in-memory ranked fuzzy search) |
| `download/` | `FileDownloader` (one file, resumable with `If-Range`, never writes past the catalog size, abortable, hashing with progress); `DownloadService` (foreground notification and locks only) |
| `install/` | `ApkInstaller` + `InstallProgress` (commit point) + `InstallStatusReceiver`, `hasOpenInstall`; `ObbInstaller` (place, list, delete game data); `InstalledApps` (scan, publish); `InstalledLedger.kt` (ledger rules and store); `AndroidPackageFacts` (APK and installed-app facts) |
| `update/` | `UpdatePlanner` (`planUpdate`), `PendingGameData.kt` (`resolveAbandoned`), `Updates.kt` (`updateAvailable`, `updateAllChoice`, list texts), `UpdateCenter`, `ApkCheck` (pre-install check), `DownloadFolderRecord`, `InstallRecordStore` |
| `tasks/` | `GameTaskManager` (and its private `JobGate`), `TaskState.kt` (states, flags, job steps, `GameTask`), `InstallMessages.kt` (install failure wording), `JobMessages.kt` (plain download-failure, not-enough-space, cut-off-downloads and delete-refused sentences) |
| `storage/` | `StorageRepository` (measure, delete leftovers) |
| `privileged/` | `ShellCommand` + `ShellAnswers`, `PrivilegedShell`/`HelperController`/`HelperState`, `AdbShellHelper`, `AdbKeyStore`, `DadbLinkOpener` (real ADB) |
| `archive/` | `ArchiveManager` (procedure, reconcile, step reports), `ArchiveStore`, `AndroidAppFacts`, `ArchiveText` |
| `ui/` | Compose screens (`AppRoot`, `Library`, `GameDetail`, `Downloads`, `Updates`, `Storage`, `Settings`), shared pieces (`Common.kt`, `Controls.kt`), and the pure files `TaskText.kt` (task words), `TaskCounts.kt` (the one count rule behind the rail badge, the Downloads header and the activity indicator), `ScreenText.kt` (page states), `StorageText.kt` (Storage rules and words such as `folderOffer`, `archiveNoticeKind`), `Quips.kt` |
| `util/` | `Format.kt` (bytes, speed, ETA, dates, `formatWhen`), `SafePaths.kt` (path containment), `UnreadableCopies.kt` (keep a damaged file) |

## 2. From catalog to installed game

1. **Pick a source** (`data/CatalogRepository.kt`): the mirror when its switch is on
   (`VrpCatalogSource`, which fetches `meta.7z`, decodes it with the archive password and reads the list
   it holds — and takes the two things riding along in the same pass: the covers under
   `.meta/thumbnails/`, written to `ThumbnailCache` in the cache folder and looked up by package name
   (they cannot be catalog picture addresses, so `GameArt` asks `LocalThumbnails`), and the short notes
   under `.meta/notes/`, which are a few dozen kilobytes and become the entries' `description`); otherwise a blank catalog URL means `AssetCatalogSource`, and anything else
   `UrlCatalogSource` (HTTP GET on IO, `data/CatalogSource.kt:91`).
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
   load has a result. The cache is written for `UrlCatalogSource` and for `VrpCatalogSource` (each in its own file, so the
   mirror list can never replace the saved copy of the user's own catalog) and read back through
   `sanitizeCatalog` (`:184-190`).
4. **Show and search**: screens build `SearchIndex`, filter and sort. Status comes from
   `statusOf(game, installedVersions, archivedVersions)` (`ui/Common.kt:152`), where the installed
   versions are the **ledger's** (`rememberInstalledVersions`, `:172`): an installed package wins; an
   update is `updateAvailable(catalogVersion, installed)` (`update/Updates.kt:13`) unless the Updates page does not offer that entry (its game id is in `UpdatesState.notOffered`, passed to `statusOf` as `notOffered` by `rememberNotOfferedUpdates`, `ui/Common.kt:183`: then it shows as installed); else an archive record
   gives `Archived`/`ArchivedCatalogOlder`; else `NotInstalled`. Before any installed list is known a
   card and the status filters say so instead of showing "Not installed" (`unknownInstallLabel`,
   `filterNeedsListText`, `ui/ScreenText.kt:57,64`). What the Library shows around the grid (loading,
   failed, empty, no match) is `libraryView` (`ui/ScreenText.kt:80`).
5. **Start** (`GameTaskManager.start`, `tasks/GameTaskManager.kt:274`): `Preparing(CheckingInstalled)`, a
   new `JobGate` (section 4), then a job runs `runPipeline` (`:906`). Download, Restore, Update and Install
   all use it. The job kind (`JobKind`: Install, Update, Restore) is worked out at its start (`:914-918`)
   and only changes wording.
6. **Scan, prepare, plan, wait for the slot, download** (`runPipeline` `:906-926`, `prepareDownload`
   `:1048`, `downloadAll` `:1096`): a fresh scan (`refreshNow`); abandoned update data of other entries is
   cleaned (`cleanUpPending`, `:920`); the download folder is made to belong to this exact entry
   (`prepareFolder`, `:760`, `Preparing(ClearingOldDownload)` if it deletes one); `Preparing(Planning)` then
   `planNow` (`:830`) runs `planUpdate` with the installed version (`installedKnowledge`, `:783`), the
   install record and the files in `Android/obb/<package>`. A job that installs no APK (the entry has none, or
   that exact version is already installed) for a game whose install record does not show QuestShelf
   installed it, or for which Android names another installer, ends here as `Failed(blocked = true)`
   (`Planned.refusal`, `gameDataRefusal`, section 8): nothing was downloaded or changed. Game data that might already be right is hashed once
   (`checkInPlace`, `:1235`, `Checking(GameData)`, each hash saved in the install record as soon as it is
   known) and the plan recomputed. The parts beyond the first of a split release are asked for here,
   once (`extraPartsOf` -> `CatalogSource.volumesOf`, which probes `.002`, `.003`, ... at the mirror;
   an ordinary source answers that its file is one file, so this adds nothing). They join the files to
   fetch, after the APK and before game data still to check, so the total, the room check and the
   resume all count the same bytes. They are deliberately not added to `Game.apks`, which means "the
   APK set to hand to Android". Free space is checked (`checkSpace`, `:1083`, here and again when the
   download starts; a shortage becomes `Failed(kind = NotEnoughSpace)` through `notEnoughSpaceText`).
   Only a job that has something left to fetch waits for the one download slot, saying whose turn it is
   (`withDownloadSlot`, `:982`); a job whose files are all downloaded goes straight on to its install.
   `plan.download` (plus anything still `toCheck`) is fetched one file at a time. After an `IOException`
   it is retried up to 5 times (`MAX_RETRIES`, `:1860`), but only an attempt that got further than any
   earlier one into the content now being downloaded resets the count (`furthest`, `:1110-1217`), whether or
   not that attempt started the file over (the report fell below where the attempt began: the server's
   file changed, or it ignored the resume, like a plain home PC server). A start-over that did not get
   further than before is a failure like any other and is also counted on its own (`startOvers`), so a
   server that starts over every time, or now and then, runs out of retries; the sentence then says the
   server sent the file from the beginning each time (`startedOverFailure`, `tasks/JobMessages.kt:101`). A `FatalDownloadException` (4xx other than 408/429, a checksum mismatch, a
   server file of another size than the catalog's) is not retried; a server file of another size is also
   `Failed(blocked = true)` ("Update all" leaves it out; a new catalog entry starts afresh). Both endings are worded for the user
   by `downloadFailure` (`tasks/JobMessages.kt:36`; a bare 404/410 and 401/403 get a sentence of their own about the catalog entry or the server) and reach the task as `JobFailedException` (`:71`),
   which `start` turns into the `Failed` state (`:292`).
7. **Unpack a packed release** (`unpackRelease`, `:975`, called at `:1080`; state `Unpacking(done,
   total)`, step `JobStep.Unpack`): when the library says the entry is one password-protected archive
   (`CatalogSource.releasePasswordOf`, which the mirror answers and an ordinary source does not), the
   downloaded parts are read as one archive (`unpack/VolumeChannel.kt`), the archive's own header decides
   what the release is (`unpack/ReleaseArchive.kt` reading the header only, then `releaseLayout` or
   `releaseLayoutFromInstructions`), and the app and the game data are written into **the game's download
   folder** (`unpack/ReleaseUnpacker.kt`: temporary name, one move, the archive's CRC checked). From here
   the job plans, checks and installs *those* files; the folder record and the install record stay keyed
   to the catalog entry (rule 21). Two answers end the job with nothing written: a release whose shape
   QuestShelf does not handle (an `install.txt` outside its rules, save data in `Android/data`, no app or
   two of them, a file name that would collide) as `Failed(blocked = true)`, and output that would not
   fit as `Failed(kind = NotEnoughSpace)` saying the downloaded archive is kept
   (`notEnoughSpaceToUnpackText`). What an earlier run already wrote at the size the archive promises is
   not written again, so a resumed job does not unpack a multi-gigabyte release twice. An entry that is
   not packed is returned unchanged and runs no step.
   `stateFromDisk` (`:912`) gives a packed entry no total: the other parts are only known by asking the
   mirror, which a look at the disk does not do.
8. **Check the downloaded APK** (`:940-958`): if an APK step is needed (`needsApkStep`,
   `update/UpdatePlanner.kt:159`: there is an APK and the catalog `versionCode` is not already installed),
   `checkDownloadedApk` runs in state `Checking(App)`. A block ends the job as `Failed(blocked = true)`
   with its message and changes nothing on the headset.
9. **Gate** (`awaitInstallAllowed`, `:1149`, called at `:1131` and again at `:1134`, after the install lock
   was obtained): while the app is not on screen or "Install unknown apps" is off, the task becomes
   `ReadyToInstall(NotOnScreen | NoPermission)` and the job **stays alive and waits**, handing the app to
   Android by itself once the reason clears (`installWaitPollMs`, one second; shortened in tests). The
   Install button is then a way to get there sooner, not a step needed to finish a download. Two answers
   are not waited out, because they are the user's: a closed prompt (`PromptClosed`) and a stopped install
   (`Stopped`) both end the job.
10. **Install** (`installAll`, `:1285`; `withInstallLock`, `:1015`: while another game installs the task is
   `WaitingForInstall(holder)`), the order that keeps a working game at every step:
   - a fresh scan again. If it shows something other than what was installed when the job decided
     whether to install the APK (`decidedOn`, `:932`; another app installed or updated the game while
     this job waited), the job stops before anything is placed, installed or removed
     (`installedNotAsDecidedText`, `tasks/JobMessages.kt:114`: its own sentence when the re-check cannot tell what is installed, else `installedChangedText`, `tasks/InstallMessages.kt:83`; `Failed`, not blocked). Then pending cleanup
     of other entries and a new plan made for what the job really does (`planNow(..., installsApk =
     needsApk)`); a plan that still has files to check, or a refusal of `gameDataRefusal`, ends the job
     (`Failed`);
   - (update only, and only when the installed version and the new one are both known and the new one is
     higher: `newNamesFirst`, `:1325`) new-named game data is placed into `Android/obb` first
     (`PlacingData`). Each file is recorded as pending **before** it is moved, and the job fails without
     moving it if that record cannot be saved (`placeOne`, `:1515`);
   - the APK is copied into a PackageInstaller session (`HandingOver`, progress in bytes), then
     **the point of no return**: `InstallProgress.mayCommit` asks the job's gate (`:1346`), and only if no
     stop came first is the session committed (`install/ApkInstaller.kt:250`); Android shows its prompt
     (`Installing`) and the job waits for Android's answer;
   - on `InstallResult.Success`, **everything that follows runs under `NonCancellable`** (`:1381`):
     `adoptPending` makes the update's pending game data the installed app's (`:1396`), the remaining
     game data is placed (same-named files swapped in; a first install places all of it here), and
     `finish` (`:1420`) runs: the install record is saved first (`saveInstallRecord`, `:1719`), then old
     game data the new version no longer uses is removed (`Finishing(RemovingOldData)`, a failure is a
     notice, not a failed update), the download folder is deleted (`CleaningUp`), the task waits (up to
     30 s) until a fresh scan shows the new version (`ConfirmingInstall`), then `Done`. If the list never
     shows it, `Done` still comes, with a notice saying so (`:1467-1472`);
   - failures: `InstallResult.Failure` becomes `Failed` through `installFailureMessage`
     (`tasks/InstallMessages.kt:31`; `blocked` per `isRefusedForGood`, `:67`); a closed prompt becomes
     `ReadyToInstall(PromptClosed)`; a stop that Android honoured becomes `ReadyToInstall(Stopped)`.

The system install and uninstall prompts cannot be skipped by a normal app. The code asks for
`USER_ACTION_NOT_REQUIRED` on API 31+ (`install/ApkInstaller.kt:219`); whether Horizon OS honours it is
unverified.

## 3. The services seam (`AppServices.kt`)

Screens never see concrete classes. `LocalContainer` provides `AppServices` (`AppServices.kt:24`), whose
members are interfaces: `SettingsStore` (`:62`: `catalogUrl`, `playfulMessages`, `welcomeSeen` with
setters), `CatalogStore`, `AppInventory` (`:93`: `versions` and `apps` for decisions, `ledger` for display,
`refresh`, `launch`), `PackageActions` (`canInstall`, `permissionIntent`, `uninstall`), `TaskController`
(`:122`), `StorageController` (`:145`, with `measuringNow`), `ArchiveController`
(`archive/ArchiveManager.kt:97`, with `progress`: the step each running operation is at),
`HelperController` (`privileged/PrivilegedShell.kt:56`), `Notices` (`Notices.kt:56`: `show`, `post`, `dismiss`,
`dismissAll`), `UpdateController` (`AppServices.kt:50`: `state`, `checkNow`), plus `scope`. `AppContainer` is the
only production implementation.
`app/src/test/java/dev/questshelf/screenshots/FakeServices.kt` implements the same interface with fixed
state and records every call in `calls`; screenshot and UI tests render the real screens against it.

Consequence: a new thing a screen reads or calls must be added to the interface **and** to `FakeServices`.
`ApkInstaller.install` is not on `PackageActions` (screens never install directly).

The task manager and update code see even narrower interfaces, so tests can fake them: `AppInstaller`
(`install/ApkInstaller.kt:70`; `install` takes an `InstallProgress`, `:43`; `hasOpenInstall`), `InstalledVersions`
(`install/InstalledApps.kt:34`: fresh-scan `versions` and `refreshNow`), `PackageFacts`
(`update/ApkCheck.kt:24`).

## 4. The task state machine (`tasks/TaskState.kt`, `tasks/GameTaskManager.kt`)

State is `GameTaskManager.tasks`: `StateFlow<Map<gameId, GameTask>>`. A game with no entry has no task. A
`GameTask` (`tasks/TaskState.kt:220`) holds the game, its `TaskState`, the job's `steps` (empty when not
running), `stopping` (Pause or Stop was pressed and the job has not stopped yet) and `job`
(`JobKind`). The map changes only through `setState` (`GameTaskManager.kt:689`), `replaceState` (`:703`,
sets a state only if the current one still allows it, so a late progress report cannot overwrite a stop)
or `_tasks.update` in `pause`, `cancel`, `dismiss`, `restore`, `followCatalog`, `deleteDownloadFolder`
and `dropUninstalledDone`. Nothing is persisted: after a restart, tasks are rebuilt from the files on
disk (`restore`), and only from folders that belong to the catalog's current entry.

Flags on `TaskState` (`tasks/TaskState.kt:167-201`): `isBusy` (a job is running: everything except
`Paused`, `ReadyToInstall`, `Done`, `Failed`); `isActive` = busy or `ReadyToInstall`; `keepsServiceRunning`
(`Preparing`, `WaitingForDownload`, `Downloading`, `Verifying`, `Checking`, `HandingOver`, `PlacingData`,
`Finishing`: the foreground service and its wake lock, so taking the headset off does not suspend a
multi-gigabyte copy; waiting for the user, in `Installing` or `WaitingForInstall`, does not keep it);
`canStop` (Pause or Stop works: `Preparing`, `WaitingForDownload`, `Checking`, `Downloading`,
`Verifying`, `WaitingForInstall`, `HandingOver`, `Installing`; not `PlacingData`, `Finishing`);
`stopsBeforeInstall` (`WaitingForInstall`, `HandingOver`, `Installing`: the button says "Stop install"
and the result is `ReadyToInstall(Stopped)`). The count of tasks shown by the rail badge, the Downloads
header and the activity indicator is `taskCounts` (`ui/TaskCounts.kt:74`, section 10), not these flags.

| State | Meaning |
| --- | --- |
| `Preparing(step)` | Before the download: `CheckingInstalled` (fresh scan), `ClearingOldDownload` (deleting a folder of another version), `Planning` (what to download, free space). Busy bar. |
| `WaitingForDownload(holder, position)` | Waiting for the one download slot; `holder` is the title downloading now, `position` the place in line. |
| `Checking(done, total, kind, file, files)` | `GameData`: hashing game data already in `Android/obb`, measured bar; `App`: reading the downloaded APK, busy bar. |
| `Downloading(done, total, bytesPerSecond, retry, stalled)` | Files downloading. `total` is -1 if unknown. `retry` (`Retry(n, max, atMs)`) while a dropped connection waits; `stalled` after 5 s with no byte. |
| `Verifying(done, total, fileName, file, files, jobDone, jobTotal)` | Checking a finished file against the catalog's SHA-256, measured; Pause works during it. `jobDone`/`jobTotal` keep the bar on the whole download while a file is read. |
| `Unpacking(done, total)` | Writing the files inside a packed release into its download folder, measured by the bytes the archive's header promises (`total` -1 when it says none). Stoppable: what is written stays in the folder, and a later run leaves a file that is already whole. Only a packed release runs it (rule 21). |
| `Paused(done, total, toCheckBytes, byUser)` | Stopped, partial data kept. `byUser` false when QuestShelf closed (restored from disk). `total` is -1 for a packed entry, whose other parts are not known without asking the mirror. |
| `ReadyToInstall(why)` | Nothing left to download; not at the system prompt yet. `why`: `Downloaded`, `NotOnScreen`, `NoPermission`, `PromptClosed`, `Stopped`. The job waits on its own for `NotOnScreen` and `NoPermission`; `Downloaded`, `PromptClosed` and `Stopped` wait for the user. |
| `WaitingForInstall(holder)` | Downloaded and checked; another game holds the install lock. |
| `HandingOver(done, total)` | Copying the APK into Android's installer session (measured); when both are equal the APK is committed and the job waits for Android's answer. |
| `Installing` | Android showed its install prompt (`InstallProgress.promptShown`). The user must answer it; there is no signal when they do, so the state also covers an install already running. |
| `PlacingData(file, files, done, total)` | Moving game data into `Android/obb`; measured (a rename reports at once, a copy every block). Not stoppable. |
| `Finishing(step)` | The app is installed (or nothing needed installing): `RemovingOldData` (which also saves the install record first), `CleaningUp`, `ConfirmingInstall`. Not stoppable. |
| `Done` | Finished. Dropped from the list when a scan of this run no longer shows the game at the version it installed (`dropUninstalledDone`, `:242`). |
| `Failed(message, blocked, kind)` | An error; the message is shown. `blocked`: the same file will meet the same refusal; `kind`: `NotEnoughSpace` offers the Storage page. |

`GameTask.steps` come from `jobSteps` (`TaskState.kt:229`): `CheckData`, `Download`, `Unpack`, `CheckApp`,
`Install`, `Finish`, only those the job runs (`Unpack` only for a release packed in an archive, rule 21).
`stepText` (`:247`) turns the state into "Step 2 of 4: downloading"; the
list is fixed when the plan is known (`prepareDownload`, `GameTaskManager.kt:1059-1075`, adjusted at
`:933-937`).

### The point of no return (`JobGate`, `GameTaskManager.kt:80`)

Each job has a `JobGate`, kept with its coroutine `Job` in `jobs` (`Running`, `:146`). It decides, under one
lock, which comes first: a stop, or the job's point of no return.

- **Before it**, a stop cancels the job. A copy of the APK into the session checks for cancellation
  every block (`install/ApkInstaller.kt:147`). `ApkInstaller.writeSession` (`:206`) asks
  `InstallProgress.mayCommit` right before `session.commit` (`:250`); `JobGate.commit()` says no if a stop
  came first, and then the session is dropped uncommitted and the install ends as `InstallResult.Cancelled`.
- **The point itself** is that commit. A job with no APK step (game data into a game QuestShelf installed;
  a retry after the app went in) reaches it at `gate.commit()` just before its first file is placed
  (`:1374`).
- **After it**, the job is never cancelled. `ApkInstaller` hands the gate a request to abandon the session
  (`InstallProgress.committed`, `ApkInstaller.kt:164`); it abandons or forgets a committed session
  itself only when the whole app scope is cancelled (`:168-172`), and reports no copy progress after the commit. `JobGate.stop()` returns false and fires that
  request (`PackageInstaller.abandonSession`), which Android may ignore. `stopJob` (`:310`) then only
  **waits** for the job (`join`), and the job ends with what Android really answers: installed (the job
  finishes as usual and the task says Done), refused (`Failed`), or dropped (`InstallResult.Cancelled`
  while a stop was asked: the job ends and `pause` sets `ReadyToInstall(Stopped)`). The task shows
  `stopping` until then. A `Cancelled` with no stop asked is the user closing the prompt
  (`ReadyToInstall(PromptClosed)`).
- On `Success`, `gate.installed()` and the rest (`adoptPending`, placing data, `finish`) runs in
  `withContext(NonCancellable)` (`:1381`).
- **Delete is refused after it.** The rule is `deleteRefusal(state, committed)` in `tasks/JobMessages.kt`,
  which gives a `DeleteRefusal` or null: `WithAndroid` (the APK is being handed over or Android holds it:
  `HandingOver`, `Installing`), `InLineToInstall` (the task waits for another game's install and is not
  committed: Stop install comes first) or `Installing` (committed without Android, or busy where it
  cannot be stopped: `PlacingData`, `Finishing`). Pages pass `committed = false` (only the task manager
  knows the gate): the game page's `deleteDownloadAllowed`, the Storage row's `folderOffer`
  (`ui/StorageText.kt:62`) and the dialog's confirm all use it, so a page is never less strict than the
  manager. The manager uses the same function (`deleteRefusalNow`, `:322`) with the committed fact when
  `cancel` ("Delete download", a notice) or `deleteDownloadFolder` (Storage, an `IOException`) runs, and
  words every refusal with `deleteRefusedReason` / `deleteRefusedText` (`tasks/JobMessages.kt`; the
  Boolean wrappers are gone), so the sentence is the same whichever refused. Both call `stopForDelete`
  (`:334`), which decides and stops the job in one step (`JobGate.stopIfNotCommitted()`): a job that reached
  its point of no return a moment before is refused, never waited for, so a normal return of
  `deleteDownloadFolder` always means the folder was deleted. A task whose job already shows how it ended
  is not treated as committed.
- **After a restart** nothing of this is in memory. `cleanUpPending` (`:1617`) asks
  `ApkInstaller.hasOpenInstall` (`:176`: a committed session for the package in
  `PackageInstaller.mySessions`) before it deletes any abandoned game data, and does nothing while the
  answer is "yes" or "cannot tell" (a notice says so when the user asked).

### Transitions

| From | To | Trigger and location |
| --- | --- | --- |
| none, `Done`, `Paused`, `ReadyToInstall`, `Failed` | `Preparing(CheckingInstalled)` | `start(game)` (`GameTaskManager.kt:274`, under `startLock`, `:268`). Ignored while `isBusy`, and while the catalog is deleting this task's folder (`retiring`). Resume, Install, Try again, Check again, Update, Update all and Restore all use it. |
| `Preparing` | `WaitingForDownload` | Another job holds the slot (`withDownloadSlot`, `:982`; `showLine`, `:1005` keeps `holder` and `position` current). Only a job with something left to fetch waits. |
| `Preparing(Planning)` | `Checking(GameData)` | Game data in place needs hashing (`checkInPlace`, `:1235`); then on to `Downloading`. |
| `Preparing(Planning)` | `Failed(blocked)` | `gameDataRefusal` says a job that installs no APK may not touch this game's game data (`:1053-1056`; again at `:1313-1316`). |
| `Preparing` | `Downloading` | First progress callback (`:1159-1168`); a complete file on disk reports at once. |
| `Downloading` | `Downloading(retry)` / `Downloading(stalled)` | Retry after `IOException` (`:1213`); no byte for `stallAfterMs` (`markStalled`, `:1224`). |
| `Downloading` | `Verifying` | A file with a checksum finished (`:1143-1158`); back to `Downloading` for the next. |
| `Preparing`..`Verifying` | `Failed` | Any non-cancellation exception caught in `start` (`:290-298`): no files (`:907`), not enough storage (`checkSpace`), a download that ended for good or ran out of retries (`downloadFailure`), game data changed while it downloaded (`:1311`), what is installed changed while the job waited (`installedChangedText`), `UnsafePathException`, a stale folder that cannot be deleted, disk errors. |
| `canStop` states | `Paused`, `ReadyToInstall(Stopped)` or `Failed` | `pause(id)` (`:364`): sets `stopping` at once, `stopJob`, then, if the job ended on its own meanwhile (Done, Failed), that result is kept; else `ReadyToInstall(Stopped)` if the job had reached Android or the state was `stopsBeforeInstall`; else `stateFromDisk` (`:887`: `ReadyToInstall` if every file of the plan is complete, `Paused(0, total)` if the folder is stale, else `Paused(bytesOnDisk, total)`). Pause while the downloaded app is checked is a download pause, not a stopped install. |
| `Downloading`/`Verifying` | `Checking(App)` | Download done and an APK step is needed (`:942`). |
| `Checking(App)` | `Failed(blocked)` | `checkDownloadedApk` blocks the file (`:951-955`); nothing was changed on the headset. |
| `Checking(App)` | `ReadyToInstall(NotOnScreen \| NoPermission)` | Check passed (or no APK step), app not on screen or "Install unknown apps" off (`:959`). |
| `Checking(App)` | `WaitingForInstall` | Another game holds the install lock (`withInstallLock`, `:1015-1019`); on getting it the on-screen and permission check runs again (`:962`). |
| `Checking(App)` / `WaitingForInstall` | `PlacingData` / `HandingOver` | `installAll` (`:1285`): `PlacingData` for new-named game data of an update (`placeObbs`, `:1329`), then `HandingOver` (`:1333`). |
| `HandingOver` | `Installing` | `InstallStatusReceiver` started the system prompt (`install/ApkInstaller.kt:291-299`). |
| `HandingOver`/`Installing` | `ReadyToInstall(PromptClosed)` | The user closed the prompt (`InstallResult.Cancelled` with no stop asked, `:1354-1359`); new-named game data placed before stays beside the old (recorded as pending). |
| `HandingOver`/`Installing` | `ReadyToInstall(Stopped)` | Stop: before the commit the job is cancelled; after it Android is asked to drop the session and the task keeps saying it is stopping until Android answers dropped (above). |
| `HandingOver`/`Installing` | `Failed` | `InstallResult.Failure` (`:1361-1372`), message via `installFailureMessage` with `InstallFacts` (installed version, new version, archived version). |
| `Installing` | `PlacingData` / `Finishing` | Install succeeded; pending data adopted, same-named game data swapped in, then `finish` (`:1381-1388`). |
| `PlacingData` | `Failed` | `IOException` from `ObbInstaller` (caught in `start`), or the pending record could not be saved before a file was moved (`placeOne`, `:1541-1550`). |
| `Finishing` | `Done` | `finish` (`:1420`, `Done` at `:1479`). |
| any with a task | removed, or `Failed` | `cancel(id)` (`:403`, "Delete download", always confirmed first): refused with a notice once past the point of no return; else stop and join, delete the game's folder, then `abandonUpdate`. Removed on success; `Failed("Could not delete ...")` if files remain. If Android installed it while the job was being stopped, the finished job is left alone. |
| `Done` | removed | `dismiss(id)` (`:476`), or `dropUninstalledDone` after a scan of this run no longer shows the game at that version. |
| any with a task | removed | `deleteDownloadFolder(folder)` (`:636`, from Storage). Throws `IOException` for an unsafe name, a task past the point of no return, or files that stay; it names the game in a notice by its catalog title (`titleFor`); then cleans up that entry's pending game data. |
| none | `Paused(byUser = false)`, `ReadyToInstall`, `Failed` | `restore(games)` (`:489`) for each catalog game with a folder and no task, via `restoreFromDisk` (`:511`): a stale folder is **deleted** (notice) and nothing is restored; otherwise `stateFromDisk`; a `Paused` with 0 bytes is skipped. Downloads found cut off are told in one notice (`interruptedDownloadsText`). `restore` ends with `sweepPending` (`:1703`). |
| any with a task | follows the catalog | `followCatalog` (`:551`), when the catalog lists the game with a different folder record: still busy before the install: stopped (only if not committed), started again with the new entry (notice); `Paused`/`ReadyToInstall`/`Failed`: decided again under `startLock`: if the task is unchanged it is marked `retiring` (nothing can start it meanwhile), its folder deleted, pending data abandoned, task removed (notice) (`retire`, `:596`); if Install or Resume was pressed meanwhile it is left alone; `HandingOver`..`Done`: left alone. |
| `ReadyToInstall(NotOnScreen \| NoPermission)` | (notice) | `onAppVisible` (`:1805`), once per task: an Info notice with an "Open Downloads" button. |

Easy to get wrong:

- There is no "Uninstalling" or "Archiving" task state. A normal uninstall is `PackageActions.uninstall`
  from the UI (`ui/Common.kt:546-580`, `ui/StorageScreen.kt:558-583`); its failure goes to `Notices`, and a
  success is confirmed by an information notice and a new scan.
  Archiving is `ArchiveManager` with its own `busy` set and `progress` map (section 7).
- Pressing Install on `ReadyToInstall` calls `start` again and re-runs the whole pipeline; finished files
  are skipped, so the state briefly goes through `Preparing`.
- After an install succeeded but the game-data step failed, a retry skips the APK only when the catalog
  `versionCode` is above 0 and equals the installed version (`needsApkStep`, used at `:932`). Such a job
  places data with `gate.commit()` and no APK, so a stop before its first file cancels it and a stop after
  waits for it. `installedKnowledge` (`:783`) takes the version from the fresh scan; if the scan is
  unavailable Android is asked about this one package, and that answer plans the job but **chooses nothing
  for removal** (`planUpdate(..., installedVersionConfirmed = false)`, `update/UpdatePlanner.kt:107`).
  Only if that fails too is the game treated as not installed.
- `Failed` keeps the downloaded files until Delete download, a successful retry, or Storage removes them.
  A `blocked` failure shows "Check again" instead of "Try again" and "Update all" leaves it out.
- A task is keyed by `Game.id`, its folder by `Game.safeId`; `sanitizeCatalog` keeps one game per folder.
- "Stop install" while the system prompt is open does not close the prompt by itself: it asks Android to
  drop the session. Whether Android does (and what the prompt then does) is unverified. While it waits,
  the status line says it is stopping and waiting for Android's answer (`STOP_PROMPT_LINE`), the detail
  says the install may still finish and that confirming a prompt still open installs the game
  (`stoppingDetail`, `ui/TaskText.kt:141`), and the disabled button says it waits for Android
  (`stopButtonLabel`, `:151`); before the APK is committed the words say the download is kept. An answer
  that the app was installed anyway ends as Done.
- A finished task says "Installed" or "Updated" only while the installed list shows the game at the
  catalog's version (`finishStillTrue`, `ui/TaskText.kt:203`); `doneVersions` (`:220`) is what the manager
  compares a later scan with.

### Concurrency control inside the manager

- `downloadSlot = Semaphore(1)` (`:196`): one download at a time, held around `downloadAll`
  (`withDownloadSlot`), and only by a job that has something left to fetch. `slotHolder` and `slotLine`
  (`:201-202`, guarded by `synchronized`) say who holds it.
- `installLock = Mutex()` (`:197`): one install at a time, held for all of `installAll`
  (`withInstallLock`, `installHolder` `:206`), including waiting for the user to answer the system prompt.
  A prompt nobody answers blocks other installs (they show `WaitingForInstall`); there is no timeout.
- `folderLock = Mutex()` (`:217`): a download folder is checked, discarded or recorded under it
  (`restoreFromDisk`, `prepareFolder`, `followCatalog`).
- `jobs: ConcurrentHashMap<gameId, Running>` (`:195`): `stopJob` (`pause`, `cancel`,
  `deleteDownloadFolder`) cancels or joins the job before touching state or files, as the gate says.
  Keep that order. `stopping` (`:211`) is the set of tasks being stopped; `announced` (`:214`) the ready
  tasks already announced; `doneVersions` (`:220`) the version each finished task left installed.
- `startLock` (`:268`), `retiring` (`:271`) and `deletingFolders` (`:435`): `start` ignores a game whose
  folder is being deleted, by `followCatalog` (`retiring`) or by `cancel` / `deleteDownloadFolder`
  (`deletingFolders`, claimed with `withFolderClaimed`, `:441`), and a folder is deleted only while no job
  of the task has started since it was decided. `deleteClaimedFolder` (`:642`) does the work under
  `folderLock`, and looks the task up only after the claim, so a job started just before is found.
- `GameTaskManager` also implements `GameDataJobs` (`storage/StorageRepository.kt:77`):
  `isUsingGameData(package)` is true while a job of that game runs, or finished in this run and a scan has
  not dropped it yet; `StorageRepository.deleteLeftover` consults it (section 6).
- Collectors in `init` (`:222-236`): one runs `DownloadService` while any task `keepsServiceRunning`; one
  drops finished tasks a fresh scan contradicts (`dropUninstalledDone`).

## 5. Threads and dispatchers

| Code | Runs on |
| --- | --- |
| Compose UI, button callbacks, `start/pause/cancel/dismiss` entry points | Main thread |
| `onReceive` of `InstallStatusReceiver` and of the package-change receiver in `InstalledApps` | Main thread |
| `AppContainer.scope` (`SupervisorJob + Dispatchers.Default + exception handler`, `QuestShelfApp.kt:87`): every `scope.launch` | Default dispatcher |
| `runPipeline`, state updates, awaiting `ApkInstaller` results, the stall watcher (`GameTaskManager.kt:1132`) | Default (inside the job from `start`) |
| `FileDownloader.download` (OkHttp `execute`, writes, hashing) and its `onProgress` / `onVerify` callbacks | `Dispatchers.IO` (`FileDownloader.kt:79`); a watcher cancels the HTTP call as soon as the coroutine is cancelled (`abortOnCancel`, `:185-199`) |
| Disk work in the task manager (plan, hashing game data, OBB place and delete, deletes, `stateFromDisk`, folder records); reading the downloaded APK (`runInterruptible`) | `Dispatchers.IO` |
| `UpdateCenter` list building (`compute`: lists `Android/obb`, builds plans) | `Dispatchers.IO` (`mapLatest`) |
| `InstalledApps.refreshNow()` called by the pipeline | `Dispatchers.IO`, suspends until the scan published |
| `ApkInstaller.writeSession` (copy into the session, progress callbacks); catalog load and cache; `InstalledApps` scans and ledger saves; storage measure and `deleteLeftover` | `Dispatchers.IO` |
| `ArchiveManager`: the procedure and its mutex | Default (called via `launchReporting` on `scope`); file work (`store`, `facts`) on its `io` dispatcher (`Dispatchers.IO` in the app) |
| `AdbShellHelper`: connect and `link.shell(...)` | `io` dispatcher (`withContext(io)`, `privileged/AdbShellHelper.kt:96,155`); the "waiting for approval" hint timer on `scope` |
| UI-started deletes and archive actions | `container.scope.launchReporting(...)` (Default); the suspend functions switch to IO |

Consequences:

- State flows are written from several threads; `MutableStateFlow.update`/`.value =` are thread-safe, so
  keep all state changes going through them. Plain mutable fields read from other threads must be
  `@Volatile` or guarded by a lock (examples: `AppForeground.started`, `CatalogRepository.source`,
  `slotHolder`, `installHolder`, the `lock` in `CatalogRepository`, `InstalledApps` and `AdbShellHelper`).
- Cancelling a download aborts the HTTP call, so `pause`/`cancel` return promptly. Hashing a finished
  file, hashing game data and copying the APK into the session check for cancellation per block
  (`FileDownloader.kt:143-146`, `GameTaskManager.kt:1247`, `install/ApkInstaller.kt:147`).
- Everything after the point of no return is not cancellable (`withContext(NonCancellable)`,
  `GameTaskManager.kt:1381`, and each file placed with its record, `:1502`): a Pause is not offered then,
  Delete download is refused, and a stop that raced it waits, because cutting it short would leave an
  installed game with a task that vanished, game data half placed, and an install record with the old
  version. The new-named game data an update places before the APK is still before that point: a stop takes
  effect between two files (`ensureActive`, `:1500`), never between moving a file and recording it.
- A hash of game data in place (`checkInPlace`) is saved per file under `NonCancellable` (`:1257`), so a
  Pause keeps what was already hashed.
- Never block the main thread with file, package-manager or shell work. Reading an APK's signature or hashing
  a multi-gigabyte game-data file reads the whole file; both run on IO and are cancellable.
- The system confirmation can only be started while one of our activities is visible: `AppForeground`
  (`QuestShelfApp.kt:52`) and the checks in `waitsForTheUser` (`GameTaskManager.kt:971`), run before and again after the install lock.
- A command to the helper can take up to the socket timeout, `HelperState.APPROVAL_WINDOW_MS` = 120 s
  (`privileged/PrivilegedShell.kt:36`, used at `privileged/DadbLinkOpener.kt:19`), which also bounds the wait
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
  (`FileDownloader.kt:152`). `stateFromDisk` and the early return at `:80` rely on this. That holds only
  inside a folder whose folder record matches (section 8): the record, not the file name, says which
  version the file belongs to.
- Resume sends `Range: bytes=<have>-` and, when a validator was saved, `If-Range: <validator>`
  (`FileDownloader.kt:106-112`). The validator is the strong ETag, else Last-Modified, of the response that
  started the part file; it lives in `.<name>.validator` next to it (`validatorFile`, `:392`;
  `saveValidator`, `:171`, written before the first byte, and only after the old part file was removed, so
  a failed write cannot pair old bytes with a new validator). A 200 answer, a 206 whose validator differs,
  a 206 whose `Content-Range` does not start where the part ends, or a 416 means the part does not fit the
  server's file: it is discarded and the download starts over once (`fetch`, `:216-248`; `:127-130`).
  A part with no validator is resumed only if the catalog gives a size or a checksum to verify the result;
  otherwise it is dropped (`:99-104`). Unreadable validator counts as missing. Never tested against a real
  server.
- **The catalog size is a limit** (when the catalog gives one; `FileDownloader.kt:27-60`, `receive`, `:256`).
  Nothing is written past it, and a part longer than it is thrown away (`:93-96`). A server file that is
  certainly another size ends the download for good as `FileSizeMismatchException` (a
  `FatalDownloadException`, plain message from `mismatch`, `:364`; the part and its validator are discarded):
  an announced length (`Content-Length`, or the total in the `Content-Range` of a 206 or a 416) that
  differs, a byte past the catalog size, or an answer with a definite end (a length, chunked, HTTP/2, QUIC:
  `endIsDefinite`, `:356`) that ends short. An answer with none of these that ends short may be a dropped
  connection, so it stays a retryable `IOException` ("is incomplete", `:133-137`). The byte that reaches the
  catalog size is held back until the answer has ended (`:288`, `:313-317`), so a part never looks complete
  (`size == catalog size`) before the file really ended there. Progress never passes the total.
  `parseContentRange` (`:342`) reads `bytes 5-10/11` and the 416 form; anything malformed is unknown.
- `DownloadService` does not download; it holds a foreground notification, a partial wake lock (12 h cap,
  `DownloadService.kt:76`) and a Wi-Fi lock. It runs for every phase that `keepsServiceRunning` covers, so
  its notification (`download/WorkNotification.kt`) is worded to be true for all of them: the title is
  "Working on a game" (`:33`) and the text names every `WorkPhase` (downloading, checking, unpacking, installing; `workPhase`,
  `:24`, a `when` with no `else`: a new state does not compile until someone decides what the notification
  says for it). Whether the notification shows at all is unverified: `POST_NOTIFICATIONS` is never requested. Downloads run in the app scope and continue, unprotected, if
  the service cannot start.

### install/

- `InstallStatusReceiver` keeps a process-wide map of waiting requests and prompt callbacks
  (`ApkInstaller.kt:343`). Each `newRequest()` must be matched by one completion or `forget()`. An answer
  is handed to a request only if nothing in it says it is another request's (`ownerOf`, `:376`): an answer
  that carries a session id (`PackageInstaller.EXTRA_SESSION_ID`) belongs only to the install request bound
  to exactly that session (`bindSession`, `:363`, called from `writeSession`, `:227`); an answer with **no**
  session id (an uninstall's, or an install's from a system that leaves it out) is taken by the request
  whose package is the one the answer names, or by any request if it names none (`newRequest(packageName,
  ...)`, `newUninstallRequest`, `:353`); an uninstall request rejects any answer that carries a session id.
  Without the second rule no job would ever hear its answer. A request id alone proves nothing, because a session committed by an earlier run
  (never abandoned, its prompt may still be open) reports to the PendingIntent it was given, and request
  ids start at a random number (`nextId`, `:342`) so a new run rarely reuses one, which also keeps the
  session-less answers of an earlier run away. An answer no live
  request owns is never turned into a job's outcome; Android's package broadcast makes the installed list
  scan again when such an install goes in. The prompt itself is still shown for a session of an earlier
  run. **What Android's status intents carry (a session id or not, for the prompt and for the final result) has
  not been read on a device**; a build that required the session id completed two installs on a Quest 3,
  which is consistent with the intents carrying it, but nobody looked at them (first item of
  `docs/HEADSET-TESTING.md`). If the process dies during a prompt the result is lost; the task is rebuilt
  from disk at the next start, and `hasOpenInstall` (`:176`) still tells whether Android holds the install.
- The result `PendingIntent` must stay mutable on API 31+ (`:394`); it targets the receiver explicitly,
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
  from the installed version and from whether this job installs the APK (`installsApk`, the value the
  job acts on, never worked out again later); the plan's list is empty unless that version is confirmed
  by a fresh scan, and unless the job installs the APK or `gameDataRefusal` would allow it.
  The third needs a fresh scan too (section 8).
- The install record is advice about what is safe to skip or remove; a missing or unreadable one only
  means more checking or downloading, never more deleting (`placed` and `pending` are what authorise
  deletion, and only under the rules above).
- **One rule for a job that installs no APK** (the entry has none, or that exact version is already
  installed): `gameDataRefusal(game, installedVersion, installsApk, record, otherInstaller)`
  (`update/UpdatePlanner.kt:200`). Such a job may touch `Android/obb/<package>` only if QuestShelf's install
  record shows it installed the version that is installed now **and** Android does not name another
  installer (`installedByQuestShelf`, `:176`; `installedByAnother`, `:166`). Otherwise the job is refused
  before anything is downloaded, the entry is not offered as an update (`UpdateCenter` uses the same
  function), and the plan chooses nothing as superseded (section 8). The task manager checks it when it
  plans and again before it installs. A job that does install the APK is covered by the pre-install check
  and Android's own signature check.
- The install record is written through `InstallRecordStore`, which never saves over a file it could not
  read (section 8, "The install record").

### tasks/ and storage/

- One job per game id; entries are created by `start`, `restore` and `followCatalog` (restart), and
  removed by `cancel`, `dismiss`, `deleteDownloadFolder` and `followCatalog`.
- A game's download folder contains only files of the entry its folder record names, their `.part` files,
  their `.validator` files and the record (`.questshelf-download.json`, `.tmp`). `deleteTree` on it is safe
  because `safeId` is one plain segment and `SafePaths.childOf` checks the canonical parent.
- Pipeline order is fixed (section 2, step 10). Game data moved out of the download folder is no longer
  there; a retry plans from what is in `Android/obb` and does not download it again.
- A job is cancelled only before its point of no return; after it, deleting its download is refused and a
  stop waits for Android's answer (section 4). The install record is saved before the download folder is
  deleted and before the job waits for Android's list, so closing QuestShelf there loses nothing.
- `StorageRepository` deletes only `deleteLeftover` targets and, through the task manager, download
  folders; both decide from the fresh-scan lists. Folder sizes leave out the record file
  (`StorageRepository.kt:257`). `measuringNow` is true while any measurement runs or waits
  (`:131-139`); a newly published scan triggers a measurement (`:106-110`).
- `exactSizes` is true only with usage access **and** every per-app stats call succeeding. With exact
  stats the OBB size is inside the app's figures and `obbBytes` is 0.
- The leftover list shows every `Android/obb` folder whose package is not installed (fresh scan), which
  includes the OBB of an archived app if its removal failed. `deleteLeftover` (`:150`) also refuses while
  `GameDataJobs.isUsingGameData` says a job of that game runs or just finished (`:164`): between Android
  installing a game and the next scan the list does not show it yet, while its data is already in place.
  `StorageRepository` takes the `GameDataJobs` as a constructor argument; `AppContainer` passes the task
  manager (`QuestShelfApp.kt`).

### ui/

- Screens hold no business logic beyond filtering and sorting. Words come from pure functions
  (section 10). `GameActions` (`ui/Common.kt:402`) is the one place mapping a `TaskState` (or none, plus
  `InstallStatus`) to buttons. A new `TaskState` or `InstallStatus` needs a branch in `GameActions`,
  `stateStatus`, `shortTaskLabel`, `taskStatusBar`, `activitySummary`'s ranking and the users of `statusOf`
  (`LibraryScreen`, `GameDetailScreen`); the `when` expressions are exhaustive.
- Screens read installed state from the **ledger** (`rememberInstalledVersions`, `Common.kt:172`;
  `StorageScreen.kt:149`). Buttons that act (Update, Archive, Uninstall, delete leftover) call code that
  decides from a fresh scan itself; where the row came from the saved or last-good list the button first
  calls `whenListChecked` (`Common.kt:284`), which shows why it cannot act yet instead of a refusal that
  has nothing to do with the row.
- Work started from a screen uses `container.scope.launchReporting(container.notices, ...)`
  (`Notices.kt:95`) so a failure becomes a notice. `AppRoot` shows the oldest pending notice in a bar below
  the page, never over it, until the user presses OK (`NoticeBar`, `ui/AppRoot.kt:324`).
- The detail page is an overlay in `AppRoot` keyed by game id, looked up in the current catalog and then
  in the tasks (so a task whose game left the catalog still opens); a page that cannot be shown is
  forgotten (`ui/AppRoot.kt:94-97`).
- The only `privileged/` import under `ui/` is `HelperState`; no screen can run a command.
- Counting tasks is `taskCounts` (`ui/TaskCounts.kt:74`) and nothing else: the rail badge, the Downloads
  header and the activity indicator never count apart, so they cannot disagree.
- Every button that leads to a system settings screen calls `openSystemScreen` (`ui/Common.kt:252`) with a
  `SystemScreen` entry (`:226`). Any failure but a cancellation gives a notice naming an
  `adb shell appops set <package> ...` alternative (`systemScreenProblem`, `:235`). The install-permission
  alternative has never been run on a headset. `openApp` (`:276`) does the same for an app that cannot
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
| `WaitingForApproval(sinceMs)` | Still connecting after 1.5 s: the headset is probably showing "Allow USB debugging?". `sinceMs` is when the attempt began (wall clock). Settings shows a bar that runs down over `APPROVAL_WINDOW_MS` from that moment (`ApprovalCountdown`, `ui/SettingsScreen.kt:262`), so opening the page again does not restart it. |
| `Connected` | Connected and `id` showed uid 2000. |
| `Failed(reason)` | The last attempt failed or the link broke; `reason` is advice for the user. |

Transitions:

- `connect()` (`:66`, the user pressed Connect) and `connectQuietly()` (`:74`, called once at start-up when a
  key file exists) share one routine (`:76`): from `NotConnected`/`NotConnectedAtStart`/`Failed` to
  `Connecting` (ignored in the other three). Each attempt has a generation number; a result from an old
  attempt is discarded and its link closed.
- `Connecting` to `WaitingForApproval`: a timer (`approvalHintDelayMs`, default 1500 ms) if still connecting.
- To `Connected`: `DadbLinkOpener.open()` succeeded (key loaded or created, `shell_v2` supported) **and**
  `openAndCheck` saw `uid=2000` (`:130-140`). Any other uid fails with `WRONG_IDENTITY`.
- To `Failed` (a user-pressed Connect that failed): the cause picks the advice (`describeConnectFailure`,
  `:199`): refused connection means run `adb tcpip 5555`; `AdbAuthException` or end-of-stream means the key
  was not allowed; socket timeout means the prompt was not answered; anything else gets a generic line with
  the reason.
- To `NotConnectedAtStart` (a quiet try that failed): the same cause analysis through `describeQuietFailure`
  (`:217`), except that "nothing is listening" gets the calm `START_NOT_LISTENING` text. A later Connect
  that fails gives a real `Failed`.
- `disconnect()` (`:142`): any state to `NotConnected`, invalidates a running attempt, closes the link.
- `run(command)` (`:151`): one command at a time (mutex). Without a `Connected` state it throws
  `HelperNotConnectedException`. If the link breaks while running, state becomes `Failed(CONNECTION_LOST)`
  (only if that link is still the current one) and the exception is rethrown to the caller.

### Records (`archive/ArchiveStore.kt`)

An `ArchivedApp` has: package name, label, version code and name, archive time, `freedBytes`, `hasIcon`,
and the facts of the procedure: `finished`, `keptConfirmed` (Android listed it as uninstalled-with-data),
`dataFolderBefore` and `dataFolder` (`Check` = Yes/No/Unknown for `Android/data/<pkg>`), `obbRemoved`,
`internalDataRemains`. The file `filesDir/archive/archived.json` is rewritten whole under a temp name and
moved over the old one atomically; icons are PNGs in `archive/icons/<package>.png`. An unreadable file is
moved aside to a new numbered copy (`archived.json.unreadable`, `-2`, ... via `UnreadableCopies`, never over
an earlier copy) and the user is told (`load`, `:96`). Records dropped on load for an invalid package
name are reported too, once: the original file is copied to a new numbered copy and the list is saved
without them (`:106`, `reportDropped`, `:161`). If no copy can be written (every name taken, no space, a
write error) the store stays not loaded: the records that could be read are shown, but every change
throws and the file is left exactly as it is, and the message says so. A file that exists but could not be read (a read
error, or a damaged file that could not be moved aside) is **never saved over**: it is left as it is, the
list looks empty, and every change (`put`, `remove`) reads it again first (`ensureWritable`, `:145`) and
throws if it still cannot, so the few records made since cannot replace the ones the file holds. A change
made before the first `load` reads the file first too. `ArchiveController.archived` shows only `finished`
records.

### The archive procedure (`ArchiveManager.archiveLocked`, `archive/ArchiveManager.kt:244`)

One archive operation runs at a time (`mutex`), and `busy` holds the package so the UI shows progress.
`report` (`:153`) writes the step reached into `ArchiveController.progress` (`ArchiveProgress(work, label,
step, of)`; 8 steps for archiving, 4 for "Delete kept data", `:482-483`); it is only a report and decides
nothing. `archiveProgressText` (`archive/ArchiveText.kt:223`) words it ("Archiving Echo Caverns: checking
what Android kept (step 6 of 8)"), plain, with no promise about saves. Its bar counts the steps that are
finished, so "step 1 of 8" shows an empty bar and nothing is drawn full while it still runs.
`whileBusy` clears both on exit.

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

If anything throws between steps 5 and 8 (for example the connection drops), `settle` (`:362`) asks Android
what is true now: still installed means the record is dropped and nothing was archived; not installed
means the record is kept as finished but unconfirmed; unknown leaves the record for the next start.
`archive()` is documented as never throwing for an expected problem; anything unexpected reaches the
screen's `launchReporting` and becomes a notice.

### Reconciliation and reinstall

- At every start `ArchiveManager.start` (`:168`) loads the records (a message if unreadable), then
  reconciles: for each record ask Android whether the app is installed (null means unknown, so the
  record is left for next time). Installed: the record is removed. Not installed and unfinished: the
  record becomes finished but unconfirmed (the archive got past the uninstall before the app stopped).
  Not installed and finished: unchanged.
- Afterwards `start` keeps collecting `inventory.versions`; when a finished record's package appears and
  `facts.isInstalled` agrees, the record is removed (`forgetReinstalled`, `:206`). It is skipped while the
  list is empty, and it takes the same mutex, so it never runs inside an archive. A drop that fails (the list cannot be saved) is told once per streak of failures, again only after a drop has worked.
- Restore (`GameActions`, `ui/Common.kt:506`; the archived row on Storage, `ArchivedRow`, `ui/StorageScreen.kt:958`):
  `tasks.start(game)`. While the restore task runs the archived row shows the task's own buttons and
  progress (`GameActions`, `TaskProgress`) instead of a bare label. If the install fails with a conflict
  while the package is archived, the message explains the signer/older-version rule
  (`tasks/InstallMessages.kt`). `restoreOption` (`archive/ArchiveText.kt:184`) decides what the Storage row
  offers: `Available` (catalog has the same or newer, or does not say), `CatalogOlder` (explanation, no
  button), `NotInCatalog` (explanation; QuestShelf cannot reinstall it).
- An app archived without being in the catalog is allowed (any user-installed app can be archived); it can
  only be restored by installing it some other way, which removes the record.

### "Delete kept data" (`deleteKeptDataLocked`, `archive/ArchiveManager.kt:406`)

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
from the others; "Uninstall selected" is one too). An app being uninstalled is marked on its row
("Uninstalling", then "Uninstalled" until the list is scanned again; `UninstallMark`,
`ui/StorageText.kt:146`), and a successful uninstall is confirmed with an information notice and a new
scan. How an archive or "Delete kept data" ended is posted with the kind of the result (`archiveNoticeKind`,
`ui/StorageText.kt:25`: success for `Archived` and `KeptDataDeleted`, a problem for everything else, never
a playful line). An archive whose own check found `Android/data/<package>` there before and gone after
ends as `ArchiveResult.ArchivedDataFolderGone` (`archive/ArchiveManager.kt:63`, chosen at `:345-350`): the
steps and the record are the same as for `Archived`, but the result says what was checked and found
(`archivedResultText`, `archive/ArchiveText.kt:154`: Android lists its data as kept, but the folder that was
there is not, so saves kept in it may be lost) and is posted as a problem, never as a success (rule 10).
The note on the archived row for the same case comes from the same test (`dataFolderLost`, `:146`). An unconfirmed archive row says "Removed <date>", not "Archived". The Archive dialog (`archiveDialogText`) says what is removed, what is kept, how to bring
it back, and that it has not been tried on every software version. Without a connected helper, Archive and
Delete kept data open an explanation with a button to Settings. The archived list is split by
`archivedSections` (`archive/ArchiveText.kt:82`) by `archiveStanding` (`:25`, `enum ArchiveStanding`, `:22`):
kept records under "Archived, saves kept", records whose data folder went (Android lists the data as kept,
but the `Android/data` folder that was there is gone) under "Removed, some saves may be lost", and
unconfirmed ones in their own group "Removed, saves not confirmed", each with its own intro
(`ui/StorageScreen.kt:358-387`). Rows show date, size, icon (`ArchivedIcon`), notes from `archivedNotes`,
Restore and Delete kept data. A running archive shows its step text and a bar on the app's row, and, if
Android removed the app from the list part way, on its own placeholder row (`archivingGone`,
`ui/StorageScreen.kt:202-204,353-357`), so the progress does not vanish; the same line is the rail's
activity indicator. Library cards and the detail page word archived titles with `archivedStatusLabel` and
`archivedDetailLine` (looked up through `rememberArchivedRecords`, `ui/Common.kt:212`), and offer Restore
instead of Download. Settings has the helper card with the setup steps, state line, Connect/Disconnect
and the approval countdown (`ui/SettingsScreen.kt:190-296`). Why a record cannot be restored from an older catalog entry is `olderCatalogText(record, catalogVersion)` (`archive/ArchiveText.kt:201`, moved from `ui/Common.kt`; a confirmed record speaks of kept saves, an unconfirmed one of saves that may have been kept). Only the confirmation dialogs, the
helper-needed text and the archive results in `ArchiveManager` that are not built by `archivedResultText` are worded outside `ArchiveText.kt`.

## 8. The updater (`update/`, `GameTaskManager`)

An update is the normal job (`start`, section 2) for an installed game whose catalog entry has a higher
version code. What is new is the planning, the folder and install records, the APK check, and the order.

### When an update exists (`update/Updates.kt`)

`updateAvailable(catalogVersion, installedVersion)` (`:13`) is the one rule: installed, catalog version
above 0, installed version lower. Used by `statusOf`, the Library "Updates" filter, the rail badge and the
Updates page. `availableUpdates` (`:22`) lists the games, newest entry per package, sorted by title; an
archived game is restored, never listed. "What version is out there" is only the catalog.

`UpdateCenter` (`update/UpdateCenter.kt:33`) exposes `state: UpdatesState` (items, `notOffered`, `checking`,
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

### The plan (`planUpdate`, `update/UpdatePlanner.kt:107`)

Inputs: the `Game`, the installed version (null = not installed), the `InstallRecord` (or null), the plain
files in `Android/obb/<package>` (`DiskFile`: name, size, modified time) and `installedVersionConfirmed`
(true only when the version comes from a fresh scan), `installsApk` (whether this job hands the entry's APK to Android: the value the job acts on; the default, `needsApkStep` now, is for pages that only show a plan) and `otherInstaller` (Android names an installer for the package that is not QuestShelf). Output `UpdatePlan` (`:17`): `isUpdate`, `download`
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
skipped on a retry, not downloaded again. The plan says what is new-named (`placeBeforeApk`); the task
manager places it before the APK only under the condition below ("Game data of an update that did not
finish").

**Jobs that install no APK (`gameDataRefusal`).** A job that hands no APK to Android has nothing Android or
QuestShelf could check against the installed game (no signature, no package name inside it), so its game
data could replace or delete another game's files. That is the case for an entry with game data and no APK
(a data-only entry), and for an entry whose APK is the exact version already installed (the APK step is
skipped). `gameDataRefusal(game, installedVersion, installsApk, record, otherInstaller, installedUpdatedAt)`
(`update/UpdatePlanner.kt:200`) is the one rule: it returns null (the job may go on) if the job installs the
APK, if the entry has no game data, or if QuestShelf itself installed the installed version
(`installedByQuestShelf`, `:181`: the record's `versionCode` is above 0 and equals the installed version,
Android does not name another installer, `installedByAnother`, `:168`, **and** Android does not say the
package was installed again after QuestShelf's install: `InstallRecord.installedAt`, Android's
`lastUpdateTime` read after it accepted the APK, 0 if not known, against `installedUpdatedAt`, Android's
time now; the record is not counted only when both are known and Android's is later. A reinstall of the
same version from elsewhere leaves the record behind: a store names itself, adb or SideQuest name no
installer but change the time; no installer named, or one that cannot be read, does not
count as another, because what a headset reports there has not been checked on a device). Otherwise it
returns a sentence: `dataOnlyRefusedText` (`:223`, for an entry with no app file, or a game not installed)
or `sameVersionDataRefusedText` (`:236`, for the same build already installed); both say that
QuestShelf has **no record** that it installed that copy (not that it did not), that nothing was
changed, and never suggest uninstalling. The job fails before anything is downloaded, as
`Failed(blocked = true)` (`Planned.refusal`), and checks again before it installs. `UpdateCenter` calls the
same function, so the Updates list and the job cannot disagree: such a newer entry is not offered, and is
kept with its reason in `UpdatesState.notOffered`, which the Updates page shows (section 10).
`planUpdate` chooses nothing as `superfluous` for a job that installs no APK unless QuestShelf installed
the installed version, because a name alone ("recorded as placed") says nothing about a game it did not
install. `updateSizeLines` (`update/Updates.kt:99`) words an update with no app file without mentioning one.

`superfluous` (updates only, `:257-273`, empty unless `installedVersionConfirmed` and the job installs the entry's APK or QuestShelf itself installed the installed version, see "Jobs that install no APK"): names in the folder that
the new entry does not list (any case) and that are (a) recorded as placed by QuestShelf, only if the
entry lists game data at all, or (b) an expansion file `main.<n>.<package>.obb` / `patch.<n>.<package>.obb`
of this exact package when the entry lists the same kind with another number (`ExpansionName`, `:262`,
strict pattern, big numbers compared as numbers). Anything else is never chosen. `freeSpaceNeeded` (`:58`)
= rest of the download + a second copy of the APKs + the largest game-data working copy + 256 MB; files
still `toCheck` count as downloads.

### Game data of an update that did not finish (`update/PendingGameData.kt`)

New-named game data is placed before the APK (step 10 of section 2) so a refused or closed prompt leaves a
working game. Those files are written to the install record as `pending` (`PendingUpdate`: the catalog
entry, its folder, the version installed at that moment, the files as placed with size and modified time;
`placeObbs`, `GameTaskManager.kt:1488`), not as `placed`. When Android has accepted the APK (`adoptPending`, `:1396`) or, at the latest, when the job finishes (`saveInstallRecord`,
`:1719`) they become `placed`. When it is abandoned they are resolved by `resolveAbandoned`
(`update/PendingGameData.kt:83`), a pure function the task manager calls from `cleanUpPending`
(`GameTaskManager.kt:1617`), which also gives it `installedUpdatedAt`: when Android says it last installed or
updated the package (`InstalledFacts.updatedAt`, `PackageInfo.lastUpdateTime`; `installedUpdatedAt`, `:1686`,
null if the package is not at the version the scan shows, or Android did not say):

| Installed now | Result |
| --- | --- |
| `Unknown` | entry kept as it is; nothing decided |
| not installed, and the scan is fresh | the update never went in: delete each file that is a single plain name, is exactly as placed (size and non-zero modified time), and is not in `placed`, `checked` or another pending entry; the entry is resolved |
| still the version recorded in `installedVersion`, the scan is fresh, and Android's last install or update time of the package is **earlier** than the earliest recorded modified time of the entry's files (no later than when they were placed) | the update never went in: the same deletion as above |
| same version, but Android gave no install time | entry kept; nothing deleted (a version code alone cannot tell: an APK of the same version code may have gone in). Files with no recorded modified time are never deleted in any case |
| same version, and Android's install or update time is **at or after** the files' earliest modified time | an install went in after the files were placed: nothing is deleted; files still as placed are adopted as `placed`; the entry is resolved |
| not installed or same version, but **not** a fresh scan (Android asked about one package) | entry kept; nothing deleted |
| another version | the update went in after all (or something else was installed): nothing is deleted; files still as placed are adopted as `placed`; the entry is resolved |

A file that could not be deleted stays pending for a later try (`applyTo`, `:37`). Triggers: Delete download
(`cancel`, `abandonUpdate` `:456`, called only after the job ended; refused while the install is with Android), a deleted folder
(`deleteDownloadFolder`), a catalog entry that changed under a task (`followCatalog`), the start of a job
for another entry of the same package and the start of `installAll` (`:920`, `:1301`), and the sweep after
every catalog publish for entries nobody can finish (`sweepPending`, `:1703`; `folderHolds`, `:1598`).
Nothing runs while another job of the package is busy, and nothing runs while Android may still hold an
install QuestShelf handed over earlier (`hasOpenInstall` is true or unknown: QuestShelf was closed with a
prompt open, and that install may still go in, when these files are its data). With a `title` the user is
told when something could not be removed, could not be checked, or the record could not be saved
(`:1661-1678`), or that it waits for Android (`:1628-1636`). A notice from `deleteDownloadFolder` names the game by its catalog title where the catalog knows it (`titleFor`), else by the folder's name.

Two rules keep the other direction safe. New-named data is placed before the APK only when the version
code can later tell whether the update went in: an update with an APK step, a known installed version
and a known new version that is higher (`newNamesFirst`, `:1325`); otherwise it is placed after the app,
as the installed app's, like a first install's. And each pending file is recorded **before** it is
moved (with no modified time, which never authorises a delete), so a file in `Android/obb` always has
a record that can clean it up; if that record cannot be saved the file is not moved and the job fails
(`placeOne`, `:1515`). From the moment Android accepts the APK the pending entry of this update becomes
`placed` (`adoptPending`), whatever happens next, also when QuestShelf is closed before the end.

### Checking the downloaded APK (`checkDownloadedApk`, `update/ApkCheck.kt:61`)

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
another publisher. `samePublisher` (`:81`): equal signer sets are the same; with a single signer on both
sides a key lineage that contains the other key counts as the same; several signers must match exactly.
A block sets the task `Failed(blocked = true)` with the text from `ApkCheck.kt:93-105`.

### The folder record (`update/DownloadFolderRecord.kt`)

A download folder holds `.questshelf-download.json` (`FILE_NAME`, written via `.tmp` and an atomic move by
`prepareFolder` before any download): a `FolderRecord` of package name, version code and the sorted files
(name, URL, size, normalized checksum) of the entry. `matches(record, game)` is plain equality with
`recordFor(game)`. `isStale` (`:66`): the folder holds anything besides the record and its temp file and the
record is missing, unreadable or different. Stale folders are deleted before downloading
(`discardIfStale`, `GameTaskManager.kt:745`), never restored as ready, and `followCatalog` handles a
catalog that changes under a running task. The record name starts with a dot, which no catalog file name
can (`RemoteFile.fileName`); the same holds for the resume validators.

### The install record (`update/InstallRecordStore.kt`)

`InstallRecord(packageName, versionCode, placed, checked, pending, installedAt)` per package, in
`filesDir/updates/installed.json` (a damaged file is set aside as a numbered `.unreadable` copy and
reported once; invalid names are dropped and reported once; a file that exists but could not be read, or
a damaged one that could not be moved aside, is **never saved over**: the list looks empty, every change
reads the file again first (`ensureWritable`, `InstallRecordStore.kt:231`) and throws if it still cannot,
and the read is tried again at the next call). The same holds for a file that held records with invalid
package names: it may be saved over only once the original is kept as a numbered copy
(`UnreadableCopies.writeCopy`); if no copy can be written the store stays not loaded, shows the records it
could read, throws on every change, and says so once (`reportDropped`, `:288`). `UnreadableCopies` has at
most 1000 numbered names (`util/UnreadableCopies.kt:23`); when they are all taken both functions throw and
every store leaves the file as it is. `placed`: game-data files QuestShelf put in
`Android/obb/<package>` for an installed version (name, size, known checksum, modified time); `checked`:
files it found there and hashed; `pending`: see above; `installedAt`: Android's `lastUpdateTime` for the version QuestShelf installed, read after Android accepted the APK and again from the installed list (`finish`, `GameTaskManager.kt:1420`; 0 = not known), so `installedByQuestShelf` can tell that the package was installed again since by something else. Written as files are placed (`placeOne`, `GameTaskManager.kt:1515`; for pending data before the file is moved),
after each file is hashed (`checkInPlace`, `:1257-1261`, so a pause keeps what was hashed), when Android
accepts the APK (`adoptPending`) and at the start of `finish` (`saveInstallRecord`, `:1719`), which is
before the download folder is deleted and before the job waits for Android's list. A failed save is one
notice per run (`saveRecord`, `:1764`), except that pending data is not placed without its record (above).
`forgetUninstalled` (`InstallRecordStore.kt:191`) drops records of packages that are gone, only when the fresh list is loaded
and Android confirms, and only if the record is still the very one it looked at: Android is asked without
holding the store (that can be slow, and a job may save a record meanwhile, for example a reinstall
placing game data), so every write of a record and every re-read of the file is counted, and
`removeIfUnchanged` (`:200`) removes the record only if nothing was written for that package since. A
record written again with the same content still counts as a new write; it is kept and looked at next time. A record with `versionCode` 0 describes files only and is kept.

### What a failure leaves

- Blocked APK, system refusal, cancelled or dropped prompt, a job refused by `gameDataRefusal`, a job stopped because what is installed changed while it waited: the installed game
  and saves are untouched; game data placed before the APK stays next to the old files (recorded as
  pending); the old data is not removed. Delete download later removes the pending files if a fresh scan
  shows the update never went in (and Android holds no install of the package).
- Stop pressed while Android holds the APK: Android is asked to drop it. If it does, the task is ready to
  install again with its download kept. If it installs anyway the job finishes as an install; if it
  refuses, the task fails with Android's reason. Nothing is deleted meanwhile.
- A download that ended for good (a file of the wrong size on the server, a missing file, a checksum
  mismatch) or ran out of retries: the task fails with a plain sentence (`downloadFailure`); for a wrong
  size it is `blocked` (Check again, left out of "Update all"). What was downloaded is kept except the
  file that did not match, which is discarded; for an unknown cause the sentence does not say what is on
  disk, because the downloader may have discarded the part.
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
`Fresh` and say why otherwise (`listNotCheckedProblem`, `:95`; `whenListChecked`, `ui/Common.kt:284`).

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
(`:93-101`); on the Storage refresh button (`ui/StorageScreen.kt:237-244`) and "Check for updates"
(`UpdateCenter.checkNow`); inside a running job (`refreshNow` before planning, before installing, and polling
until the new version shows); after archive steps; and `refreshIfDue` (3 h; ticked every 10 min while a
screen is visible, and when the app comes back to the front: `QuestShelfApp.kt:64,188-212`). The scan line
(`scanStatus`, `InstalledLedger.kt:154`; `InstalledScanLine`, `ui/Common.kt:191`, re-read every 30 s) on
Storage, Updates and the Library with a status filter says which source the list is and when it was
scanned. `AndroidAppFacts` and `AndroidPackageFacts` are separate, direct package-manager reads for single
packages. A damaged ledger file is moved aside to a numbered `.unreadable` copy; a file that could not be read at all, or that held entries that were left out and of which no copy could be kept, is moved aside by the next save instead of being replaced, and the save fails (the file stays as it is) if that cannot be done. The first save failure of a streak is thrown, so the caller tells the user once; further failures before a save works again are silent, because every scan saves (`InstalledLedgerStore`, `:201`, `save` `:258`; `UnreadableCopies`, `util/UnreadableCopies.kt:14`).

## 10. The user interface: words, states and components (`ui/`)

### Navigation and always-visible feedback (`ui/AppRoot.kt`)

Five rail tabs (`ui/AppRoot.kt:65`): Library, Updates, Downloads, Storage, Settings, plus the detail
overlay (`Back` is a 48 dp tonal button). The rail is 128 dp wide (`:74`). Badges: Downloads shows
`taskCounts(...).total` (`ui/TaskCounts.kt:68`): every task that is not finished, paused ones and failed
ones included, so a failure never lowers the number; it turns red with "!" when any failed
(`:89-91,151-159`). Updates shows the number of available updates (`rail-badge-Updates`). The Downloads
page's header and the activity indicator count with the same `taskCounts`.

**Activity indicator** (`ActivityIndicator`, `:235`), at the bottom of the rail on every page: built by
`activitySummary` (`ui/TaskText.kt:568`) from all tasks and the archive progress map. It names the job
that needs the user first: headline "Needs you" with an attention mark and no spinner, for the system
prompt ("Confirm the install") and then for a download ready to install ("Press Install"). A prompt whose Stop was pressed (`stopWaitsForAndroid`, `ui/TaskCounts.kt:61`) is not one to confirm: it is not "Needs you", it counts with the installs (`taskGroup(task)`, `:57`; the Downloads page sorts it with the running ones, `downloadGroup(task)`, `ui/DownloadsScreen.kt:50`), and cards and the indicator say "Waiting for Android's answer" (`STOP_WAITS_LABEL`, `shortTaskLabel(task)`, `ui/TaskText.kt:128,378`). Then running
work ("Working", downloading, checking, handing over and placing data before getting ready and finishing),
then archive work, then a failure, then a paused download. With several jobs it says "N jobs" (the badge's
number plus archive work); a failure is shown in the error colour and counted ("1 failed") and is never
drawn as a success. It shows a measured bar only when the task has a number. Pressing it opens Downloads
(or Storage for archive work).

**Notices** (`Notices.kt`): `NoticeKind` Problem, Info, Success; an optional button (`NoticeAction`
OpenDownloads / OpenStorage); `Cheer` (Installed, Updated, Freed) only on a Success. `NoticeBar`
(`ui/AppRoot.kt:324`) sits **below** the page in the same column, so it never covers a button; it shows the
oldest notice until OK, "N more" and "Dismiss all" when several are waiting; problems, information and good
news differ by icon and colour. Only a Success notice with an Installed or Updated `Cheer` can carry a
playful line (`noticeQuip`, `:371`): a problem, an information notice, and anything about a delete
(`Cheer.Freed`) stay plain whatever the caller passed (rule 18 in `AGENTS.md`). Jobs that end while the
user is elsewhere are announced by the effect at `AppRoot.kt:106-134` through `outcomeNotice`
(`ui/TaskText.kt:490`): "X is installed", "X is updated to 1.1", and for a failure `failureNoticeText`
(`:511`): "X did not finish. <first sentence of the reason>. The Downloads page has the details." (the
message's own words, no extra colon; with an Open Downloads button, or Open Storage when the failure is
lack of space); a restore is worded plainly and gets no cheer. Nothing is posted when the task's own page
or Downloads is on screen, or the Updates page while the update's row is still there (`outcomeOnScreen`,
`:217`): a finished update is always announced on the Updates page, since the row leaves the list.
`TaskController.start` announcements for downloads waiting for Install come from `onAppVisible`.

### How task state becomes words (`ui/TaskText.kt`, all pure and tested by `TaskTextTest`)

`taskStatus(task, now, inStateMs, installedVersion, archived)` (`:111`) returns a `TaskStatus`: `line`
(plain status, always shown), `detail` (plain second line), `bar` (`Bar.None`, `Bar.Busy`, or
`Bar.Measured(fraction)`), `tone` (`Normal`, `Muted`, `Good`, `Error`), `step` and `quip` (the
`QuipSituation`, null where humour is forbidden). `stateStatus` (`:203`) has one branch per `TaskState`;
the detail of a task that has steps is prefixed "Step 2 of 4: downloading" (`stepText`). While `stopping`,
the detail says the task is pausing, or stopping the install, and that the download is kept, and no quip
is shown. Rules the branches follow:

- A bar is measured only where bytes exist: `Checking(GameData)`, `Downloading`, `Verifying`, `HandingOver`,
  `PlacingData` and `Paused` (its progress, muted). `Verifying` keeps the bar on the whole download (it
  does not jump back to 0 for each file; `verifyingBar`, `:92`) and measures the file itself only when the
  job's total is not known. Everything else that works is a busy bar with text saying on what; waits with
  no amount (`WaitingForDownload`, `WaitingForInstall`, `Installing`) have none.
- `Installing` is plain only: "Confirm the install in the system prompt". There is no signal when the user
  confirms, so the detail covers both: "Once you confirm, Android installs it; large games take a while."
  (`PROMPT_DETAIL`); after `PROMPT_HINT_AFTER_MS` (15 s, `:63`) it says that if it was already confirmed
  Android is still installing, and that a prompt not in view may be behind this window
  (`PROMPT_LATE_DETAIL`); it does not point to Stop install, because after a confirm Android may finish the
  install anyway. The 15 s are counted from when the task entered the state, not from when a page opened
  (`TaskStateTimes`, `ui/TaskCounts.kt:141`, recorded by `AppRoot`). The task card ticks every second only
  in `Installing` and during a retry countdown (`ui/Common.kt:368`). `HandingOver` with every byte copied
  says "Handed to Android. Waiting for its answer" (plain, busy bar).
- `Downloading` with a retry says "Connection dropped. Trying again in 3 s (retry 2 of 5)"; `stalled` says
  "Waiting for the server"; a speed under 1 MB/s picks the slow-download quip.
- `ReadyToInstall(why)` explains why it waits (not on screen, permission missing, prompt closed, stopped).
- `Done` says "Installed" or "Updated to <name>" **only while the installed list on screen shows the game
  at the catalog's version** (`finishStillTrue`, `:200`); after an uninstall or another version it says
  "Finished earlier. Not installed now" or "Finished earlier. Another version is installed now".
- **No playful line on a forbidden surface, whatever a branch names**: `mustStayPlain` (`:164`, an exhaustive `when` with no `else`: a new `PrepStep`, `FinishStep`, `ReadyWhy`, `CheckKind` or `TaskState` does not compile until someone decides whether it may ever be joked about) removes it
  for anything about an archived game (a restore job, or a package with an archive record), a stop under
  way, clearing an old download, deleting the downloaded files, removing old game data, a retry or a
  stalled download, a `HandingOver` that is no longer copying, the system prompt, and every state that is
  not a wait (paused, ready, done, failed). `quipSituationFor` (`:367`) is `taskStatus(...).quip`, so a
  screen cannot ask for a line the status does not allow.

`shortTaskLabel` (`:371`) gives the few words for library cards and the indicator ("Downloading 38%",
"Failed. Open for details"); `measuredFraction` (`:398`) drives the thin bar on a card's art. The wording of
confirmations is here too: `deleteDownloadText` (`:422`: how much it deletes, "Nothing that is installed is
touched", that Pause keeps it, and for an update that game data placed for the unfinished update is removed
too), `deleteDownloadAllowed` (`:440`: the page's side of `deleteRefusal`, not for a finished task), `deleteDownloadKeepLabel` (`:444`: "Keep downloading" while it
downloads or waits in line, else "Keep") and `uninstallDialogText` (`:451`: names the apps, what it frees
only when known, that saves on the headset are deleted). `downloadedBytes` (`:411`) tells the dialog the
size. The Storage page's folder rules are in `ui/StorageText.kt` (`folderOffer`, `:62`): what a download
folder row offers follows its task, the same as the game's own buttons, with no Delete while the install
uses it or the task is stopping, a marked row, and the shared `DeleteDownloadDialog`; an open
confirmation closes with a notice when the install starts using the folder, and the confirm button asks
again (`ui/StorageScreen.kt:516-546`).

### Page states (`ui/ScreenText.kt`, tested by `ScreenTextTest`)

- `libraryView` (`:80`) chooses what the Library shows: `Loading` ("Loading your library from <host>..."
  with a "Use the demo catalog instead" button for an own catalog), `LoadFailed` (the plain reason, "Try
  again", "Open Settings"), `EmptyCatalog` (says entries may have been dropped by the checks), `NoMatch`
  (a search names what was searched and offers "Clear search"; a filter alone says so about the filter,
  `filterEmptyText`, and offers "Clear filters"), `FilterNeedsList` (a status filter before any installed
  list is known says so) or `Grid`. A reload with titles shown puts a spinner in
  the refresh button and says "Library updated: N titles" for 3 s; a failed reload keeps the list, shows
  the error banner with "Try again" and `savedCopyText` ("Showing the copy saved today at 09:05").
- `updatesEmptyState` (`:153`): "Looking at what is installed..." until the ledger has any source; then
  "Checking for updates..." while checking or while no catalog has loaded; "Couldn't check for updates" if
  there is none and an error; `CouldNotScan` (`COULD_NOT_SCAN_TEXT`, `:212`) when the first scan failed
  and no earlier list is known, so the page does not claim anything; `ScanFailedListShown` (`:141`) when the
  latest scan failed but a list is shown (saved, or the last good one): "No update found in the list
  shown", resting on the list from the time it was scanned and how to try again (`scanFailedListText`,
  `:205`), never "up to date"; "Everything is up to date" only when a catalog is loaded, no check runs,
  and a list of installed apps is known whose latest scan did not fail. Each row shows a one-line summary
  ("Downloads 1.2 GB · skips 7.3 GB · needs 2.7 GB free", `updateSummaryLine`) with the full plan behind
  "Details"; the note about a game another app installed waits behind "Details" only while the update's own refusal is shown (`showInstallerNote`). **Not offered as updates**: newer entries that `gameDataRefusal` refuses (`UpdatesState.notOffered`) are listed under the heading `NOT_OFFERED_TITLE` ("Not offered as updates") with `NOT_OFFERED_INTRO`, one row each with the installed and the library version (`notOfferedVersionLine`) and the reason, and no Update button (`ui/UpdatesScreen.kt:191-228`, `ui/ScreenText.kt:176-205`). A page with only such rows does not show an empty state (`updatesHasRows`, `:176`), and does not count them in the rail badge. The same ids make `statusOf` show the game as installed on a Library card and its page (the reason is the page's note), and the Library "Updates" filter leaves it out.
- `catalogUrlProblem` (`:220`): Settings refuses an address that is not http(s) before saving.
- Storage says "Measuring storage..." (`MEASURING_TEXT`, `:231`) first and while it re-measures; the
  page does not state what it does not know (`ui/StorageText.kt`): after a failed scan a missing size says
  the list could not be checked, not that a size is coming (`missingSizeText`); before the first scan, or
  after a failed one, it does not say there is nothing to clean up (`cleanupEmpty`, which asks the snapshot itself whether leftovers were looked for, `StorageSnapshot.leftoversLookedFor`, `storage/StorageRepository.kt:65`, set only for a measurement made with a scan of this run); sizes of apps from a
  saved list say they are not known yet and no amount is claimed in confirmations; "No installed apps" is
  never shown while the list is still being read. A delete in progress shows "Deleting..." on its row;
  several uninstalls show "Uninstalling 2 of 5: <app>" with a bar.
- Downloads: sorted by what needs the user (`downloadGroup`, `ui/DownloadsScreen.kt:36`), a header
  (`downloadsHeader`, `ui/TaskCounts.kt:99`): the counts by group ("1 to confirm, 1 downloading, 2 in line,
  1 failed", `countsText`), then how much is left to download and about how long, from running and waiting
  downloads only (paused ones are not counted; a queued download counts at the game's full size and is
  marked "up to", an update's amount is left out because only what changed is downloaded); "Clear
  finished" for several Done rows, an empty state with "Go to Library".
- The Library's first start shows a welcome card (`WelcomeCard`, `ui/LibraryScreen.kt:322`; the flag is
  `SettingsStore.welcomeSeen`): what QuestShelf is, that the library is a demo until a catalog address is
  set, the one permission it needs; "Got it" dismisses it for good. The install-permission banner shows
  after it.

### Playful lines (`ui/Quips.kt`, tested by `QuipsTest`, `UxTest`)

`QuipSituation` (`:28`) is an enum of situations, each with its lines (at most 70 characters; no promises,
nothing about saves, deleting or uninstalling, and no line that could contradict the plain line above it:
a place in line, a kind of server, a step). There is deliberately no situation for archive, kept data,
saves, failures, refusals, retries, deletes, permissions, the helper or the system prompt (the former
`Retrying` and `Freed` situations are gone); `mustStayPlain` and `noticeQuip` enforce it where a caller
could still pass one. `quipLine` (`:253`) picks a line from shuffled bags: no repeat until all were
shown, never twice in a row, the same seed and slot give the same line. `rememberQuip` (`:313`) returns a
line only when `LocalPlayful` (the Settings switch, provided by `AppRoot` at `:136`) is on, after
`QuipConfig.delayMs` (2 s), rotating every 8 s; the rotation slot comes from the clock (`quipSlot`, `:287`),
so a page opened again carries on where it was, and a switch between the normal and slow-download lines waits
for the next slot (`quipSituationToShow`, `:295`). `Quip` draws the line as a small italic muted second line
(`QuipText`, tag `QUIP_TAG`). Where they appear: library loading, scanning, measuring, checking updates, task
phases (`TaskStatus.quip`), empty Downloads, "up to date", empty search or filter, a tidy Storage, and
Success notices for an install or an update (not for a deleted download). Screenshot tests use no delay, no
rotation and a fixed seed (`QuipConfig`). "Playful messages" is a switch on the Settings page
(`ui/SettingsScreen.kt:139-157`, `Settings.setPlayfulMessages`); the plain lines carry all the information.

### Controls and sizes (`ui/Controls.kt`, theme in `ui/Common.kt`)

`PrimaryButton`, `SecondaryButton`, `TonalButton`, `QuietButton` (all at least `TargetHeight` 48 dp),
`DangerButton` (outlined in the error colour; placed `DangerGap` 24 dp from the safe one),
`DangerConfirmButton` (a dialog's confirm that deletes or uninstalls), `ProgressBar` / `BusyBar` (8 dp,
`BarHeight`; a neutral track), `Spinner`. `LocalClock` and `rememberNow` (`:32,42`) feed every
time-dependent text so it ticks (every 30 s, every second where a countdown runs); `LocalStillMotion`
(`:38`) freezes animation in screenshot tests. The typography is larger than Material's (`Common.kt:100-115`):
secondary text 14 sp, body and buttons 16 sp. Dialog buttons: "Keep" on a dialog whose confirm deletes
something, "Cancel" on the others. "Delete download" is the only wording for removing downloaded files and
always asks (`DeleteDownloadDialog`, `ui/Common.kt:608`; the game's page and the Storage page use the same
dialog and `deleteDownloadText`) with "Keep" (or "Keep downloading" while it downloads), "Pause instead"
when pausing is possible, and the red "Delete download". Uninstall from a game's page uses `UninstallDialog`
(`:637`), the same as Storage, and offers "Archive instead" when the helper is connected. An uninstall from
a game's page shows "Uninstalling..." on the game's buttons until the installed list no longer shows it, and
Android's yes is confirmed by an information notice (`uninstalledText`) and a new scan, as on Storage.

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

`:app:testDebugUnitTest` runs 792 test methods (JUnit 4; Robolectric for UI), as `scripts/verify.ps1` counted
them at the last full check, at commit `528cb8f` (0 failed, 0 skipped, 34 of them screenshot tests, 34 PNGs; 0 lint errors, 22 lint warnings). `scripts/verify.ps1` fails if any is skipped. All
under `app/src/test/java/dev/questshelf/`:

| File (tests) | Covers |
| --- | --- |
| `CatalogTest` (12), `CatalogRepositoryTest` (6), `CatalogProblemTextTest` (3) | link resolving, dropping invalid/duplicate/non-http/negative/clashing entries, picture addresses, folder uniqueness, file-name safety, broken JSON, bundled demo catalog (expects 5 games); latest address wins, saved copy sanitised, last check time; plain network-failure wording and the offline case |
| `FileDownloaderTest` (33) | whole download, resume, `If-Range` and validator handling, Range ignored, 416, skip complete, checksum with progress, 404 not retried, unknown size, cancellation; the catalog size as a limit: a server file of another size (announced, in a `Content-Range`, a byte too many, a short answer with a definite end) fails once with `FileSizeMismatchException`, a short answer with no definite end stays retryable, a 206 that does not start where the part ends, a part never looks complete early, progress never passes the total |
| `SearchIndexTest` (10), `SafePathsTest` (3) | matching and ranking; single-segment and canonical-parent checks |
| `ObbInstallerTest` (10) | move, replace by copy, progress, old data survives, a failed swap puts the download back, listing, `deleteFile` only plain files, hostile names |
| `StorageRepositoryTest` (10) | leftover delete rules (fresh list only, not installed, direct child), record file not counted, measuring flag, re-measure on a new scan |
| `GameTaskManagerTest` (9) | download-folder delete, outside-root refusal, delete failure, data-only restore state, cancel with undeletable files |
| `UpdatePipelineTest` (38) | the whole job with fakes: stale and part files discarded, the order (new-named data, APK, same-named data, removal), skipping unchanged data, hashing once, blocked APKs change nothing, refusal and cancelled prompt leave a working game, no removal without a working scan (and with Android asked about one package), pending game data kept, adopted or removed, `Done` waits for the installed list |
| `PipelineSafetyTest` (47) | the point of no return and what follows, against a real `FileDownloader` and MockWebServer: Delete refused after the commit (also from Storage) and while game data is placed; stop then delete while Android holds the install; a silent update stopped after hand-over ends as installed; pending data kept while a handed-over install of an earlier run is still open; a server that starts over on every attempt runs out of retries; a data-only entry refused for a game QuestShelf did not install and allowed for one it did; a ready game does not wait for another game's download; no hand-over once QuestShelf is off screen after waiting for the lock; the install record saved before the download is deleted; Pause keeps hashed files; pending data adopted on Android's yes; a finished task dropped when a scan no longer shows the game; plain failure sentences |
| `TaskPhasesTest` (12), `tasks/TaskStateTest` (6), `tasks/JobGateTest` (5) | the phases a job goes through (getting ready, which game it waits for, hand-over then prompt then finishing, stall, retries that really fail, Verifying and Pause, stop during the prompt, a delete during finishing), flags and job steps; the gate's rules (a stop before the commit, after it, a racing commit) |
| `tasks/JobMessagesTest` (19) | `downloadFailure`, `notEnoughSpaceText`, `interruptedDownloadsText`, the delete-refused sentences: plain words, no class names or raw network text for a known cause, no advice to uninstall |
| `update/UpdatePlannerTest` (45) | every row of the plan table, superfluous rules (the two categories, hostile names), unconfirmed installed version, figures, free space, `gameDataRefusal` (a job that installs no APK, another installer, the same build installed elsewhere), nothing superseded without QuestShelf's own record |
| `update/PendingGameDataTest` (14) | `resolveAbandoned`: deletes only the abandoned entry's files, as placed, never the installed game's, nothing without a fresh scan, adoption when the version changed or the same version was installed after the files were placed, nothing when Android gave no time |
| `update/ApkCheckTest` (13), `update/UpdatesTest` (18) | the pre-install verdicts and key lineage; `updateAvailable`, `updateAllChoice` and list texts |
| `update/DownloadFolderRecordTest` (7), `update/InstallRecordStoreTest` (17), `update/UpdateCenterTest` (5) | folder record matching and staleness; install record persistence, numbered unreadable copies, a file that cannot be read is never saved over, dropped records without a copy, forgetting only a record nobody wrote meanwhile; the Updates list (an entry the job would refuse is kept in `notOffered`, not offered) and check timing |
| `InstalledAppsTest` (11), `install/InstalledLedgerTest` (17) | first-launch ledger, saved list not used for decisions, failed and empty scans, one notice per streak, rescans, a stale ledger never makes data deletable; merge, status line, `listNotCheckedProblem`, refresh timing, store (a file that could not be read is kept aside before a save) |
| `InstallMessagesTest` (11), `InstallStatusReceiverTest` (10) | failure wording (never advises uninstalling; downgrade, publisher, archived cases, what changed while a job waited); the receiver hands an answer only to the request that owns it (a session id only to the install bound to it; no session id by the package named; an uninstall rejects a session id) |
| `download/WorkNotificationTest` (2) | the notification's title and text are true for every phase the service covers; every state maps to a phase or none |
| `AppContainerTest` (1, Robolectric) | an uncaught failure in the app scope becomes a notice |
| `privileged/ShellCommandTest` (11), `AdbShellHelperTest` (20), `DadbLinkOpenerTest` (7), `AdbKeyStoreTest` (4) | commands and hostile input; connection states and advice (including when an attempt began); real `dadb` against `FakeAdbd` (**PC only**); key store |
| `archive/ArchiveManagerTest` (35), `ArchiveStoreTest` (18), `ArchiveTextTest` (21) | every archive step and ending, step reports, reconcile, reinstall, delete kept data; records, unreadable copies, a file that cannot be read is never saved over; wording by `archiveStanding` (kept, folder lost, not confirmed), the step text and its bar fraction |
| `ui/StatusTest` (6), `StorageTextTest` (13), `SystemScreenTextTest` (3) | `statusOf`; `ui/StorageText.kt`: `folderOffer`, `archiveNoticeKind`, missing sizes, the empty-cleanup line, uninstall text; system-screen notices |
| `ui/TaskTextTest` (42), `TaskProgressTextTest` (3), `ScreenTextTest` (12), `QuipsTest` (21) | every state's words and bar, `mustStayPlain`, `finishStillTrue`, counts and the Downloads header, confirmations, outcome notices, the activity summary; the Verifying bar; page states; the playful lines (short, no promises, no forbidden subject, no repeats, seeded, rotation from the clock) |
| `ui/UxTest` (35) | the UX behaviours end to end on real screens: confirmations, danger buttons, Stop vs Delete, the badge and indicator, announcements, Updates and Library states, welcome card, playful switch and forbidden surfaces, notices, Storage measuring and archive placeholder |
| `ui/TaskUiTest` (18), `StorageUiTest` (19), `SettingsUiTest` (1) | Robolectric UI for the task and Storage fixes: finished tasks that no longer say Installed, badge, indicator and header counting the same tasks, delete dialogs closing when the install starts, "Needs you", no playful line on a restore or a delete notice, Storage folder rows and their dialogs, uninstall marks and notices, archive bars, the approval countdown not restarting |
| `ui/UiBehaviourTest` (27), `ArchiveUiTest` (19), `UpdatesUiTest` (22), `InstalledScanUiTest` (7) | Robolectric UI behaviour: notices, system-screen and Open failures, "list not checked" refusals, archive flows, the Updates page and rail badge, "Update all" leaving blocked ones out, a failed first scan, the scan line |
| `screenshots/ScreenshotTest` (34) | renders the screens with `FakeServices` into `docs/screenshots/` (`15-updates.png` and `16-updates-empty.png` are the updater's, `17`-`34` the UX states, `33-storage-download-in-use.png` the Storage row of a download the install uses, `34-updates-not-offered.png` the "Not offered as updates" section) |

Helpers, not tests: `privileged/FakeAdbd.kt`, `screenshots/FakeServices.kt`, `screenshots/UpdatesWorld.kt`.

No direct tests: `DownloadService`, `AndroidAppFacts`, `AndroidPackageFacts`, `androidScan`, the number
formatters and the exact timing of the download retry loop. The on-device behaviour of everything in
sections 2, 7, 8, 9 and 10 is listed in `docs/HEADSET-TESTING.md` and has not been checked.
