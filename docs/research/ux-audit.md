# QuestShelf UX audit and bug hunt

Audience: the engineer who implements from this. Written from code and the renders in `docs/screenshots/`.
Nothing here was run on a headset or emulator. Paths are relative to `app/src/main/java/dev/questshelf/`.

**Line numbers** were read on 2026-12-19 while another agent was editing `GameTaskManager.kt`,
`FileDownloader.kt`, `Common.kt`, `StorageScreen.kt`, `InstalledApps.kt` and others. Each finding
also names the function or composable, so it can be found if lines moved.

Priority: **must** (users are misled or lose data/time), **should** (clear gain), **nice**.
Size: **S** (under half a day), **M** (one to two days), **L** (more).

---

## Summary: the ten changes that would help most, in order

1. **Fix the download retry loop** (must, S). A server that refuses connections or answers 5xx is
   retried every 1.5 s forever, never fails, and the bar jumps back to the start of the current file on
   every attempt (`tasks/GameTaskManager.kt:484-506`, bugs B1 and B2).
2. **Make "Cancel" stop throwing away downloads without asking** (must, S). In Queued, Downloading,
   Checking and Installing, "Cancel" deletes every downloaded byte, with no confirmation, right next to
   Pause (`ui/Common.kt:396,400,417`). Rename it "Delete download" everywhere and confirm with the size.
   In `Installing`, replace it with "Stop" that keeps the files (B7).
3. **Tell the truth about each phase of a job** (must, M). "Waiting for another download to finish" is
   shown for the first scan and folder preparation even when nothing else downloads. "Confirm the install
   in the system prompt" is shown while the APK is still being copied, and for up to 30 s after the user
   confirmed. "Checking the downloaded app" is shown while the job waits, maybe for minutes, for another
   game's prompt. Add a `phase` to the task state and one line of text per phase (B4, B5, B6; Part 1
   table).
4. **Show measured bars for the long silent steps** (must, M). These are: the SHA-256 check after each
   download (minutes for a large OBB, and Pause does nothing until it ends, B3), copying the APK into the
   installer session, copying game data into `Android/obb` when it cannot be renamed, and the
   retry wait ("Connection dropped. Trying again in 3 s, attempt 2 of 5"). The byte counts already exist in
   loops in the code (Part 1, "measurable" column).
5. **Make outcomes visible from every tab** (should, M). A failed download makes the Downloads badge go
   *down* (`ui/AppRoot.kt:55`, `isActive` excludes `Failed`), so failure looks like success from
   another tab. Count Failed in the badge with an error colour. Post a notice when a job ends in `Failed`
   or `Done` while that game is not on screen. Add a one-line activity strip in `AppRoot`, below the rail
   or above the notice bar, with the running job's title, phase and percentage (B9).
6. **Updates page: stop saying "Everything is up to date" when it does not know** (must, S). It says so
   while the catalog loads, after a failed load with no saved copy, and before the installed apps were
   ever scanned (`ui/UpdatesScreen.kt:94-109`, B10). Show "Checking...", "Could not check" or "Looking
   at what is installed..." instead.
7. **Library first-run, loading, offline and empty states** (should, S-M). Now the screen shows a bare
   spinner for up to 50 s and the raw OkHttp message. A failed load says "Set a catalog address in
   Settings" even when one is set. An empty filter says "Nothing matches your search" when nobody
   searched. The Reload button shows nothing when games are already listed (B13, B12, B14). Map network
   errors to plain words, using `ConnectivityManager` (`ACCESS_NETWORK_STATE` is already in the
   manifest, so rule 17 is not touched).
8. **Storage page feedback** (should, M). Refresh, Delete and Uninstall selected change nothing on screen
   until the next measure. "This frees about 0 B" appears when sizes are not known (B15). Sizes are not
   measured again after the first scan (B16). Archived rows replace the Restore button with a bare
   "Failed"/"Paused" text that has no action (B17). Archiving shows a spinner with no steps, and that
   spinner disappears half-way when the app's row leaves the list (B19).
9. **VR legibility and safe targets** (should, M). Every status, progress and scan line is
   `bodySmall` (12 sp). Progress bars are Material's 4 dp. Uninstall (destructive) sits flush beside
   Archive and Open with the same outline style. Uninstall on the detail page skips QuestShelf's
   confirmation and never mentions saves (B8). Raise status text to at least 14 sp (16 sp preferred) and
   bars to 8 dp. Put a 24 dp gap and the error colour on destructive buttons. Send detail-page Uninstall
   through the same dialog as Storage, offering Archive when the helper is connected.
10. **Add the playful copy system from Part 3, with a Settings switch** (should, M). A `ui/Quips.kt`
    with lines per situation. One playful line sits *under* a plain status line. It appears only after
    the wait has lasted 2 s, rotates every 8 s, and never shows on archive, delete, permission, helper or
    error states (rules 7, 10, 11, 13).

The three bugs I am most sure of: **B1** (endless retry, never Failed), **B3** (the checksum check
after download cannot be paused and shows nothing), **B10** ("Everything is up to date" while it does
not know).

---

## Part 1: can the user always tell what is happening?

The legend for the "Seen" column: **S** start, **W** while, **OK** success, **F** failure.
"Measurable" says whether a real fraction can be shown and where the number comes from.

### Catalog, scans, storage

| What | Started by | Plausible time | Seen now | Measurable? Source | Gap and fix |
| --- | --- | --- | --- | --- | --- |
| Load catalog (first run, empty) | `AppContainer.init` `QuestShelfApp.kt:170` | 0.1 s (demo) to 50 s (20 s connect + 30 s read timeout, `QuestShelfApp.kt:92-95`) | S/W: bare `CircularProgressIndicator` (`LibraryScreen.kt:162`), no text. Settings says "Loading" with no spinner (`SettingsScreen.kt:99`). OK: the grid. F: error banner with the raw exception text *and* "The library is empty. Set a catalog address in Settings." (`:163-168`) | Busy only (a small JSON file; `contentLength` could drive a bar, but that is not worth it) | **must S**: text under the spinner, "Loading your library from <host>" plus a playful line. On failure, a dedicated `LibraryLoadFailed` block: plain reason ("Can't reach 192.168.1.20. Is the PC server running?"), a "Try again" button and "Open Settings". Map `UnknownHostException`, `ConnectException` and `SocketTimeoutException` to plain sentences in `CatalogRepository.refresh` (`:98-108`) |
| Reload catalog (games already shown) | Refresh icon `LibraryScreen.kt:129`; Save and load (`SettingsScreen.kt:82-87`); 3 h `refreshIfDue` | as above | S/W: **nothing** on Library. The error banner vanishes (`error = null`, `CatalogRepository.kt:82`) and comes back on failure, so it flickers. OK: nothing. F: the banner | Busy | **should S**: turn the refresh icon into a 24 dp spinner while `state.loading`. After success, show "Library updated, 42 titles" for 3 s (inline, not a notice). Keep the old error until the new result arrives |
| Check for updates | `UpdatesScreen.kt:74` → `UpdateCenter.checkNow` (catalog and scan) | as above plus a scan | S/W: the button reads "Checking" with a spinner. **The list shows "Everything is up to date" meanwhile if it is empty** (B10). OK: "Last checked just now" (then frozen, B11). F: banner | Busy | **must S** (B10) |
| Automatic recheck (3 h, and on return to the app) | `QuestShelfApp.kt:187-205` | as above | Nothing, except that the scan line text changes | Busy | **nice S**: run silently, but if it *finds* new updates while the app is open, post one notice: "2 updates found" |
| Load saved ledger, then scan installed apps | `InstalledApps` init `:98-102`; package broadcasts `:93-96`; Storage refresh; every job | well under 1 s up to a few s (`loadLabel` per package; unverified) | The scan line on Storage and Updates only (`Common.kt:148`): "Looking for installed apps...", "...scanning again...". Library and the detail page give no hint that statuses may be from the saved list | Count: `androidScan` loops over `packages` (`InstalledApps.kt:201`). It could report i of n, but the call itself is one blocking IPC | **nice S**: keep it busy-only. While `source != Fresh`, show a small "(checking...)" next to the status label on Library cards |
| Scan failed | same | — | The error-coloured scan line on Storage and Updates. One notice per process (known, being fixed) | — | OK once the known fix lands. Also show the line on the Library when a filter is active (`Installed`/`Updates` filters rely on it) |
| Measure storage | `StorageScreen.kt:128-132` and the refresh icon `:164-171` | up to a few s (walks every OBB folder, `StorageRepository.kt:198-199`, and one stats call per app) | First time: a 120 dp spinner with no text (`:178-181`). Later: **nothing** (the old snapshot stays and is replaced silently) | Count: apps measured over `installedApps.apps.value.size` (`StorageRepository.kt:138`) | **should S**: add `measuring: StateFlow<Boolean>` to `StorageController` (and `FakeServices`, rule 4). Spin the refresh icon. Write "Measuring..." beside the "used of" line |

### The download-install-update job (`tasks/GameTaskManager.kt`)

| Stage | Code | Plausible time | Seen now (state → text) | Measurable? Source | Gap and fix |
| --- | --- | --- | --- | --- | --- |
| Queued: fresh scan | `runPipeline` `:410` | under 1 s to a few s | `Queued` → "Waiting for another download to finish" (`Common.kt:365`) plus a disabled "Queued" button | Busy | **must S** (B4): say "Getting ready: checking what is installed" |
| Queued: waiting for the download slot | `:411` `downloadSlot.withPermit` | minutes to hours | the same text, which is true only here; it does not name the other game | Position in the queue and the name of the game holding the slot (track `slotHolder` in the manager) | **should S**: "Waiting for Echo Caverns to finish downloading (2nd in line)" |
| Queued: folder preparation, stale folder deletion | `prepareFolder` `:356-364` | instant to seconds (deleting GBs) | the same text | Busy | **should S**: "Clearing an old download of a different version" |
| Queued: free-space check | `:465-476` | instant | the same; failure → `Failed("Not enough storage: X must be free, Y is")` | — | **should S**: add a "Open Storage" action on this failure (detect it with a typed exception or a `kind` on `Failed`) |
| Checking game data in place (hashing) | `checkInPlace` `:518-543` | seconds to minutes (GB of OBB; unverified) | `Checking(done,total,CHECKING_DATA)` → a bar and "Checking the game data already on the headset · 1.2 GB of 3.7 GB" | **Yes**, bytes (already) | OK. Then the bar **resets** to `Downloading` with a different total (B20). **should M**: one job bar across phases, or show "Step 1 of 4: checking game data" so the reset is expected |
| Downloading | `downloadAll` `:478-510` | seconds to tens of minutes | bar, "1.6 GB of 4.1 GB · 38 MB/s · 1 min left" | **Yes**, bytes | Good. A stalled connection keeps the last speed and ETA frozen for up to 30 s (B22). **nice S**: after 5 s with no bytes, show "Waiting for the server..." |
| Retry after a dropped connection | `:495-506` | 1.5 s to 7.5 s per attempt, up to 5 attempts (but see B1) | `Downloading(..., speed 0)`: the same bar with the speed and ETA gone; the bar can jump back (B2). No word about retrying | Attempt number and delay (both in the loop) | **must S**: a `retry: Retry(attempt, max, untilMs)?` field on `Downloading`. Text: "Connection dropped. Trying again in 3 s (attempt 2 of 5)" |
| Checksum of each finished file | `FileDownloader.kt:78-86` | seconds to minutes for a multi-GB file (unverified) | **Nothing**: the bar sits at the file's end with a stale speed. Pause and Cancel do nothing until it finishes (B3) | **Yes**: `FileDownloader.sha256(file, onProgress)` exists (`:181`); pass a callback | **must S**: report a `Verifying(done,total)` phase. Call `ensureActive()` in the callback, as `checkInPlace` does (`:530`) |
| Checking the downloaded APK | `:419-436` | seconds for small APKs; tens of s for a 2 GB APK (reads the whole file; unverified) | `Checking(0,-1,CHECKING_APP)` → indeterminate bar, "Checking the downloaded app before installing" | Busy (the package parser gives no progress) | OK, with a playful line after 2 s. A block → `Failed` with good wording; "Try again" then repeats the same block (B23) |
| Waiting for another game's install | `:443` `installLock.withLock` | as long as another prompt is open (no timeout, accepted) | **Still `Checking(CHECKING_APP)`** with a Pause button; or `Downloading` at 100 % when no APK step (B6) | The holder's title | **must S**: a `WaitingForInstall(otherTitle)` phase: "Ready. Waiting for the install of Orbit Golf to finish" |
| Not on screen or no install permission → ReadyToInstall | `:438-442` | until the user returns | "Downloaded. Ready to install" plus Install | — | **should S**: when the app comes back to the front (`AppForeground.onEnter`) with tasks `ReadyToInstall`, show a notice: "Echo Caverns is downloaded. Install it now?" with the action on the Downloads tab. Also say *why*: "Paused before installing because QuestShelf was not on screen" |
| Fresh scan, plan again | `installAll` `:563-567` | under 1 s | the previous state (Checking or Downloading) | Busy | covered by the phase text |
| Placing new-named game data (update) | `:571-575`, `placeObbs` | instant (rename) or minutes (copy across file systems; `ObbInstaller.kt:92-101`) | `CopyingData` → indeterminate bar, "Moving game data into place", disabled "Copying game data" button, no Cancel | **Yes**: bytes in `ObbInstaller.copy` (`:127-131`, 1 MB buffer), and file i of n in `placeObbs` | **should M**: give `install` a progress callback. Text: "Moving game data into place (1 of 2) · 1.1 GB of 3.7 GB" |
| Copying the APK into the installer session | `ApkInstaller.writeSession` `:128-156` | seconds to a minute for large APKs (unverified) | **`Installing` → "Confirm the install in the system prompt"** although no prompt exists yet (B5) | **Yes**: bytes over `apks.sumOf { length }`, in the `copyTo` at `:145` | **must M**: a `PreparingInstall(done,total)` phase: "Handing the game to Android · 300 MB of 1.2 GB" |
| System install prompt | `InstallStatusReceiver` `:165-171`; `result.await()` `:104` | until the user answers | "Confirm the install in the system prompt" plus **Cancel, which deletes the download** (B7) | — (the user's turn) | **must S**: keep the text plain, with no humour. After 15 s add "Can't see it? Look behind this window, or press Show again". "Show again" would need the session's confirm intent kept; otherwise offer "Stop (keeps the download)" which sets `ReadyToInstall`. No Cancel that deletes |
| Install refused / failed | `:584-592` | — | `Failed(message)` in red (`Common.kt:374`), "Try again", "Delete download" | — | Good wording. **should S**: for `ApkVerdict.Blocked` and a system refusal, hide "Try again" (it cannot change the outcome) and show "Delete download" only (B23) |
| Prompt cancelled by the user | `:580-583` | — | `ReadyToInstall` → "Downloaded. Ready to install" | — | **nice S**: "You closed the install prompt. Nothing changed. Press Install when ready" |
| Swapping same-named game data | `:595-599` | as placing | `CopyingData` | as placing | as placing |
| Removing old game data | `removeSuperfluous` `:600` | instant | still `CopyingData` or **still `Installing`** | count | covered by the "Finishing" phase below; keep this text plain (rule 15 territory, no humour) |
| Deleting the download folder, waiting for the installed list | `:602-604`, `awaitInstalled` `:719-734` | up to 30 s | **still `Installing` ("Confirm the install...") with Cancel**, or `CopyingData` (B5) | Elapsed time over the 30 s timeout | **must S**: a `Finishing` phase: "Installed. Making sure Android lists the new version..." with no Cancel |
| Done | `:628` | — | "Installed" in green; Library card status; the Downloads badge drops; **no notice** | — | **should S**: a success notice when the game is not on screen: "Echo Caverns 2.1 is installed". For a restore: "Restored". Add a playful line (Part 3) |
| Pause | `pause` `:174-187` | instant, except during the checksum (B3) and during the APK read (`runInterruptible`, fine) | the state stays as it was until `cancelAndJoin` returns; then "Paused · 4.0 MB of 9.6 MB" | — | **should S**: set a `Pausing` flag at once so the button greys out with "Pausing..." |
| Resume | `start` | as the job | flickers through Queued, "Waiting for another download to finish" (B4) | — | covered by phases |
| Restart while downloading | `restoreFromDisk` `:232-248` | — | "Paused" for downloads the user never paused (B21) | — | **should S**: keep a `stoppedBy = AppClosed` reason. Text: "Stopped when QuestShelf closed. Resume to continue" |
| Cancel | `cancel` `:193-205` | instant to seconds | the row disappears; on failure `Failed("Could not delete...")` | — | **must** (B7) |
| Catalog changed under a task | `followCatalog` `:257-296` | — | a notice ("...started again with that version") | — | OK |

### Uninstall, storage deletes, archive, helper, system screens

| What | Started by | Time | Seen now | Measurable? | Gap and fix |
| --- | --- | --- | --- | --- | --- |
| Uninstall (detail page or Downloads) | `GameActions` `Common.kt:432-441` | until the user answers the system prompt | **no QuestShelf confirmation**; the system prompt; on success the status changes after the broadcast rescan; on failure a notice | — | **should S** (B8): the same dialog as Storage (`ConfirmDelete`, `StorageScreen.kt:625-636`) with the save warning, plus "Archive instead" when the helper is connected |
| Uninstall selected (several) | `StorageScreen.kt:333,355-361` | one prompt each | prompts one after another; nothing says "2 of 5" | Count i of n | **should S**: an inline bar on the selection card: "Uninstalling 2 of 5: Orbit Golf. Confirm in the system prompt". This needs a small state holder (`var uninstallProgress`) |
| Delete a download folder | `StorageScreen.kt:362` | instant to seconds | dialog, then **nothing** until the re-measure removes the row; failure is a notice | Busy | **should S**: keep a `deleting: Set<String>` in the screen; the row shows a spinner and "Deleting..." |
| Delete leftover data | `:363`, `StorageRepository.deleteLeftover` | instant to seconds | as above; a refusal ("the list ... could not be read yet") is a notice | Busy | as above |
| Archive | `StorageScreen.kt:381-386` → `ArchiveManager.archive` | several s; `rm -rf` of a multi-GB OBB may be longer (unverified) | the row shows a 20 dp spinner and "Archiving" (`:515-518`). **The row vanishes when the uninstall's package broadcast rescans, mid-archive** (B19). Result: a notice. **Visible only on Storage** | **Steps**: 8 known steps (`ArchiveManager.kt:195-318`) | **should M**: make `ArchiveController.busy` a `Map<String, ArchiveProgress(step, of, label)>`. Keep a placeholder row under the archived list ("Archiving Echo Caverns: checking what Android kept (step 6 of 8)") until the result. **Plain words only (rules 10, 11).** Show the same line in the activity strip (top-10 item 5) |
| Delete kept data | `:387-394` | a few s | the archived row shows "Deleting" (`:563-566`); result: a notice | 4 steps | **should S**: step text, plain. No humour (rule 10) |
| Connect the helper | Settings `Connect` (`SettingsScreen.kt:180`) | 1.5 s, then up to 120 s waiting for approval (accepted) | "Connecting...", then "Waiting for you: choose Allow..." and "Stop". **Below the fold of Settings** (render 07) | Elapsed time over 120 s | **should S**: a countdown bar ("about 1 min 40 s left to answer"). Scroll the card into view when the state changes. Plain words only |
| Quiet connect at start | `QuestShelfApp.kt:195-197` | as above | "Not connected. This is normal after a headset restart..." | — | OK |
| Helper link lost mid-archive | `AdbShellHelper.run` `:154-162` | — | the archive result notice, and the Settings line | — | OK |
| Open "Install unknown apps" / "Usage access" | `openSystemScreen` `Common.kt:201` | instant | the system screen; on return the banner or permission row updates on resume | — | **nice S**: after returning with permission granted, a short "Install permission allowed" confirmation, and if tasks are `ReadyToInstall`, the offer to install them |
| Open a game | `installedApps.launch` | instant | nothing on failure (known, being fixed) | — | — |

---

## Part 2: every screen, every state

### Navigation rail (`ui/AppRoot.kt`)

- **Badges**: Downloads counts `isActive` (busy or ReadyToInstall). **Failed is not counted**
  (`:55`), so a failure lowers the count (B9). Fix: count Failed too and draw the badge in
  `colorScheme.error` when any is Failed. Updates counts `updates.items.size`, which includes updates
  already running. That is fine, but the badge should not show before the first scan (it counts from
  the saved ledger; acceptable, as it is display).
- **No global activity indicator**: a user on Settings cannot tell that a download, a retry, an archive
  or a waiting install prompt exists. Add an `ActivityStrip` composable at the bottom of the
  `NavigationRail` (below Settings): the active job's first title, its phase text, and a slim bar. Tapping
  it opens the Downloads tab. When several jobs run: "2 jobs · Echo Caverns 40 %". (should, M)
- **Labels** are `labelMedium` (12 sp). Raise them to 14 sp. Rail items are 56 dp: fine for a pointer.

### Notice bar (`NoticeBar`, `AppRoot.kt:128-146`)

- Handles: one notice at a time, "(n more)", OK to dismiss. Good for a headset (it does not time out).
- Gaps: it sits *over* the content at the bottom and covers the Storage selection bar with "Uninstall
  selected" (`StorageScreen.kt:320-338`) and the last list row (B26). Fix: reserve the space (put the
  bar in a `Column` below the content), or add bottom padding equal to the bar's height while a notice
  is pending.
- After "Update all" or a failed scan, several notices can queue up. Add "Dismiss all" when `more > 1`
  (nice, S).
- The text is the theme's 14 sp on a light bar. Raise it to 16 sp; `widthIn(max = 760.dp)` is fine.
- Success notices (proposed in Part 1) must be visually distinct from problems: an icon or the
  secondary colour.

### Library (`ui/LibraryScreen.kt`, renders 01, 02, 08)

| State | Handled? | What it says now | What it should do |
| --- | --- | --- | --- |
| First run, loading | partly | a bare spinner (`:162`) | "Loading your library..." plus the source host, a playful line after 2 s, and a "Cancel" that is really "Use demo catalog" for a host that never answers |
| Loaded | yes | grid | — |
| Partly loaded (saved copy, load failed) | yes | an error banner with the raw message | plain message plus "Showing the copy saved {formatWhen}" plus a "Try again" action on the banner (`Banner` supports `actionLabel`) |
| Load failed, no saved copy | **wrong** | the error banner plus "The library is empty. Set a catalog address in Settings." (`:163-168`) (B13) | "Couldn't load your library from <host>" with the reason and two buttons: "Try again", "Open Settings" |
| Offline | not distinguished | raw OkHttp text | detect no network (`ConnectivityManager`, permission already declared) and say "The headset is offline. Connect to Wi-Fi and try again" |
| Empty catalog (valid, 0 games) | partly | "The library is empty. Set a catalog address in Settings." | if a URL is set: "Your catalog file lists no games (or none passed the checks)". Mention that entries can be dropped by `sanitizeCatalog` |
| Search with no results | yes | "Nothing matches your search." | add a "Clear search" button |
| Filter with no results | **wrong** | the same text although nothing was searched (`:169-171`) (B12) | "No titles are {Installed / Not installed / with updates}" plus "Clear filters" |
| Refreshing with games shown | **no feedback** (B14) | — | spinner in the refresh icon |
| Busy tasks | yes | the card label ("Downloading 39 %") | also a thin progress bar on the card's art edge, 4-6 dp, so it is visible from a distance |
| Statuses from the saved ledger | not said | "Installed" | fine as display; see the scan note in Part 1 |

Wording and consistency: the card says "Failed" with no reason; show the first 40 characters of the
reason, or "Failed. Open for details". Sort "Best match" with an empty query sorts A to Z (`:101`),
which is fine, but the label is misleading; show "Sort: Name" when the query is blank. VR: the search
field (typing) is optional, which is good. The filter chips are 32 dp tall with 48 dp touch; raise to
40 dp.

### Game detail (`ui/GameDetailScreen.kt`, render 03)

- Busy: `TaskProgress` under the buttons: good. Pause and **Cancel (deletes the download)** sit side by
  side with equal weight (B7).
- Installed: "Open" plus **Uninstall with no in-app confirmation** (B8). For an update, the facts line
  says "Installed build 10, catalog has 11"; use version names when known, as the Updates page does
  (`versionLine`).
- Archived: `archivedDetailLine` (rule 11): good.
- Failed: the full red message under the buttons: good. Rule 13 wording is kept in
  `installFailureMessage`.
- Missing: what the job will do. For an update, show the same `updateSizeLines` as the Updates row, so
  the detail page and Updates agree. For a not-installed game, show "Needs about X free; you have Y".
- The detail page for a game removed from the catalog cannot open at all (B18).
- VR: the "Back" `TextButton` is small at the top-left; make it a 48 dp tonal button. The package name
  at the bottom (`:149`) is 12 sp debug-looking text; label it "Package:".

### Updates (`ui/UpdatesScreen.kt`, renders 15, 16)

| State | Handled? | Now | Should |
| --- | --- | --- | --- |
| Not checked yet / catalog loading | **wrong** | "Everything is up to date" (B10) | "Checking for updates..." with an indeterminate bar |
| Ledger not scanned yet (`LedgerSource.None`) | **wrong** | "Everything is up to date" | "Looking at what is installed..." |
| Check failed, no catalog | **wrong** | error banner plus "Everything is up to date" | "Couldn't check for updates" with the reason and "Try again" |
| Check failed, saved copy | partly | banner plus a list from the saved copy | add "based on the library copy saved {when}" |
| Up to date | yes | "Everything is up to date" plus an explanation | add a success-moment playful line (Part 3) |
| Updates listed | yes | tall rows with 3-6 lines of 12 sp text | see below |
| Update running | yes | `TaskProgress` in the row | phase text (top-10 item 3) |
| Blocked / refused | yes | red text plus "Try again" | hide "Try again" (B23) |

Rows grow very tall (render 15: the Rhythm Forge row has 7 lines). For VR, collapse
`updateSizeLines` and `INSTALLED_ELSEWHERE_NOTE` behind a one-line summary ("Downloads 1.2 GB ·
needs 2.7 GB free") with a "Details" toggle. Keep the plan text, because it answers "will it redownload
everything?".
"Last checked 20 min ago" never ticks (B11).
`UPDATES_EXPLANATION` (`update/Updates.kt:96-99`) says "Your saves are kept." as a fact. It is not
verified on a device (`AGENTS.md` section 6). Prefer "Android keeps a game's saves when it installs an
update over it" (B24).
"Update all" only appears for more than one update: fine.

### Downloads (`ui/DownloadsScreen.kt`, render 04)

- Empty: "Nothing is downloading. Pick something from the Library." Add a "Go to Library" button (the
  tab switch needs a callback, like `onOpenHelperSetup`) and a playful empty line.
- Rows: good structure. Terms are inconsistent across states: "Cancel" (deletes) in Downloading, and
  "Delete download" (also deletes) in Paused, ReadyToInstall and Failed. Use "Delete download" and a
  confirmation everywhere (B7).
- A Done row has "Clear" as a low-emphasis `TextButton` next to "Open"/"Uninstall". Add a "Clear
  finished" action at the top when more than one row is Done.
- Order: unfinished first, then alphabetical, so rows can jump as states change. Sort by state group
  instead (running, waiting for you, failed, paused, done).
- A tap on a row whose game is no longer in the catalog does nothing (B18).
- No aggregate: add "3 downloads · 5.2 GB left · about 12 min" at the top.

### Storage (`ui/StorageScreen.kt`, renders 05, 06, 09, 10)

| State | Handled? | Now | Should |
| --- | --- | --- | --- |
| First measure | partly | a 120 dp spinner, no text (`:178-181`) | "Measuring storage..." |
| Remeasure / refresh | **no feedback** | — | the measuring flag (Part 1) |
| Before the first scan / scan failed | partly | rows from the ledger, **no sizes**, breakdown shows the package name; "frees about 0 B" (B15) | "size unknown until the scan finishes"; omit "frees about" when 0 |
| No usage access | yes | estimate banner with "Allow" | good wording |
| No apps | yes | "No sideloaded or store apps found." | while `ledger.scanning` say "Looking for installed apps..." instead |
| Downloads list | yes | folder names for folders not in the catalog (`skyline-drift`) | say "(not in your library)" next to a raw folder name |
| Leftovers | yes | the package name only | add "Last used by an app named X" when an archive record or ledger entry knows the label |
| Archived, restore running | **broken** | "Downloading 40 %" text instead of the button; "Failed"/"Paused"/"Ready to install" with **no action and no reason** (B17) | show `GameActions(game)` for the restore's task, or at least the matching button |
| Archiving | partly | spinner and "Archiving", which vanishes mid-way (B19) | step text, a placeholder row |
| Delete kept data running | yes | "Deleting" | step text, plain |

Destructive wording: the uninstall dialog says what is lost (saves on the headset; cloud saves not
affected): good. The Delete download dialog: good. The leftover dialog: good. Delete kept data: good
and plain. The archive dialog: good; it states facts and the risk (rule 10).
The dismiss button says "Keep" on delete dialogs and "Cancel" on archive. That is fine, but use the same
word across all of them ("Keep" for anything that deletes, "Cancel" otherwise) and say so in a comment.

VR: each row has Open (text), Archive (outlined) and Uninstall (outlined) packed together (render 05).
Archive and Uninstall look identical and sit 8 dp apart. Give Uninstall the error outline colour and a
24 dp gap, or move it into a row overflow ("More: Uninstall"). Checkboxes for multi-select are small;
consider a "Select" mode with a 56 dp toggle. The page is one long `LazyColumn`, so the installed list
is far down. Pin the usage card and add section jump chips ("Downloads · Leftovers · Archived ·
Installed").

### Settings (`ui/SettingsScreen.kt`, renders 07, 11-14)

- Catalog address: the only place that *needs* typing. Validate it before saving: show "That isn't an
  http(s) address" inline instead of an error after load. After "Save and load", show a spinner inline
  and the result line ("42 titles from ..."). Remember the last three addresses as chips so the user
  rarely types (nice, S; the data stays in the existing `SharedPreferences`, which is not a new data
  destination).
- "Use demo catalog" replaces the library without asking, and tasks for games not in the demo stay on
  Downloads with no way to open them (B18). A one-line confirmation is enough.
- "How installing works" says "Downloads continue while the app is in the background". That is true,
  but the install then waits for the user (`ReadyToInstall`). Add "...and the install waits until you
  come back" (B24).
- The helper card is below the fold. The state line (`helperStatusText`) is plain: good. Keep it free of
  humour.
- Add the "Playful messages" switch (Part 3).

### Dialogs

All `AlertDialog`s use default 14 sp body text. Raise it to 16 sp. The confirm button is filled and the
dismiss button is a `TextButton`. For destructive actions, colour the confirm button with
`colorScheme.error` so the pointer user sees the risk.

---

## Part 3: copy deck

### Tone rules

1. Short (at most 70 characters), light, one idea per line. The jokes are about waiting, bytes, storage,
   Wi-Fi, headsets and VR life; never about the user, their games, their skill, or their choices.
2. A playful line is always a **second line under a plain status line**. It never replaces the
   status, a number or an instruction.
3. Show a playful line only after the wait has lasted 2 s; rotate every 8 s from a shuffled bag, with
   no repeat until the bag is empty; freeze it in screenshot tests (seeded).
4. No promises: no "safe", "guaranteed", "don't worry", nothing about saves.
5. No piracy jokes, no brand names, no references to copyrighted songs or quotes.

### Where humour must never appear

- Anything about **archive, kept data or saves**: rules 10 and 11. The archive dialog, results,
  archived rows, `ArchiveText.kt` strings and "Delete kept data": plain only.
- **Refused updates and install failures**: rule 13 and rule 7. Every `TaskState.Failed`, every
  `ApkVerdict.Blocked` text and `installFailureMessage`: plain only, with no playful second line either.
- **Destructive confirmations**: uninstall, delete download, delete leftover, archive, delete kept
  data, and the proposed Cancel confirmation.
- **Permissions and safety**: the install-permission banner, usage access, `systemScreenProblem`, the
  helper card, the "Allow USB debugging?" wait, ADB advice.
- **The system install/uninstall prompt wait**: the user must act; give only the plain instruction.
- **Removing old game data** (rule 15) and the scan-failed line (rule 14).
- Notices that report a problem.

### Where it belongs

Loading, long waits, empty states, success moments (download finished, installed, updated, storage
freed by deleting a *download*), and idle hints.

### Pairing format

```
Downloading · 1.6 GB of 4.1 GB · 38 MB/s · 1 min left      <- plain status (unchanged)
Counting bytes so you don't have to.                       <- playful, muted, 14 sp, optional
```

### Lines by situation

Each block starts with the plain line it sits under.

**Loading the library** (plain: "Loading your library from {host}...")
1. Dusting off the shelves.
2. Fetching the list. The list is fetching back.
3. Asking the catalog nicely.
4. Alphabetising imaginary worlds.
5. Your PC is doing its best, probably.
6. Unrolling the game scroll.
7. Packets in transit. Very important packets.
8. Stocking the shelf, one title at a time.
9. Polishing the cover art.
10. Almost there. Shelves are heavy.

**Looking at what is installed** (plain: "Looking at what is installed...")
1. Taking a quick inventory.
2. Counting games. Carry the one.
3. Peeking at the shelf you already have.
4. Making a list, checking it once.
5. Who's installed? Roll call!
6. Matching game boxes to games.
7. Reading the labels on every jar.
8. Tallying up your virtual worlds.

**Measuring storage** (plain: "Measuring storage...")
1. Getting out the very large ruler.
2. Weighing gigabytes. They're heavier than they look.
3. Counting every byte twice for luck.
4. Checking how much room is in the closet.
5. Measuring the digital cupboard.
6. Finding out where the space went.
7. Bytes, sorted by size and attitude.
8. Doing storage maths. No calculators harmed.

**Checking for updates** (plain: "Checking for updates...")
1. Seeing what's new since last time.
2. Comparing version numbers. Thrilling stuff.
3. Asking every game if it's feeling new.
4. Checking the catalog for fresh builds.
5. Looking for shiny new numbers.
6. Hunting for patch notes in the wild.
7. Is it update o'clock? Let's find out.
8. Lining up old and new, side by side.

**Waiting for another download** (plain: "Waiting for {title} to finish downloading ({n} in line)")
1. Forming an orderly queue.
2. One download at a time keeps Wi-Fi sane.
3. Your turn is coming. Patience, pixels.
4. Holding your place in line.
5. Queueing like a polite download.
6. Next up, right after this one.
7. Waiting in the lobby.
8. Good things come to those in queues.

**Getting ready** (plain: "Getting ready: checking what is installed" / "Clearing an old download")
1. Stretching before the big download.
2. Clearing a spot on the shelf.
3. Lacing up the download boots.
4. Warming up the Wi-Fi.
5. Measuring twice, downloading once.
6. Rolling out the welcome mat.
7. Making room for something new.
8. Prepping the landing zone.

**Checking game data already on the headset** (plain: "Checking the game data already on the
headset · 1.2 GB of 3.7 GB")
1. Making sure we don't download what you already have.
2. Reading big files so your Wi-Fi doesn't have to.
3. Checksumming. It's like proofreading, for bytes.
4. Comparing fingerprints, byte by byte.
5. Skipping the download if this checks out.
6. Every byte gets a quick once-over.
7. Saving you a download, hopefully.
8. Big file, careful eyes.

**Downloading** (plain: "Downloading · {done} of {total} · {speed} · {eta}")
1. Counting bytes so you don't have to.
2. Bytes inbound. Please keep arms inside the headset.
3. Good time to drink some water.
4. Stretch your neck. The download won't mind.
5. Your Wi-Fi is doing reps.
6. Filling the shelf, one megabyte at a time.
7. Downloading at the speed of your router.
8. Assembling worlds from tiny pieces.
9. The progress bar is making progress.
10. Pixels are boarding the train.
11. A perfect moment to clean your lenses.
12. Bytes are arriving in roughly the right order.

**Slow download (speed under 1 MB/s for 10 s)** (plain: unchanged download line)
1. Your Wi-Fi is taking the scenic route.
2. Slow and steady. Mostly slow.
3. Moving closer to the router helps. Really.
4. The bytes stopped to admire the view.
5. This one's a marathon, not a sprint.
6. Still going. We believe in it.
7. The internet is thinking about it.
8. Slow lane, but still in the race.

**Connection dropped, retrying** (plain: "Connection dropped. Trying again in 3 s (attempt 2 of 5)")
1. Tripped over a cable. Getting back up.
2. Reconnecting. Picking up where we left off.
3. The Wi-Fi blinked. We noticed.
4. Brushing it off and trying again.
5. Nothing lost; resuming from the last byte.
6. Knocking on the server's door again.
7. A small hiccup. Carrying on.
8. Second wind incoming.

(Line 5 states a fact; it is true for the resume path, `FileDownloader` Range resume.)

**Verifying the download** (plain: "Checking the downloaded file · 2.1 GB of 3.7 GB")
1. Making sure every byte arrived in one piece.
2. Counting the bytes we were promised.
3. Proofreading gigabytes.
4. Checking the parcel before signing for it.
5. Every byte present and accounted for?
6. Running the fingerprint check.
7. Quality control, VR edition.
8. Almost done. Just double-checking.

**Checking the downloaded app** (plain: "Checking the downloaded app before installing")
1. Reading the label on the box.
2. Making sure this is the game you asked for.
3. Checking names and version numbers.
4. Quick look before it goes to Android.
5. Inspecting the package. Politely.
6. Peeking at the app's ID card.
7. One last look before installing.
8. Comparing notes with what's installed.

**Handing the game to Android** (plain: "Handing the game to Android · 300 MB of 1.2 GB")
1. Passing the game to Android, carefully.
2. Packing it up for the installer.
3. Android is unpacking the boxes.
4. Carrying the game to the front door.
5. Handing over. Firm handshake.
6. Loading the delivery truck.
7. Sliding it across the counter.
8. Almost at the install prompt.

**Waiting for another game's install** (plain: "Ready. Waiting for the install of {other} to finish")
1. One install at a time. Android insists.
2. Your game is next in the install line.
3. Patiently waiting its turn.
4. Ready and waiting in the wings.
5. Queued for its moment on stage.
6. Next install up. Stand by.
7. Taking turns, like civilised software.
8. Holding the door for the next one.

**Moving game data into place** (plain: "Moving game data into place (1 of 2) · 1.1 GB of 3.7 GB")
1. Carrying the big boxes upstairs.
2. Moving furniture into the new place.
3. Heavy lifting in progress.
4. Putting game data where the game expects it.
5. Unpacking the extra-large suitcases.
6. Arranging the levels on the shelf.
7. Shuffling gigabytes into their seats.
8. This is the heavy part. Hang on.

**Finishing up** (plain: "Installed. Making sure Android lists the new version...")
1. Tidying up the boxes.
2. Waiting for Android to update its list.
3. Putting the packaging in the recycling.
4. Final touches.
5. Making it official.
6. Sweeping up the download folder.
7. Waiting for the paperwork to clear.
8. Nearly there. Promise.

### Empty states

- Downloads empty (plain: "Nothing is downloading.") with "Pick something from the Library." and
  playful lines: "The download lane is wide open." / "Quiet in here. Suspiciously quiet." / "Your
  Wi-Fi is on a break."
- Updates, up to date (plain: "Everything is up to date.") with: "Your shelf is fresh out of the oven."
  / "Nothing new. Go play something." / "All caught up. Rare and beautiful."
- Library, no search match (plain: "Nothing matches "{query}".") with: "Even the search is
  surprised." / "Try fewer letters, or different ones."
- Library, filter empty (plain: "No titles are installed yet." etc.) with: "A blank shelf, full of
  potential."
- Storage, no leftovers or downloads (shown as a small "All tidy" line where the sections would be):
  "No crumbs left behind." / "Spotless. The headset thanks you."
- Updates, no ledger yet: plain only ("Looking at what is installed...").

### Success moments (notice or row text, plain first)

- Download done, waiting for install: "{title} is downloaded." Then "Ready when you are."
- Installed: "{title} is installed." Then "Have fun in there." / "Mind the furniture." / "Clear your
  play area and enjoy."
- Updated: "{title} is updated to {version}." Then "Fresh build, same you." / "New version, who
  dis." / "Patched and ready."
- Deleted a download (only this delete): "Freed {size}." Then "More room on the shelf." / "Ahh, space."
- **Not** for archive, delete kept data, uninstall or leftover deletes (plain only).

### Idle hints (Library, under the search bar, once per session, after 30 s idle; nice)

- "Tip: the Updates tab shows what each update will download."
- "Tip: Pause keeps what's downloaded; you can resume later."
- "Tip: Storage shows which games take the most room."
- "Tip: take a break every half hour. Your eyes will thank you."

### Implementation notes

- New file `ui/Quips.kt`: `enum class QuipSituation`, `val quips: Map<QuipSituation, List<String>>`,
  and `@Composable fun rememberQuip(situation, key, startedAt): String?`. It returns null before 2 s,
  or when the setting is off.
- Each phase from top-10 item 3 maps to one `QuipSituation`; failure, archive, permission and helper
  states map to none.
- Add a unit test that every line is at most 70 characters and that no line contains "safe",
  "guarantee", "save" (as in save data), "uninstall" or "delete".

### Should the playful lines be switchable off? Yes.

Add "Playful messages" (default **on**) to Settings. Store it in the existing `Settings`
`SharedPreferences` and expose it on `SettingsStore` (and `FakeServices`, rule 4). People in long
sessions, people who stream or record, and anyone who finds rotating text distracting in a headset
should be able to turn it off. The plain lines carry all the information, so nothing is lost.
Screenshot tests should render with it on and a fixed seed.

---

## Part 4: remaining bugs

Not repeated here: the known issues listed in the brief.

**B1. A download whose connection fails before any byte retries forever and never fails.**
`tasks/GameTaskManager.kt:484-506`. `startedAt = -1` and `reached = 0` are reset each attempt. When
`downloader.download` throws before its first progress callback (connection refused, DNS failure,
timeout on connect, any 5xx or 408/429 answer, which `FileDownloader.fetch` throws at `:133` before
reporting progress), `if (reached > startedAt) failures = 0` (`:499`) is `0 > -1`, which is true. So
`failures` is reset and then incremented to 1 on every attempt; `failures > MAX_RETRIES` is never
reached and the delay stays at 1.5 s.
The user sees: the task stays "Downloading" forever, with no speed and no ETA, retrying every 1.5 s
with the PC server off or Wi-Fi down; it never offers "Try again", and the wake and Wi-Fi locks are held
(`DownloadService`). The fix is to reset only when bytes were actually received:
`if (startedAt >= 0 && reached > startedAt) failures = 0`. Add a test with a server that refuses the
connection. **Sure** (follows from the code).

**B2. The progress bar jumps back on each failed attempt.** `GameTaskManager.kt:485, 504`. When an
attempt fails before progress, `reached` is 0, so `setState(Downloading(finishedBytes + 0, ...))`. For a
single-file game at 3.9 of 4.1 GB, the bar drops to 0 % until the next attempt reports `have` again. Use
the last known `done` (keep it outside the loop, or use `FileDownloader.bytesOnDisk(dest)`).
**Sure.**

**B3. The checksum after each download is invisible and cannot be paused or cancelled.**
`download/FileDownloader.kt:78-86`. `sha256(part)` (`:81`) uses the overload with no callback, so it
neither reports progress nor checks cancellation; only `ensureActive()` before it (`:80`). With a
multi-GB OBB, the UI sits at the end of that file with the last speed sample. Pause and Cancel call
`cancelAndJoin` (`GameTaskManager.kt:179, 196`), which waits for the whole hash; the button appears to do
nothing. Pass a callback that calls `ensureActive()` and reports a "Verifying" phase. **Sure** about
behaviour; the duration needs a device.

**B4. "Waiting for another download to finish" is shown when nothing else is downloading.**
`ui/Common.kt:365`. `Queued` covers the fresh scan (`GameTaskManager.kt:410`), the slot wait (`:411`),
`prepareFolder` including deleting a stale folder (`:452`, `:356-364`) and the free-space check
(`:465-476`). Every Resume and every press of Install on a ready task shows it too. **Sure.**

**B5. "Confirm the install in the system prompt" is shown when there is no prompt, and its Cancel can
cut off a finished install.** `GameTaskManager.kt:577` sets `Installing` before
`ApkInstaller.install`, which first copies every APK into the session (`install/ApkInstaller.kt:95,
128-156`). The state stays `Installing` after success through `removeSuperfluous`, the folder
delete and `awaitInstalled` (up to 30 s, `:600-604`) whenever no game data is placed after the APK,
which covers every APK-only game. `GameActions` shows Cancel in `Installing` (`Common.kt:415-418`).
Pressing it during `awaitInstalled` cancels the job before `saveInstallRecord` (`:606`) and `Done`.
`cancel` then removes the task. The user sees the task vanish as if cancelled, but the game is
installed, and the install record keeps the old `versionCode`. **Sure** about the text; **likely**
about the consequence.

**B6. While waiting for another game's install, a task says it is checking the app.**
`GameTaskManager.kt:421, 443`. After the verdict, the state stays
`Checking(0,-1,CHECKING_APP)` while `installLock.withLock` waits, which can be indefinitely while
another prompt is open. When no APK step is needed, it shows `Downloading` at 100 % instead. Both show
Pause. `DownloadService` also stays running, with the wake lock, because `Checking` counts as
downloading (`:136-138`). **Sure.**

**B7. "Cancel" deletes downloaded files without confirmation.** `ui/Common.kt:396, 400, 417`
call `tasks.cancel`, which deletes the whole folder (`GameTaskManager.kt:193-205`). It sits beside
Pause, with the same size, in VR. Paused, ReadyToInstall and Failed call the same action "Delete
download". `AGENTS.md` section 5 says `StorageScreen.kt:341-387` makes "Every delete ... ask for
confirmation first"; these deletes are outside it. Fix: label it "Delete download", confirm with the
size, and offer "Pause instead". **Sure.**

**B8. Uninstall from the detail page and Downloads has no QuestShelf confirmation and does not say
saves go.** `ui/Common.kt:432-441`. Storage's dialog says saves are deleted
(`StorageScreen.kt:631-634`); this path goes straight to the system prompt, which on Quest does not
mention saves (unverified wording). **Sure** about the code.

**B9. A failed job lowers the Downloads badge and produces no notice.** `ui/AppRoot.kt:55` counts
`isActive`, which excludes `Failed` (`GameTaskManager.kt:84-88`). `setState(Failed)` (`:168, :431,
:590`) posts nothing. From another tab the failure reads as completion. **Sure.**

**B10. Updates says "Everything is up to date" when it does not know.** `ui/UpdatesScreen.kt:94-109`
shows it whenever `state.items` is empty. `UpdateCenter.state` starts as `UpdatesState()`
(`update/UpdateCenter.kt:47`) and is empty while the catalog loads, after a failed load with no saved
copy, and while the ledger is `None` (first launch before the scan). The empty state does not check
`state.checking`, `state.error` or the ledger source. **Sure.**

**B11. "Last checked ..." and "Installed apps scanned ..." do not advance.** `ui/UpdatesScreen.kt:52`
(`now = remember(state)`) and `ui/Common.kt:151` (`remember(ledger)`). With no state change, "just
now" can stay on screen for 3 hours. Fix: a `produceState` ticker every 30 s. **Sure**, low impact.

**B12. "Nothing matches your search." when nobody searched.** `ui/LibraryScreen.kt:169-171`. A status
or genre chip that empties the grid shows this text with an empty query. **Sure.**

**B13. A failed first load says to set a catalog address even when one is set.**
`ui/LibraryScreen.kt:163-168` together with `CatalogRepository.kt:101-108` (catalog null when there is no
cache). **Sure.**

**B14. Library reload shows nothing; the error banner disappears during the reload.**
`ui/LibraryScreen.kt:129, 162` (the spinner only when there are no games); `CatalogRepository.kt:82`
clears `error` at the start. **Sure.**

**B15. "This frees about 0 B" when sizes are unknown.** `StorageRepository.measure` sizes only
`installedApps.apps.value` (`storage/StorageRepository.kt:138`), which is empty unless the latest scan
of this run succeeded. The screen lists the ledger (`ui/StorageScreen.kt:111-113`). So with a saved or
failed-scan ledger, `sizes[...]` is null, which becomes 0, giving "This frees about 0 B." in the
uninstall dialog (`:306, :632`) and "frees about 0 B" on the selection bar (`:148, :327`). **Sure.**

**B16. Storage is not measured again after the first scan if the list did not change.**
`ui/StorageScreen.kt:111, 128`. `apps` is `remember(ledger.entries)`, and the `LaunchedEffect(apps,
tasks.size)` restarts only when the entries change by `equals`. If Storage is opened before the first
scan publishes, `measure()` runs with empty `apps` (sizes missing, "Games and apps 0 B"). When the scan
then publishes the same entries (`mergeScan` copies with the same values), nothing measures again
until the user presses refresh or leaves and returns. Fix: have `StorageRepository` collect
`installedApps.versions` and measure on change. **Likely**; it depends on scan timing on a device.

**B17. Archived rows hide Restore behind a label with no action.** `ui/StorageScreen.kt:253, 569-573`.
`restoreLabel = shortTaskLabel(state)` replaces the Restore button for every non-null state. For
`Failed` the row says "Failed" with no reason and no retry; for `Paused` there is no Resume; for
`ReadyToInstall` there is no Install. The user must find the task on Downloads. Use `GameActions` or
`TaskProgress` here. **Sure.**

**B18. Tapping a task whose game is no longer in the catalog does nothing, and the overlay opens
later by surprise.** `ui/AppRoot.kt:57, 99-101, 106`. `detailId` is set, but `detail` is looked up in
the current catalog. After "Use demo catalog" or a catalog that dropped the game, Downloads rows stay
(`restore` only walks current games, `GameTaskManager.kt:218-229`), so the tap does nothing. `detailId`
stays set; if a later catalog lists the game, the detail page pops up on its own. The fix is to look
the game up in tasks too (`tasks[id]?.game`) or clear `detailId` when not found. **Sure.**

**B19. The archive progress indicator vanishes mid-archive; an archived row briefly says
"Deleting".** The `pm uninstall -k` step sends a package-removed broadcast. `InstalledApps` rescans
(`install/InstalledApps.kt:93-96`), the row and its "Archiving" spinner (`ui/StorageScreen.kt:515-518`)
disappear, and steps 6-8 (`archive/ArchiveManager.kt:258-305`, including `rm -rf` of the OBB) run with
nothing on screen until the notice. When the record becomes finished (`:279-282, :304`) while
`whileBusy` still holds the package (`:413-420`), the new archived row renders with `busy = true`,
which shows "Deleting" (`StorageScreen.kt:563-566`). **Likely** for the first part (it depends on the
broadcast being sent for `-k`); **sure**, but only for a moment, for the second.

**B20. Progress totals change between phases.** `stateFromDisk` counts `plan.download + plan.toCheck`
(`GameTaskManager.kt:393-395`). After hashing, `downloadAll` drops matched files (`:461-463`). So a task paused at
"0.2 GB of 4.1 GB" can resume with a total of 0.4 GB, and the percentage leaps. The `Checking` bar at
100 % also resets to a `Downloading` bar that starts from 0. **Sure**, low impact.

**B21. After a restart, interrupted downloads say "Paused".** `restoreFromDisk`
(`GameTaskManager.kt:232-248`) builds them through `stateFromDisk` → `Paused` (`:400`). The user never
paused them. Wording only. **Sure.**

**B22. Speed and ETA freeze during a stall.** `SpeedMeter.sample` runs only inside the progress
callback (`GameTaskManager.kt:490, 737-757`). With no bytes arriving, the last speed and "1 min left"
stay until the 30 s read timeout (`QuestShelfApp.kt:94`). **Sure**, low impact.

**B23. "Try again" on a blocked or refused install repeats the same outcome.** For
`ApkVerdict.Blocked` (`GameTaskManager.kt:430-433`) and a system refusal (`:584-592`), `GameActions`
offers "Try again" (`Common.kt:420-423`). The files are complete, so the job re-reads the same APK and
gets the same block (render 15, Rhythm Forge). Add a `retryable` flag to `TaskState.Failed`. **Sure.**

**B24. Text states unverified behaviour as fact.** `update/Updates.kt:97` says "Your saves are kept."
(unverified per `AGENTS.md` section 6). `ui/SettingsScreen.kt:130-132` says "Downloads continue while
the app is in the background", but the install does not (`GameTaskManager.kt:438-442`). **Sure**
about the text; the owner decides the wording.

**B25. Possible tension with rule 13.** `update/ApkCheck.kt:101-102` and
`tasks/InstallMessages.kt:54-55` end with "The only way to install this file would be to remove the
installed game first, which deletes its saves." It is phrased as a fact, which rule 13 allows, but it
names uninstalling as *the way*. Flag it for the owner; do not change it without asking.
**Interpretive.**

**B26. The notice bar covers the Storage selection bar.** `ui/AppRoot.kt:111, 133-134` draws the
snackbar over the content at the bottom. `StorageScreen.kt:320-338` puts "Uninstall selected" at the
bottom. With a notice pending, the button is partly hidden. **Likely** (from layout; check a render with
both).

**B27. Overlapping scans clear "scanning" early.** `install/InstalledApps.kt:137, 150`. Each scan sets
`scanning = true`; the first to publish sets it false while another scan still runs. The scan line
says "scanned just now" during a scan. **Sure**, cosmetic.

---

## What could not be judged without a device

- How long reading a large APK (`AndroidPackageFacts.readApk`), hashing multi-GB OBBs, and copying an
  APK into the installer session take on a Quest 3. These decide whether those phases need bars
  (I recommend bars anyway).
- Whether moving a download from `Android/data/dev.questshelf/files/downloads` into `Android/obb` is a
  rename or a full copy (FUSE on Android 11+). If it is a copy, "Moving game data into place" is a
  minutes-long indeterminate wait.
- Whether the system prompt appears when the APK copy finished after the user looked away. Background
  activity starts from `InstallStatusReceiver` can be dropped silently, which would leave `Installing`
  forever with only a destructive Cancel. Also what `abandonSession` does to a prompt that is already
  open.
- Whether `USER_ACTION_NOT_REQUIRED` skips the prompt for updates of apps QuestShelf installed. If it
  does, "Confirm the install in the system prompt" is wrong for those updates.
- Whether `pm uninstall -k` sends the package-removed broadcast (B19), and how long `rm -rf` of a large
  OBB folder takes.
- Readability of 12 sp text, and the 4 dp bars, in the Quest panel at normal distance, and pointer
  accuracy on adjacent 40 dp buttons. The renders are 1.5x density, so they look sharper than in a
  headset.
- Where the snackbar sits relative to the Quest's panel edge, and whether the "Allow USB debugging?"
  prompt can appear behind the QuestShelf panel.
- The Quest system uninstall prompt's wording (whether it mentions data).
