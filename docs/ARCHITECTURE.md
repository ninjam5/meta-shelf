# QuestShelf architecture

Audience: AI coding agents (and people) changing this project. Read `AGENTS.md` first for the rules.
Every `path:line` below was read from the code; paths are relative to
`app/src/main/java/dev/questshelf/` unless they start with `app/` or `docs/`. Line numbers drift:
when you edit a file, fix the references here that moved.

Terms:

- **Catalog**: a JSON document listing games. Modelled by `Catalog`, `Game`, `RemoteFile` (`data/Catalog.kt`).
- **APK**: the Android app file (a game may have split APKs). **OBB**: a large game-data file that must
  end up in `Android/obb/<packageName>/`.
- **Task**: the download-then-install job for one game, held by `GameTaskManager`.
- **Download root**: `context.getExternalFilesDir("downloads")`, falling back to `filesDir/downloads`
  (`tasks/GameTaskManager.kt:108`). Each game has a folder named `Game.safeId` inside it.
- **Part file**: `<final name>.part`, where a file is written until it is complete and verified.
- **Archive / archived app**: an app uninstalled with its data kept (`pm uninstall -k`). Android forgets
  its name and icon, so QuestShelf keeps a record (`ArchivedApp`).
- **Helper**: the "archive helper", a loopback ADB connection that gives QuestShelf shell rights
  (uid 2000) on the headset, used only for archive commands.
- **Shell user**: Android's `shell` account (uid 2000, what `adb shell` runs as).

## 1. Big picture and wiring

```
 Settings (catalog URL) --+
 demo_catalog.json -------+--> CatalogSource --> parseCatalog --> sanitizeCatalog --> CatalogRepository.state
                                 (load)                                                    |
 LibraryScreen / SearchIndex <------------------------------------------------------------+
        | user taps Download / Restore
        v
 GameTaskManager.start(game)
        | 1. downloadAll: FileDownloader per file (Range resume, size + SHA-256 check)
        | 2. ApkInstaller.install: PackageInstaller session; the system shows its own prompt
        | 3. ObbInstaller.install: atomic move into Android/obb/<package>/
        | 4. delete the download folder, refresh InstalledApps
        v
 TaskState flow --> Downloads / detail / library cards

 StorageRepository: measures; deletes download folders and leftover OBB folders.
 ApkInstaller.uninstall: normal uninstall (system prompt, saves deleted).
 ArchiveManager --(PrivilegedShell, ShellCommand)--> loopback ADB: uninstall keeping data.
```

### Construction order and start-up (`QuestShelfApp.kt`)

`QuestShelfApp.onCreate` (`:35`) builds one `AppContainer` (`:68`). Properties initialise in this
order, and later ones use earlier ones:

1. `notices` (`NoticeBoard`), then `scope` = `SupervisorJob() + Dispatchers.Default` plus a
   `CoroutineExceptionHandler` that turns an uncaught failure into a notice (`:76-79`).
2. `http` (`OkHttpClient`, 20 s connect, 30 s read), `foreground` (`AppForeground`, `:42`).
3. `settings`, `catalog`, `installedApps` (registers a package-change receiver and scans once),
   `apkInstaller`, `obbInstaller`.
4. `helperKeys` = `AdbKeyStore(filesDir/helper)`, `privilegedShell` = `AdbShellHelper(scope,
   DadbLinkOpener(keys))` (private), `helper` = a `HelperController` wrapper around it (`:95-100`).
5. `archive` = `ArchiveManager(...)` (`:102-116`): own package name, `userId = Process.myUid() / 100000`,
   and a `refresh` callback that reloads `installedApps` and `storage` (`storage` is assigned later; the
   lambda only runs after construction).
6. `tasks` = `GameTaskManager(...)` (`:118-129`), with `isArchived` reading `archive.archived`.
7. `storage` = `StorageRepository(...)` (`:131`).
8. `init` (`:133-143`): `catalog.refresh()`; a collector that calls `tasks.restore(games)` for every
   published catalog; `archive.start()` (load records, reconcile, then watch for reinstalls); and, if a
   key file already exists, one quiet `privilegedShell.connectQuietly()` (`:142`). A failed quiet try ends
   as `HelperState.NotConnectedAtStart`, shown on Settings as a calm "Not connected" line, not an error.

`MainActivity` (`MainActivity.kt:11`) hands the container to Compose with `LocalContainer`
(`ui/Common.kt:62`, typed `AppServices`).

### Modules

| Package | Responsibility |
| --- | --- |
| root | `AppServices.kt` (interfaces the screens read), `Notices.kt` (user messages), `QuestShelfApp.kt` (`AppContainer`), `MainActivity.kt` |
| `data/` | catalog model and sanitising (`Catalog.kt`, `CatalogSource.kt`), `CatalogRepository`, `Settings` |
| `search/` | `SearchIndex` (in-memory ranked fuzzy search) |
| `download/` | `FileDownloader` (one file, resumable, abortable); `DownloadService` (foreground notification and locks only) |
| `install/` | `ApkInstaller` + `InstallStatusReceiver`; `ObbInstaller`; `InstalledApps` |
| `tasks/` | `GameTaskManager`, `TaskState`, `GameTask`, `InstallMessages.kt` |
| `storage/` | `StorageRepository` (measure, delete leftovers) |
| `privileged/` | `ShellCommand` + `ShellAnswers` (the only way to build commands and read answers), `PrivilegedShell`/`HelperController`/`HelperState`, `AdbShellHelper` (connection state machine), `AdbKeyStore`, `DadbLinkOpener` (real ADB) |
| `archive/` | `ArchiveManager` (procedure, reconcile), `ArchiveStore` (records), `AndroidAppFacts`, `ArchiveText` |
| `ui/` | Compose screens and shared pieces |
| `util/` | `Format.kt` (bytes, speed, ETA, date), `SafePaths.kt` (path containment) |

## 2. From catalog to installed game

1. **Pick a source** (`data/CatalogRepository.kt:108`): blank catalog URL means `AssetCatalogSource`
   (reads `demo_catalog.json`); otherwise `UrlCatalogSource` (HTTP GET on IO, `data/CatalogSource.kt:84`).
2. **Parse and sanitise** (`parseCatalog`, `data/CatalogSource.kt:37`; `sanitizeCatalog`, `:57`). Bad JSON
   becomes an `IOException` with a readable message. Relative links are resolved against the catalog
   URL, then entries failing `Game.isValid` are dropped, then duplicate ids, then games whose folder
   name (`safeId`, case-insensitive) is already taken. Every file's `name` becomes its sanitised
   `fileName`. Safety table: `AGENTS.md` section 5.
3. **Publish** (`CatalogRepository.refresh`, `data/CatalogRepository.kt:66`): latest-wins. A new call
   cancels the older load, and `publish` drops the result of any load that is no longer the latest
   (`:102`). On failure it shows the saved copy (same source label only) plus an error, or just the
   error. The cache (`filesDir/catalog_cache.json`) is written only for `UrlCatalogSource` (`:78-82`),
   and read back through `sanitizeCatalog` (`:123-129`).
4. **Show and search**: `LibraryScreen` builds a `SearchIndex`, filters and sorts. Status comes from
   `statusOf(game, installedVersions, archivedVersions)` (`ui/Common.kt:116`): an installed package wins;
   else an archive record gives `Archived` (or `ArchivedCatalogOlder` if the catalog's
   `versionCode` is between 1 and the archived one); else `NotInstalled`.
5. **Start** (`GameTaskManager.start`, `tasks/GameTaskManager.kt:120`): `Queued`, then a job runs
   `runPipeline` (`:231`). Restoring an archived game uses exactly the same path.
6. **Download** (`downloadAll`, `:249`): the list is every APK plus the OBBs not already in place. With
   known sizes, free space is checked (`:254-266`: remaining download + a second APK copy + 256 MB).
   Files go one at a time; per file up to 5 retries after an `IOException`, with growing delay;
   `FatalDownloadException` (4xx other than 408/429, checksum mismatch) is not retried (`:286-297`).
   Progress becomes `Downloading` about every 300 ms (`SpeedMeter`, `:339`).
7. **Install the APK** (`installAll`, `:304`): skipped if the catalog `versionCode` is above 0 and equals
   the installed version (`needsApk`, `:238`). `ApkInstaller.install` writes a `PackageInstaller` session
   and commits; the system reports to `InstallStatusReceiver`, which starts the system confirmation
   activity for `STATUS_PENDING_USER_ACTION` (`install/ApkInstaller.kt:128-135`). The caller waits on a
   `CompletableDeferred`. A failure becomes `Failed` through `installFailureMessage`
   (`tasks/InstallMessages.kt:14`): the system's own text, except when the package is archived and the
   system reported a conflict (different signer or older version), where the text says to use Delete
   kept data first.
8. **Place OBBs** (`ObbInstaller.install`, `install/ObbInstaller.kt:51`): per file, move (or copy) to
   `<name>.tmp`, then one atomic rename over the target; if that rename fails after a move, the download is
   put back (`putBack`, `:111`), or left as `.tmp` if even that fails, and never deleted. Every path goes through `SafePaths.childOf`.
9. **Clean up**: delete the download folder (a notice if some files remain, `tasks/GameTaskManager.kt:326-335`),
   `installedApps.refresh()`, task `Done`. `Done` stays until the user presses Clear (`dismiss`).

The system install and uninstall prompts cannot be skipped by a normal app. The code asks for
`USER_ACTION_NOT_REQUIRED` on API 31+ (`install/ApkInstaller.kt:95-98`); whether Horizon OS honours it
is unverified.

## 3. The services seam (`AppServices.kt`)

Screens never see concrete classes. `LocalContainer` provides `AppServices` (`AppServices.kt:22`), whose
members are interfaces: `SettingsStore`, `CatalogStore`, `AppInventory`, `PackageActions` (only
`canInstall`, `permissionIntent`, `uninstall`), `TaskController`, `StorageController`,
`ArchiveController` (`archive/ArchiveManager.kt:80`), `HelperController` (`privileged/PrivilegedShell.kt:46`)
and `Notices` (`Notices.kt:22`), plus `scope`. `AppContainer` is the only production implementation.
`app/src/test/java/dev/questshelf/screenshots/FakeServices.kt` implements the same interface with fixed
state and records every call in `calls`; screenshot and UI tests render the real screens against it.

Consequence: a new thing a screen reads or calls must be added to the interface **and** to `FakeServices`.
`ApkInstaller.install` is not on `PackageActions` (screens never install directly; the task manager does).

## 4. The task state machine (`tasks/GameTaskManager.kt`)

State is `GameTaskManager.tasks`: `StateFlow<Map<gameId, GameTask>>`. A game with no entry has no task.
The map changes only through `setState` (`:206`) or `_tasks.update` in `cancel`, `dismiss`, `restore`,
`deleteDownloadFolder`. Nothing is persisted: after a restart, tasks are rebuilt from the files on disk.

`isBusy` = Queued, Downloading, Installing or CopyingData (a job is running); `isActive` = busy or
ReadyToInstall (drives the Downloads badge) (`:61-65`).

| State | Meaning |
| --- | --- |
| `Queued` | Job created. Stays `Queued` while waiting for the single download slot and through the free-space check, until the first progress report. |
| `Downloading(done, total, bytesPerSecond)` | Files downloading (or finished and the pipeline is about to continue). `total` is -1 if unknown. |
| `Paused(done, total)` | Stopped by the user or restored from disk, partial data kept. |
| `ReadyToInstall` | Nothing left to download; waiting for the user to press Install. |
| `Installing` | APK handed to the system, usually waiting for the user to confirm. |
| `CopyingData` | Moving OBB files into place. |
| `Done` | Finished. |
| `Failed(message)` | An error; the message is shown to the user. |

| From | To | Trigger and location |
| --- | --- | --- |
| none, `Done`, `Paused`, `ReadyToInstall`, `Failed` | `Queued` | `start(game)` (`:120`). Ignored while `isBusy`. Resume, Install, Try again, Update and Restore all use it. |
| `Queued` | `Downloading` | First progress callback (`:282`; the first `SpeedMeter.sample` returns 0, so it fires at once). A complete file on disk also reports at once (`FileDownloader.kt:38-41`). |
| `Downloading` | `Downloading` | Progress, retry after `IOException` (`:295`, speed 0), file finished (`:300`). |
| `Queued`/`Downloading` | `Failed` | Any non-cancellation exception caught in `start` (`:128-130`): no files (`:232`), not enough storage (`:262`), `FatalDownloadException`, retries exhausted (`:293`), a name that is not a single path segment (`UnsafePathException`), disk errors. |
| `Queued`/`Downloading` | `Paused`, `ReadyToInstall` or `Failed` | `pause(id)` (`:135`): cancel and join, then `stateFromDisk` (`:220`): `ReadyToInstall` if every pending file is complete or nothing is pending, `Failed` for an entry with no files (or an `IOException` reading the disk), else `Paused(bytesOnDisk, total)`. |
| `Downloading` | `ReadyToInstall` | Download done, an APK is needed, and the app is not on screen or "Install unknown apps" is off (`:241-244`). |
| `Downloading` | `Installing` | Download done, APK needed, allowed, on screen. The install lock is taken first (`:246`). |
| `Downloading` | `CopyingData` / `Done` | No APK step needed (version already installed, or data-only entry): `CopyingData` if there are OBBs (`:320-321`), else straight to `Done`. |
| `Installing` | `CopyingData` / `Done` | Install succeeded; OBBs or not. |
| `Installing` | `ReadyToInstall` | The user cancelled the system prompt (`InstallResult.Cancelled`, `:309-312`). |
| `Installing` | `Failed` | `InstallResult.Failure` (`:313-316`), message via `installFailureMessage`. |
| `CopyingData` | `Done` / `Failed` | OBBs placed / `IOException` from `ObbInstaller` (caught in `start`). |
| any with a task | removed, or `Failed` | `cancel(id)` (`:153`): cancel and join, delete the game's folder. Removed on success; `Failed("Could not delete ...")` if files remain or a name was unsafe. |
| `Done` | removed | `dismiss(id)` (`:168`). |
| any with a task | removed | `deleteDownloadFolder(folder)` (`:195`, from Storage). Throws `IOException` for an unsafe name (nothing touched) or files that stay; the screen reports it. |
| none | `Paused`, `ReadyToInstall` or `Failed` | `restore(games)` (`:173`): for each catalog game with a folder and no task; a `Paused` with 0 bytes is skipped. Run for every published catalog. |

Easy to get wrong:

- There is no "Uninstalling" or "Archiving" task state. A normal uninstall is `PackageActions.uninstall`
  called from the UI (`ui/Common.kt:389-395`, `ui/StorageScreen.kt:346-348`); its failure goes to
  `Notices`. Archiving is `ArchiveManager` with its own `busy` set (section 7).
- Pressing Install on `ReadyToInstall` calls `start` again and re-runs the whole pipeline; finished files
  are skipped by `FileDownloader`, so the state briefly flickers through `Queued` and `Downloading`.
- After an install succeeded but the OBB step failed, a retry skips the APK only when the catalog
  `versionCode` is above 0 and equals the installed version (`:238-239`); with 0 the APK is installed again.
- `Failed` keeps the downloaded files until Delete download, a successful retry, or Storage removes them.
- A task is keyed by `Game.id`, its folder by `Game.safeId`. `sanitizeCatalog` keeps only one game per
  folder name, so two games cannot share a folder.

### Concurrency control inside the manager

- `downloadSlot = Semaphore(1)` (`:93`): one download at a time, held only around `downloadAll` (`:234`).
- `installLock = Mutex()` (`:94`): one install at a time, held for all of `installAll` (`:246`), including
  waiting for the user to answer the system prompt. A prompt nobody answers blocks other installs; there
  is no timeout.
- `jobs: ConcurrentHashMap<gameId, Job>` (`:92`): `pause`, `cancel`, `deleteDownloadFolder` do
  `jobs.remove(id)?.cancelAndJoin()` before touching state or files. Keep that order.
- A collector in `init` (`:98-105`) starts `DownloadService` while any task is `Queued`/`Downloading`.

## 5. Threads and dispatchers

| Code | Runs on |
| --- | --- |
| Compose UI, button callbacks, `start/pause/cancel/dismiss` entry points | Main thread |
| `onReceive` of `InstallStatusReceiver` and of the package-change receiver in `InstalledApps` | Main thread |
| `AppContainer.scope` (`SupervisorJob + Dispatchers.Default + exception handler`, `QuestShelfApp.kt:76`): every `scope.launch` | Default dispatcher |
| `runPipeline`, state updates, awaiting `ApkInstaller` results | Default (inside the job from `start`) |
| `FileDownloader.download` (OkHttp `execute`, writes, hashing) and its `onProgress` callback | `Dispatchers.IO` (`FileDownloader.kt:37`); a watcher cancels the HTTP call as soon as the coroutine is cancelled (`:94-108`) |
| Disk work in the task manager (`downloadAll` check, OBB install, deletes, `stateFromDisk`) | `Dispatchers.IO` |
| `ApkInstaller.writeSession`; catalog load and cache; `InstalledApps.refresh`; storage measure and `deleteLeftover` | `Dispatchers.IO` |
| `ArchiveManager`: the procedure and its mutex | Default (called via `launchReporting` on `scope`); file work (`store`, `facts`) on its `io` dispatcher (`Dispatchers.IO` in the app) |
| `AdbShellHelper`: connect and `link.shell(...)` | `io` dispatcher (`withContext(io)`, `privileged/AdbShellHelper.kt:92,151`); the "waiting for approval" hint timer on `scope` |
| UI-started deletes and archive actions | `container.scope.launchReporting(...)` (Default); the suspend functions switch to IO |

Consequences:

- State flows are written from several threads; `MutableStateFlow.update`/`.value =` are thread-safe, so
  keep all state changes going through them. Plain mutable fields read from other threads must be
  `@Volatile` or guarded by a lock (examples: `AppForeground.started`, `CatalogRepository.source`, the
  `lock` in `CatalogRepository` and `AdbShellHelper`).
- Cancelling a download aborts the HTTP call, so `pause`/`cancel` return promptly.
- Never block the main thread with file, package-manager or shell work.
- The system confirmation can only be started while one of our activities is visible: `AppForeground`
  (`QuestShelfApp.kt:42`) and the check at `GameTaskManager.kt:241`.
- A command to the helper can take up to the socket timeout, 120 s (`privileged/DadbLinkOpener.kt:19`),
  which also bounds the wait for the user's answer to the "Allow USB debugging?" prompt.

## 6. Invariants each module relies on

### data/

- After `sanitizeCatalog`, every `Game` has a valid package name (`PackageNames`), non-blank id and
  title, files that are http(s) with non-negative sizes, unique non-clashing file names, a unique folder
  name; every `RemoteFile.name` is already its `fileName`. Downstream code uses these without re-checking
  (except path joins, which still go through `SafePaths`). Hand-built `Game` objects (tests) skip this.
- Image URLs (`iconUrl`, `bannerUrl`, screenshots) are not scheme-checked; they only go to Coil.
- `RemoteFile.size <= 0` means unknown; `Game.totalBytes` sums sizes.
- `CatalogSource.headersFor(url)` is asked for every file download (`QuestShelfApp.kt:126`); images load
  without these headers. Nothing yet limits which host receives them.
- `CatalogRepository.source` reflects the source of the latest `refresh()`.

### download/

- A file at its final name is complete and verified: it is created only by renaming the part file, last
  (`FileDownloader.kt:87`). `stateFromDisk` and the early return at `:38` rely on this.
- Resume sends `Range: bytes=<have>-` with no `If-Range`/ETag. Correctness relies on the size check and
  the optional SHA-256.
- `DownloadService` does not download; it holds a foreground notification, a partial wake lock (12 h cap,
  `DownloadService.kt:74`) and a Wi-Fi lock. Downloads run in the app scope and continue, unprotected, if
  the service cannot start.

### install/

- `InstallStatusReceiver` keeps a process-wide map of waiting requests (`ApkInstaller.kt:170`). Each
  `newRequest()` must be matched by one `complete()` or `forget()`. If the process dies during a prompt
  the result is lost; the task is rebuilt from disk at the next start.
- The result `PendingIntent` must stay mutable on API 31+ (`:193`); it targets the receiver explicitly,
  which is `exported="false"`.
- `ObbInstaller` takes only validated package names (`SafePaths.childOf` throws otherwise). It keeps an
  existing OBB until one atomic swap, and never deletes the download before it is in place: a failed swap
  after a move puts the download back by move or copy, and only if both fail leaves it as `<name>.tmp`
  with an error that says so (`:51-123`; three tests in `ObbInstallerTest`).
- `InstalledApps.versions` includes system packages; `InstalledApps.apps` excludes system apps and
  QuestShelf (`:62-63`) and is the list the Storage screen offers uninstall and archive for.
  Overlapping scans can finish out of order.
- A package archived with data kept does **not** appear in `installedApps.versions` (assumed: Android's
  package manager does not return a package uninstalled with data kept; unverified on a headset).

### tasks/ and storage/

- One job per game id; entries created only by `start` and `restore`, removed by `cancel`, `dismiss`,
  `deleteDownloadFolder`.
- A game's download folder contains only its files and their `.part` files; `deleteTree` on it is safe
  because `safeId` is one plain segment and `SafePaths.childOf` checks the canonical parent.
- Pipeline order: download, APK, OBB, folder cleanup. OBBs are moved out of the download folder, so a retry
  finds them in place via `ObbInstaller.isInPlace` and does not download them again.
- `StorageRepository` deletes only `deleteLeftover` targets and, through the task manager, download
  folders. App removal always goes through the system prompt (or the archive helper, section 7).
- `exactSizes` is true only with usage access **and** every per-app stats call succeeding. With exact
  stats the OBB size is inside the app's figures and `obbBytes` is 0 (`StorageRepository.kt:176-178`).
- The leftover list shows every `Android/obb` folder whose package is not installed, which includes the
  OBB of an archived app if its removal failed (the archive message says so, `ArchiveManager.kt:307-308`).

### ui/

- Screens hold no business logic beyond filtering and sorting. `GameActions` (`ui/Common.kt:334`) is the one
  place mapping a `TaskState` (or none, plus `InstallStatus`) to buttons. A new `TaskState` or
  `InstallStatus` needs a branch in `GameActions`, `TaskProgress`, `shortTaskLabel`, `statusOf` users
  (`LibraryScreen`, `GameDetailScreen`); the `when` expressions are exhaustive so the compiler finds them.
- Work started from a screen uses `container.scope.launchReporting(container.notices, ...)`
  (`Notices.kt:51`) so a failure becomes a notice, not a crash. `AppRoot` shows the oldest pending notice
  in a snackbar until the user presses OK (`ui/AppRoot.kt:115`).
- The detail page is an overlay in `AppRoot` keyed by game id, looked up in the current catalog; if the
  game vanishes the page closes (`ui/AppRoot.kt:55`).
- Navigation: a `NavigationRail` with four tabs (Library, Downloads, Storage, Settings) and the overlay.
- Files under `ui/` import only `HelperState` from `privileged/`; no screen can run a command.
- Every button that leads to a system settings screen calls `openSystemScreen` (`ui/Common.kt:170`) with a
  `SystemScreen` entry (`:145`): `InstallUnknownApps` or `UsageAccess`. If the screen is missing
  (`ActivityNotFoundException`) or refused (`SecurityException`) the user gets a notice that says so and
  names an `adb shell appops set <package> ...` alternative (`systemScreenProblem`, `:154`). The
  install-permission alternative (`REQUEST_INSTALL_PACKAGES allow`) has never been run on a headset.
- Text about an archived record comes from `archive/ArchiveText.kt` only, so a confirmed record
  ("Archived, saves kept") and an unconfirmed one ("Removed, saves not confirmed") are always worded apart.

## 7. Archive mode

Archive mode removes a game but keeps its saves. It relies on Android's "uninstall but keep data"
(`pm uninstall -k`), which needs shell rights, which QuestShelf gets from a connection to the headset's
own `adbd` on `127.0.0.1:5555`. The user starts that listener from a PC with `adb tcpip 5555` (needed
again after each headset restart), then presses Connect in Settings and approves a prompt. Restore needs
nothing special: Android re-attaches the kept data when the same package (same signer, same or newer
version) is installed again, so restore is the normal download and install.

### The helper's connection (`privileged/`)

`AdbShellHelper` (`privileged/AdbShellHelper.kt:46`) owns the state `HelperState` (`PrivilegedShell.kt:7`).
Only the app container and `ArchiveManager` hold the full `PrivilegedShell`; screens get `HelperController`.

| State | Meaning |
| --- | --- |
| `NotConnected` | Never tried, or the user disconnected. |
| `NotConnectedAtStart(advice)` | The quiet try made at app start-up did not reach the helper. Not an error: the user did not ask for it. `advice` is calm text (after a headset restart: run `adb tcpip 5555` again and press Connect). Shown without the error colour; Connect is offered. |
| `Connecting` | An attempt is running. |
| `WaitingForApproval` | Still connecting after 1.5 s: the headset is probably showing "Allow USB debugging?". |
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
moved aside as `archived.json.unreadable` and the user is told (`:77-107`). Records dropped on load for an
invalid package name are reported too, once: the original file is copied to `archived.json.unreadable` and the
list is saved without them (`:86-89`, `:115-136`). `ArchiveController.archived` shows only `finished` records.

### The archive procedure (`ArchiveManager.archiveLocked`, `archive/ArchiveManager.kt:195`)

One archive operation runs at a time (`mutex`), and `busy` holds the package so the UI shows progress.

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

If anything throws between steps 5 and 8 (for example the connection drops), `settle` asks Android what is
true now: still installed means the record is dropped and nothing was archived; not installed means the
record is kept as finished but unconfirmed; unknown leaves the record for the next start (`:321-336`).
`archive()` is documented as never throwing for an expected problem; anything unexpected reaches the
screen's `launchReporting` and becomes a notice.

### Reconciliation and reinstall

- At every start `ArchiveManager.start` (`:139`) loads the records (a message if unreadable), then
  `reconcile` (`:151`): for each record ask Android whether the app is installed (null means unknown, so the
  record is left for next time). Installed: the record is removed. Not installed and unfinished: the
  record becomes finished but unconfirmed (the archive got past the uninstall before the app stopped).
  Not installed and finished: unchanged.
- Afterwards `start` keeps collecting `inventory.versions`; when a finished record's package appears and
  `facts.isInstalled` agrees, the record is removed (`forgetReinstalled`, `:167`). It is skipped while the
  list is empty, and it takes the same mutex, so it never runs inside an archive.
- Restore (`ui/Common.kt:397`, `ui/StorageScreen.kt:244`): `tasks.start(game)`. If the install fails with a
  conflict while the package is archived, the message explains the signer/older-version rule
  (`tasks/InstallMessages.kt`). `restoreOption` (`archive/ArchiveText.kt:112`) decides what the Storage row
  offers: `Available` (catalog has the same or newer, or does not say), `CatalogOlder` (explanation, no
  button), `NotInCatalog` (explanation; QuestShelf cannot reinstall it).
- An app archived without being in the catalog is allowed (any user-installed app can be archived); it can
  only be restored by installing it some other way, which removes the record.

### "Delete kept data" (`deleteKeptDataLocked`, `:347`)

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

Storage lists user-installed apps with Open, Archive and Uninstall; the Archive dialog (`archiveDialogText`)
says what is removed, what is kept, how to bring it back, and that it has not been tried on every software
version. Without a connected helper, Archive and Delete kept data open an explanation with a button to
Settings. The archived list is split by `archivedSections` (`archive/ArchiveText.kt:49`): confirmed records
under "Archived, saves kept", unconfirmed ones in their own group "Removed, saves not confirmed", each with
its own intro (`ui/StorageScreen.kt:226-256`). Rows show date, size, icon (`ArchivedIcon`), notes from
`archivedNotes`, Restore and Delete kept data. Library cards and the detail page word archived titles with
`archivedStatusLabel` and `archivedDetailLine` (looked up through `rememberArchivedRecords`,
`ui/Common.kt:131`), and offer Restore instead of Download. Settings has the helper card with the setup steps,
state line and Connect/Disconnect (`ui/SettingsScreen.kt:141-200`). Only the two confirmation dialogs, the
helper-needed text and the archive result messages in `ArchiveManager` are worded outside `ArchiveText.kt`.

## 8. Manifest facts that code depends on

(`app/src/main/AndroidManifest.xml`; unchanged by archive mode)

- Permissions: INTERNET, ACCESS_NETWORK_STATE, REQUEST_INSTALL_PACKAGES, REQUEST_DELETE_PACKAGES,
  UPDATE_PACKAGES_WITHOUT_USER_ACTION, QUERY_ALL_PACKAGES, FOREGROUND_SERVICE,
  FOREGROUND_SERVICE_DATA_SYNC, POST_NOTIFICATIONS, WAKE_LOCK. `MANAGE_EXTERNAL_STORAGE` is not requested.
- `DownloadService` is `foregroundServiceType="dataSync"`, not exported; `InstallStatusReceiver` is not
  exported; `MainActivity` handles configuration changes itself and asks for a 1280x800 dp panel.
- `allowBackup="false"` (so the ADB key and records are not backed up); `usesCleartextTraffic="true"`.
- `POST_NOTIFICATIONS` is declared, but nothing in the code requests it at runtime.

## 9. Tests (what protects what)

`:app:testDebugUnitTest` runs 214 test methods (JUnit 4; Robolectric for UI). `scripts/verify.ps1` fails
if any is skipped. All under `app/src/test/java/dev/questshelf/`:

| File (tests) | Covers |
| --- | --- |
| `CatalogTest` (11) | link resolving, dropping invalid/duplicate/non-http/negative-size/clashing entries, folder uniqueness, file-name safety, broken JSON, bundled demo catalog (reads `src/main/assets/demo_catalog.json` relative to the module; expects exactly 5 games) |
| `CatalogRepositoryTest` (2) | latest address wins; saved copy is sanitised like a fresh one |
| `FileDownloaderTest` (11) | whole download, resume, Range ignored, 416, skip complete, checksum, 404 not retried, unknown size, cancellation (MockWebServer) |
| `SearchIndexTest` (10) | matching, ranking, typos, accents |
| `SafePathsTest` (3) | single-segment and canonical-parent checks |
| `ObbInstallerTest` (7) | move, replace by copy, old data survives a failed copy, a failed swap puts the download back (by move or copy) and never deletes it, package name cannot escape |
| `StorageRepositoryTest` (5) | leftover delete rules (not installed only, list loaded, direct child, failure reported) |
| `GameTaskManagerTest` (5) | download-folder delete, outside-root refusal, delete failure, data-only restore state, cancel with undeletable files |
| `InstallMessagesTest` (3) | archived-conflict wording |
| `AppContainerTest` (1, Robolectric) | an uncaught failure in the app scope becomes a notice |
| `privileged/ShellCommandTest` (11) | command templates, hostile package names and user ids, strict answer parsers |
| `privileged/AdbShellHelperTest` (19) | connection states, advice texts, uid check, one command at a time, lost link, the quiet start-up try (no listener is not an error; other causes keep their advice; a later Connect reports a real failure) |
| `privileged/DadbLinkOpenerTest` (7) | the real `dadb` client against `FakeAdbd` (key approval, rejection, timeout, identity). **PC only, not the headset** |
| `privileged/AdbKeyStoreTest` (4) | key created once, only two files, half-written/unreadable pair replaced |
| `archive/ArchiveManagerTest` (32) | every step and ending, ordering (record before uninstall, nothing deleted when checks are unknown), settle after a lost connection, reconcile, reinstall, delete kept data |
| `archive/ArchiveStoreTest` (11) | round trip, atomic write, corrupt file set aside, invalid names dropped and reported once with the file kept aside |
| `archive/ArchiveTextTest` (14) | summary, notes, restore options, grouping and wording of confirmed vs unconfirmed records |
| `ui/StatusTest` (5), `ui/StorageTextTest` (2) | `statusOf` including archive states; size and name-list text |
| `ui/SystemScreenTextTest` (3) | the notice for a missing install-permission or usage-access screen, and the command it names |
| `ui/UiBehaviourTest` (18), `ui/ArchiveUiTest` (16) | Robolectric UI behaviour: failed uninstall shown, notices, dialogs, archive flows, helper card |
| `screenshots/ScreenshotTest` (14) | renders the screens with `FakeServices` into `docs/screenshots/` (Roborazzi library) |

Helpers, not tests: `privileged/FakeAdbd.kt` (a stand-in adbd speaking enough of the ADB protocol for
`dadb`), `screenshots/FakeServices.kt`.

No direct tests: `ApkInstaller`/`InstallStatusReceiver`, `InstalledApps`, `DownloadService`,
`AndroidAppFacts`, the `GameTaskManager` pipeline (`start`, `pause`, retries, install order), and the
number formatters. The on-device behaviour of everything in sections 2 and 7 is listed in
`docs/HEADSET-TESTING.md` and has not been checked.
