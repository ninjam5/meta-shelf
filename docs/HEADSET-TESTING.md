# Headset testing checklist

**Nothing in this checklist has been done yet.** QuestShelf has never been run on a Meta Quest or an
emulator. Everything it is known to do, it is known to do only on a PC (it compiles, and its unit tests
and screenshot tests pass against fakes). Every step below is a claim that still has to be checked on
the real device.

How to use it: go in order. Part A covers the app's older, unverified parts; Part B covers archive
mode and depends on Part A step 1; Part C covers the installed-apps ledger and the updater and depends
on Part A steps 1 to 3 (an installed game to update); Part D covers the user interface that tells you
what is happening (task phases, bars, the activity indicator, playful lines) and can be done alongside A
and C. For each step, write down what actually happened, especially when it differs from "Expect".
"Code" names what depends on the step, so a failure points to where to look. Tests that talk to a fake
ADB server on the PC (`DadbLinkOpenerTest`) do not count as having done any of Part B.

Use a **throwaway game or app** for archive steps, one whose saves you could lose. Archive mode has not
been tried on any headset software version. Keep a PC with `adb` connected for the steps that need it.

Paths are relative to `app/src/main/java/dev/questshelf/`.

## Part A: the app itself

### A1. Install and first start
- **Do:** from the PC, `adb install -r app\build\outputs\apk\debug\app-debug.apk` (build it first with
  `scripts\verify.ps1`). Open QuestShelf from the headset's library of apps.
- **Expect:** a 2D panel about 1280 by 800 dp; the Library shows the welcome card (see D1) and the 5 demo
  titles (Fossify apps from F-Droid).
- **Code:** `app/src/main/AndroidManifest.xml` (`<layout>`), `data/CatalogRepository.kt` (`AssetCatalogSource`,
  `:66`), `ui/LibraryScreen.kt`. Also note whether the demo downloads still exist on f-droid.org (the
  catalog names fixed file versions).

### A2. "Install unknown apps"
- **Do:** open Settings; press Allow on "Install unknown apps"; allow QuestShelf in the system screen;
  come back.
- **Expect:** the permission row says Allowed and the "Allow QuestShelf to install apps" banner
  disappears from Library, Updates, Downloads and detail pages.
- **Code:** `install/ApkInstaller.kt:95-99` (`canInstall`, `permissionIntent`), `ui/Common.kt:269`
  (`rememberCanInstall`), `ui/Common.kt:204-244` (`openSystemScreen`), `ui/SettingsScreen.kt:122-128`.

### A2b. What the system screens really do when opened from the app
- **Do:** note, for each of these buttons, exactly what happens on the headset: Settings, "Install unknown
  apps" Allow; Settings, "Usage access" Allow; the Storage page's "Sizes are estimates" Allow; and the
  "Open setting" button on the install-permission banner (Library, Updates, Downloads, detail); also the
  "Allow installing" button on the welcome card.
- **Expect:** the matching system screen opens (nobody has seen this on a Quest). If a screen does not exist,
  is refused or fails to start for any other reason, a message appears at the bottom of QuestShelf saying
  so and naming an `adb` command instead. Write down which buttons did which, and whether the screen that
  opened was usable in the headset's panel and let you allow QuestShelf.
- **Code:** `openSystemScreen` and `systemScreenProblem` in `ui/Common.kt:213-244` (every failure except a
  cancellation becomes the notice); the intents are `ACTION_MANAGE_UNKNOWN_APP_SOURCES`
  (`install/ApkInstaller.kt:99`) and `ACTION_USAGE_ACCESS_SETTINGS` (`storage/StorageRepository.kt:111`).

### A2c. The `adb` alternative for "Install unknown apps"
- **Do:** with the permission not yet allowed, on the PC run
  `adb shell appops set dev.questshelf REQUEST_INSTALL_PACKAGES allow`, then return to QuestShelf.
- **Expect:** the permission row says Allowed and the banner disappears (or it does not: the command may do
  nothing on this headset). Then try A3. Write down whether the install prompt appears and the install works.
- **Code:** `install/ApkInstaller.kt:95` (`canRequestPackageInstalls`), `ui/Common.kt:213-217` (this command
  is what the app tells the user when the screen cannot be opened). Nobody has run it.

### A3. Download and install an APK (the system prompt flow)
- **Do:** with QuestShelf in front, open "Fossify File Manager" and press Download.
- **Expect:** the task goes through "Getting ready", a progress bar with size, speed and time left
  (a "Downloading" notification may be hidden: the app never asks for the notification permission), then
  "Handing the game to Android" with a bar, then the system's install confirmation over QuestShelf and
  the text "Confirm the install in the system prompt"; after you confirm, "Finishing" and then
  "Installed"; the buttons become Open and Uninstall.
- **Code:** `tasks/GameTaskManager.kt:534-588,798-865`, `install/ApkInstaller.kt:103-148` (session) and
  `:195-215` (`InstallStatusReceiver` starting the confirmation), `download/DownloadService.kt`.
- **Why it matters:** the confirmation being launched from a broadcast receiver is the riskiest unverified
  part of the install flow. If the prompt never appears, the task will show "Could not open the system
  confirmation". Note whether it appears after the APK is handed over (see D2).

### A4. Install prompt declined, and install while away
- **Do (a):** start another download and press Cancel/deny in the system prompt.
- **Expect (a):** the task shows "You closed the install prompt. Nothing changed." with Install; pressing
  Install asks again.
- **Do (b):** start a download, press Home to leave QuestShelf, wait for the download to finish, then come back.
- **Expect (b):** the download keeps going while away; when it finishes the task says "Downloaded. Ready
  to install" (with the reason: QuestShelf was not on screen) and waits (no prompt can be shown from the
  background); on coming back a notice says it finished while QuestShelf was away, with an Open Downloads
  button; pressing Install installs it.
- **Code:** `tasks/GameTaskManager.kt:583-587,840-843,1146-1161`, `QuestShelfApp.kt:52` (`AppForeground`),
  `download/DownloadService.kt` (foreground service, wake and Wi-Fi locks).

### A5. Resume after the app is killed
- **Do:** start a larger download, force-stop QuestShelf from the system app settings halfway, reopen it.
- **Expect:** the task is back as "Stopped when QuestShelf closed" with the bytes already downloaded and
  "Press Resume"; Resume continues from there (not from zero).
- **Code:** `tasks/GameTaskManager.kt:261-296` (`restore`, `restoreFromDisk`), `download/FileDownloader.kt:82-87`
  (Range request).

### A6. Game data (OBB) placement
- **Do:** with a catalog of your own that has a game with an OBB file (a game you own), download and
  install it. Then check on the PC: `adb shell ls -l /sdcard/Android/obb/<package>`.
- **Expect:** the OBB file is in that folder with the right size, no `.tmp` file left; the task shows
  "Moving game data into place" with a bar, then Installed; the game starts. If the folder cannot be
  written, the task fails with "Could not create the game data folder ... Allow QuestShelf under Install
  unknown apps".
- **Code:** `install/ObbInstaller.kt:79-137`. Unverified assumption: "Install unknown apps" alone is enough
  to write into `Android/obb` on this headset, and the final atomic rename works there. Note whether the
  move from the download folder is a rename (instant) or a full copy (minutes, with a moving bar).

### A7. Uninstall and the Storage page
- **Do:** open Storage. Check the used/free bar. Uninstall an app from its row (system prompt), and one
  from its game page. Delete a downloaded-files row, and a "Leftover game data" row if one exists.
- **Expect:** the bar shows real totals; each delete asks first (the uninstall dialog also from the game
  page, with "Archive instead" if the helper is connected); a refused or failed uninstall shows a message
  at the bottom (OK to dismiss); lists and bar update afterwards.
- **Code:** `storage/StorageRepository.kt`, `ui/StorageScreen.kt:483-567`, `ui/Common.kt:472-492`, `Notices.kt`.

### A8. Exact sizes (usage access)
- **Do:** press Allow on "Usage access" in Settings, or run `adb shell appops set dev.questshelf GET_USAGE_STATS allow`.
- **Expect:** the Storage banner "Sizes are estimates" disappears; app sizes lose the word "about" and
  show "Saves and data". If the system's usage-access screen does not exist on the headset, Allow does
  nothing visible except the notice; the adb command is then the way.
- **Code:** `storage/StorageRepository.kt:100-111`, `ui/SettingsScreen.kt:130-135`,
  `ui/Common.kt:218-221` (the notice text if the system screen is missing).

## Part B: archive mode

Every step here is unverified. The Android facts the code relies on are marked **assumption**.

### B1. Helper card before any setup
- **Do:** Settings, scroll to "Archive helper (advanced)".
- **Expect:** the setup text and "Not connected." with a Connect button.
- **Code:** `ui/SettingsScreen.kt:189-253`, `privileged/PrivilegedShell.kt:7`.

### B2. Connect before `adb tcpip` was run
- **Do:** press Connect.
- **Expect:** "Not connected." followed by "The headset is not listening for the helper. Plug it into a PC
  and run adb tcpip 5555 ..."; the button is Connect again.
- **Code:** `privileged/AdbShellHelper.kt:179-181,195-206` (a refused connection), `privileged/DadbLinkOpener.kt`.

### B3. First connection and the approval prompt
- **Do:** plug the headset into the PC, run `adb tcpip 5555`, press Connect.
- **Expect:** "Connecting..." then "Waiting for you: choose Allow in the 'Allow USB debugging?' prompt" with a
  bar that runs down ("About 1 min 40 s left to answer the prompt in the headset"); the card scrolls into
  view; the headset shows that prompt (it may appear in the headset view, not in the QuestShelf panel);
  tick Always allow and choose Allow; then "Connected. Archive is available on the Storage page." in green.
- **Code:** `privileged/AdbShellHelper.kt:64-136`, `privileged/DadbLinkOpener.kt:22-35`,
  `privileged/AdbKeyStore.kt`, `ui/SettingsScreen.kt:198-200,255-284`. **Assumption:** the headset's adbd
  accepts a connection to `127.0.0.1:5555` from an app on the headset itself, and shows the prompt for
  QuestShelf's key. The connection counts as Connected only if `id` reports uid 2000 (shell). Note whether
  the bar's countdown matches the real time the headset waits (the code assumes 120 s).

### B4. Denied or ignored prompt
- **Do:** press Disconnect, then Connect, and deny the prompt (or wait without answering).
- **Expect:** denied: "The headset did not allow the connection ... choose Allow ... Always allow ticked".
  Ignored: "... was not answered in time ..." after up to about 2 minutes (the read timeout is 120 s).
- **Code:** `privileged/AdbShellHelper.kt:182-187,195-206`, `privileged/DadbLinkOpener.kt:19`.

### B5. App restart reconnects quietly
- **Do:** with the helper connected earlier and Always allow ticked, force-stop QuestShelf and reopen it
  (do not restart the headset).
- **Expect:** a little later Settings shows Connected without any prompt.
- **Code:** `QuestShelfApp.kt:193-197` (quiet connect when a key file exists), `privileged/AdbKeyStore.kt:21`.

### B6. Headset restart
- **Do:** restart the headset, open QuestShelf.
- **Expect:** the quiet try at start-up fails and Settings shows the **calm** line, in the normal text colour,
  not red: "Not connected. This is normal after a headset restart. To archive games, plug the headset into a PC,
  run adb tcpip 5555 again, then press Connect." No error message appears anywhere else. After `adb tcpip 5555`
  and Connect it connects without the prompt (key remembered). Then restart the headset again and, **before**
  `adb tcpip`, press Connect yourself: this time the line should be the red "The headset is not listening ..."
  failure (a user-pressed Connect that fails is a real failure).
- **Code:** `QuestShelfApp.kt:193-197` (`connectQuietly`), `privileged/AdbShellHelper.kt:72,213-216`
  (`NotConnectedAtStart`, `START_NOT_LISTENING`), `ui/SettingsScreen.kt:229-237,287-296` (colour and text).

### B7. Archive a throwaway game
- **Prepare:** a game with saves in `Android/data/<package>` (check `adb shell ls /sdcard/Android/data/<package>`)
  and an OBB folder. Helper connected.
- **Do:** Storage, press Archive on it, read the dialog, confirm.
- **Expect:** while it runs, the row shows "Archiving <name>: ... (step N of 8)" with a bar, and the rail's
  activity indicator says "Archiving" with "Step N of 8"; a notice "<name> is archived. Its saves are kept
  on the headset." with the freed size; the app leaves "Installed games and apps"; a row under "Archived,
  saves kept" shows date, size and its icon. On the PC: `adb shell pm list packages -u <package>` still lists
  it; `/sdcard/Android/data/<package>` still exists; `/sdcard/Android/obb/<package>` is gone. See D8 for the
  placeholder row.
- **Code:** `archive/ArchiveManager.kt:221-349`, `privileged/ShellCommand.kt`, `archive/ArchiveStore.kt`,
  `ui/StorageScreen.kt:327-360`. **Assumptions:** `pm uninstall -k --user <id> <package>` run as the
  shell user succeeds and prints `Success`; `pm list packages -u` lists a kept package.

### B8. What Android says about an archived package
- **Do:** after B7, check Library and Storage; on the PC run `adb shell pm list packages <package>` (without
  `-u`) and `adb shell id` for your user.
- **Expect:** the package is **not** in the plain list (QuestShelf treats "not found" as "not installed"),
  Library shows the title as archived (not installed), and the user id used by the code (the app's uid
  divided by 100000, normally 0) matches the user you archived for.
- **Code:** `install/InstalledApps.kt:153-187,219-236`, `archive/AndroidAppFacts.kt:25-32`, `QuestShelfApp.kt:135`
  (`userId`). **Assumptions** the whole feature depends on.

### B9. Restore
- **Do:** Library or Storage, press Restore on the archived title; confirm the system install prompt.
- **Expect:** a normal download and install (the download is repeated), and while it runs the archived row
  shows its progress and Pause/Delete buttons; the install succeeds over the kept data; open the game: the
  saves are back and the game can write new saves; the archived row disappears within moments (record
  removed); the done notice (if you were elsewhere) says "installed again" with no joke.
- **Code:** `ui/Common.kt:445`, `ui/StorageScreen.kt:872-890`, `tasks/GameTaskManager.kt`,
  `archive/ArchiveManager.kt:191-205` (`forgetReinstalled`). **Assumption:** Android re-attaches kept data
  when the same package is installed again with the same signer and the same or newer version.

### B10. Catalog has an older version
- **Do:** with a catalog listing the archived package at a lower version code than the archived build, look
  at the Library card, the detail page and the Storage row.
- **Expect:** no Restore button; the text "Your library has build N, older than the archived build M ...".
- **Code:** `ui/Common.kt:142-153`, `archive/ArchiveText.kt:112-122`.

### B11. Sideloaded app, not in any catalog
- **Do:** archive an app that is not in your catalog (sideloaded). Then reinstall it another way
  (`adb install`).
- **Expect:** while archived, its row says it is not in your library and cannot be reinstalled by
  QuestShelf; after the other install, the archived row disappears.
- **Code:** `archive/ArchiveText.kt:84-93`, `archive/ArchiveManager.kt:191-205`.

### B12. Delete kept data (both endings)
- **Do:** on an archived row press Delete kept data, confirm. Do it for two different archived apps if you
  can.
- **Expect:** the row shows "Deleting the kept data of <name>: ... (step N of 4)" and then either "The kept
  data of <name> is deleted." and the row goes; or "The files of <name> on shared storage are deleted, but
  Android still holds some of its data ..." and the row stays with a note. Then reinstall the app: its saves
  should be gone (fresh start). Report which ending happened and whether saves were really gone.
- **Code:** `archive/ArchiveManager.kt:380-433`, `archive/ArchiveText.kt:20-32`. **Assumption:** a full
  `pm uninstall` clears Android's kept data.

### B13. Force-stop during an archive
- **Do:** archive a large game and, while "Archiving" shows, force-stop QuestShelf from system settings.
  Reopen it.
- **Expect:** the archive record is settled at start: if the app is still installed, no archived row; if it
  is gone, a row in the separate group "Removed, saves not confirmed" with the note "QuestShelf could not
  confirm that its saves were kept."
- **Code:** `archive/ArchiveManager.kt:163-190` (`start`, reconcile), `:354-375` (`settle`).

### B14. A game with internal saves only
- **Do:** archive a game that has no `Android/data/<package>` folder, then restore it.
- **Expect:** no "Android/data folder" warning on its row; after restore its saves are back.
- **Code:** `archive/ArchiveText.kt:20-32`, `archive/ArchiveManager.kt:233-270,288-316`.

### B15. A very large game
- **Do:** archive a game with a multi-gigabyte OBB folder.
- **Expect:** it finishes; the OBB removal fits inside the 120 s command limit. If not, the result says the
  archive "stopped part way", and the record is settled by what Android reports. Note how long step 7 takes.
- **Code:** `privileged/DadbLinkOpener.kt:19` (`socketTimeoutMs`), `archive/ArchiveManager.kt:317-327,344-350`.

### B16. Archive without the helper
- **Do:** press Disconnect on the helper card, then Archive on any app.
- **Expect:** a dialog "Archiving needs the archive helper" with a button to Settings; nothing is changed.
  The same for Delete kept data.
- **Code:** `ui/StorageScreen.kt:601-614,926-929`, `archive/ArchiveManager.kt:231`.

## Part C: the installed-apps ledger and the updater

Every step here is unverified. You need a catalog of your own (served from a PC) with at least one game
you own that is installed on the headset, and a second build of it with a higher `versionCode`. Give the
newer entry `sha256` for its game-data files where you can: it is what makes skipping reliable. The
Updates tab is `ui/UpdatesScreen.kt`; the job is `tasks/GameTaskManager.kt`.

### C1. First launch creates the ledger
- **Do:** with the app freshly installed (or its data cleared in system settings), open it and look at the
  Storage page and the Updates page.
- **Expect:** a line "Looking for installed apps..." (the Updates page says "Looking at what is installed..."
  and never "Everything is up to date" yet) and then "Installed apps scanned just now" on both pages; the
  Storage page lists your sideloaded apps (not system apps, not QuestShelf).
- **Code:** `install/InstalledApps.kt:91-109,141-187`, `install/InstalledLedger.kt:154-173` (`scanStatus`),
  `ui/Common.kt:169` (`InstalledScanLine`), `ui/ScreenText.kt:104`. **Assumption:** `getInstalledPackages(0)`
  returns every installed package on the headset (`QUERY_ALL_PACKAGES` is declared) and the system flag
  separates user apps.

### C2. A restart shows the saved list, then the scan
- **Do:** install or remove an app with `adb` while QuestShelf is closed. Force-stop QuestShelf, open it.
- **Expect:** the Storage list appears at once from the saved ledger with "Installed apps: the saved list
  from ..., scanning again..."; a moment later the line says "scanned just now" and the list matches
  reality (the app you changed appears or disappears). While the list is the saved one, Uninstall and
  Archive say "QuestShelf is still checking which apps are installed" instead of acting.
- **Code:** `install/InstalledApps.kt:104-132` (saved list first, then scan), `install/InstalledLedger.kt:95-103,197-229`
  (`listNotCheckedProblem`, `InstalledLedgerStore`), `ui/Common.kt:262`.

### C3. Rescans: refresh button, package changes, every few hours
- **Do:** (a) press the Refresh button on the Storage page; (b) with QuestShelf open, install and uninstall
  an app by `adb`; (c) leave the panel open (screen visible) for more than 3 hours, then check the scan
  line; (d) leave QuestShelf in the background for more than 3 hours, then bring it back to the front.
- **Expect:** (a) the button turns into a spinner, the line changes to "scanning again..." then a new time;
  (b) the list updates by itself within seconds; (c) the line shows a time within the last 3 hours (a check
  about every 10 minutes notices it is due); (d) a scan starts when the panel comes back. Nothing scans
  while the app is in the background.
- **Code:** `ui/StorageScreen.kt:220-233`, `install/InstalledApps.kt:93-101`, `QuestShelfApp.kt:52-64,187-211`
  (`AppForeground.onEnter`, the 10-minute tick, `refreshIfDue`), `install/InstalledLedger.kt:176-183`.

### C4. Check for updates and the list
- **Do:** with a catalog that lists a higher `versionCode` than the installed one, open the Updates tab and
  press "Check for updates".
- **Expect:** the rail badge shows the number of updates; each row shows "Installed 1.0 (build 10) ->
  New 1.1 (build 11)", a one-line summary ("Downloads ... · skips ... · needs ... free") and a Details
  toggle with what it downloads (the app, always in full), what it skips, what it would remove; "Last
  checked just now" (it moves on by itself); the explanation text at the top. A game with `versionCode` 0
  in the catalog never shows up. While checking: "Checking for updates..." and a disabled button.
- **Code:** `update/UpdateCenter.kt:45-87`, `update/Updates.kt:13-114`, `ui/UpdatesScreen.kt:51-229`,
  `ui/AppRoot.kt:142-161`.

### C5. An app-only update keeps saves
- **Do:** note a save in a game (and write a distinctive one), close the game, press Update on the Updates
  tab, confirm the system prompt.
- **Expect:** "Getting ready", "Downloading" (the APK), "Checking the downloaded app before installing",
  "Handing the game to Android", the system prompt, then "Finishing" and "Updated to <version>" once the new
  version shows; Open starts the new version and the save is there. Record whether the prompt appears every
  time or is skipped for updates QuestShelf installed itself (if it is skipped, the "Confirm" text is shown
  only briefly or not at all).
- **Code:** `tasks/GameTaskManager.kt:534-588,798-908`, `install/ApkInstaller.kt:150-190`
  (`USER_ACTION_NOT_REQUIRED`, `:157`). **Assumption:** installing over the installed package through
  `PackageInstaller` keeps app data and `Android/data`.

### C6. Unchanged game data is skipped
- **Do:** update a game whose OBB file has the same name and size (and `sha256`) in the new entry. Before
  and after, run `adb shell ls -l /sdcard/Android/obb/<package>`.
- **Expect:** only the APK is downloaded (the progress total is the APK size); the OBB file is untouched
  (same modified time). With a `sha256`, the first update shows "Checking the game data already on the
  headset" with progress while the file is read once (note how long it takes per gigabyte); a later update
  of the same file does not hash it again (the result is remembered). Without a `sha256`, name and size
  decide and no hashing happens.
- **Code:** `update/UpdatePlanner.kt:97-146`, `tasks/GameTaskManager.kt:647-786` (`downloadAll`,
  `checkInPlace`), `update/InstallRecordStore.kt`.

### C7. Renamed game data: placed first, old removed last
- **Do:** update a game whose new entry replaces `main.10.<package>.obb` with `main.11.<package>.obb`.
  While the system prompt is showing, run `adb shell ls -l /sdcard/Android/obb/<package>`; after `Done`, run
  it again. Then repeat once and **decline** the prompt.
- **Expect:** at the prompt both files are there; after `Done` only the new one. After declining, both are
  still there, the task says "You closed the install prompt. Nothing changed.", and the installed (old)
  game still starts.
- **Code:** `tasks/GameTaskManager.kt:798-865,868-908,959-967` (`installAll`, `finish`, `removeSuperfluous`),
  `update/UpdatePlanner.kt:148-163`, `install/ObbInstaller.kt:54-59` (`deleteFile`).

### C8. A wrong file is blocked before the prompt
- **Do:** (a) put an APK of the same package signed with a **different key** in the catalog with a higher
  `versionCode` and press Update; (b) an APK that really is an **older build** than the installed one but
  listed with a higher `versionCode`; (c) an APK of a **different app** under this entry.
- **Expect:** each ends as Failed after "Checking the downloaded app before installing", with the matching
  text (different publisher / older version / "the library entry ... is wrong"), no system prompt, and the
  installed game and its saves untouched. None of the texts tells you to uninstall. The row shows "Check
  again" (not "Try again") and "Update all" leaves it out with a notice.
- **Code:** `update/ApkCheck.kt:58-102`, `install/AndroidPackageFacts.kt:26-40,57-70`,
  `tasks/GameTaskManager.kt:563-581`, `update/Updates.kt:37-53`. **Assumptions:** `getPackageArchiveInfo`
  with `GET_SIGNING_CERTIFICATES` verifies and reads the signer of a downloaded file on this headset.

### C9. How long reading a large APK takes
- **Do:** update a game with a multi-gigabyte APK and watch the "Checking the downloaded app before
  installing" step (it has a moving busy bar, not a measured one).
- **Expect:** it finishes; write down how long. Reading and verifying the whole file may take a while on a
  big APK, and Pause during it must stop it. Do the same for the "Handing the game to Android" step: its bar
  should move with the copied bytes.
- **Code:** `install/AndroidPackageFacts.kt:26-40`, `tasks/GameTaskManager.kt:566-572` (`runInterruptible`),
  `install/ApkInstaller.kt:150-190`.

### C10. A game installed by another app
- **Do:** open the Updates tab with a game that was installed with `adb install` or by another app.
- **Expect:** its row carries the note "Installed by another app or from a PC ..."; its update works only
  with the same publisher key (C8 case a is the failure you would see).
- **Code:** `update/UpdateCenter.kt:77`, `update/Updates.kt:117-119`, `install/AndroidPackageFacts.kt:57-68`.
  **Assumption:** `getInstallSourceInfo` names the installer (or none) as the code expects.

### C11. A download from an older version is discarded
- **Do:** start downloading a game, press Pause, then change its version or files in your catalog and
  reload it (Library refresh or Updates "Check for updates").
- **Expect:** a message that your library lists a different version, the earlier download is deleted, and
  Storage no longer lists its folder; downloading again starts clean. A restart with a leftover folder
  from before the update feature existed also deletes it with a message.
- **Code:** `tasks/GameTaskManager.kt:261-351,432-455`, `update/DownloadFolderRecord.kt:66-67`.

### C12. If Android itself refuses
- **Do:** if any update ends with a failure text that came from the system after the prompt, copy it.
- **Expect:** it says what Android refused (older version, different publisher) and that nothing changed;
  it never tells you to uninstall.
- **Code:** `install/ApkInstaller.kt:68-80`, `tasks/InstallMessages.kt:30-75`.

### C13. An abandoned update removes only the new game data it placed
- **Do:** update a game whose new entry adds a new-named game-data file (for example
  `main.11.<package>.obb`; the old `main.10` stays in the entry's removal list). Press Update, wait for the
  system prompt, **decline** it, then press Delete download and confirm. On the PC, before and after, run
  `adb shell ls -l /sdcard/Android/obb/<package>`. Also put one unrelated file of your own into that folder
  (`adb push` any small file) before you start.
- **Expect:** after declining, both the old and the new file are there. After Delete download, the new
  `main.11` file is gone (the update never went in, a scan of this run showed the old version), the old
  `main.10`, the file you pushed and the game itself are untouched, and the installed game starts. Repeat,
  but this time after declining switch off Wi-Fi/restart QuestShelf: at the next start the leftover is swept
  (no task, no folder) only after a scan has worked. Also check the case where the update **did** go in
  (accept the prompt, then delete the download folder from Storage): nothing is deleted.
- **Code:** `update/PendingGameData.kt:78-125` (`resolveAbandoned`), `tasks/GameTaskManager.kt:214-247,995-1057`
  (`cancel`, `abandonUpdate`, `cleanUpPending`, `sweepPending`), `install/ObbInstaller.kt:54-59`.
  **Assumption:** a file written into `Android/obb` keeps its size and modified time as recorded (the code
  deletes only a file exactly as placed); `lastModified` on that file system is stable.

### C14. Cancelling during the system prompt, and Stop install
- **Do:** start an update or install; when "Confirm the install in the system prompt" shows, press **Stop
  install** instead of answering. Then again, and this time answer the prompt after pressing Stop. Also try
  pressing Stop while the text is still "Handing the game to Android", and while a second game waits
  ("Ready. Waiting for the install of ... to finish").
- **Expect:** the button greys with "Stopping..." at once; the system prompt closes (this is unverified:
  note whether it does), the task becomes "Install stopped. The download is kept." with Install, nothing
  was installed, the download folder is still there. Answering the prompt anyway must not leave a task
  that says Stopped for a game that is installed (the next scan should show it installed; note what the
  task says). Stop while waiting for another install leaves it ready to install without having touched the
  other game.
- **Code:** `tasks/GameTaskManager.kt:178-206` (`pause`), `tasks/TaskState.kt:158-167`
  (`canStop`, `stopsBeforeInstall`), `install/ApkInstaller.kt:103-148` (what `abandonSession` does to an
  open prompt is **unknown**).

### C15. Open on a VR game
- **Do:** press Open on an installed game and on an installed ordinary app, from its game page, the Storage
  row and the Updates row. Try one that has no launcher entry (a game that only starts from the headset's
  own library, if you have one).
- **Expect:** the app starts. If Android has no way to start it, a notice says "Could not open <name>:
  Android gave QuestShelf no way to start it. Try opening it from the headset's app library." and nothing
  else happens. Write down which games started and which gave the notice.
- **Code:** `install/InstalledApps.kt:212-215` (`launch`), `ui/Common.kt:247-256` (`openApp`, `openProblem`).
  **Assumption:** `getLaunchIntentForPackage` finds the start screen of VR games.

### C16. Resuming a download against your own server
- **Do:** serve a large file from your own server (a PC web server that sends an `ETag` or
  `Last-Modified`; note which). Start the download, press Pause halfway, check on the PC that the part file
  and `.<name>.validator` exist (`adb shell ls -la /sdcard/Android/data/dev.questshelf/files/downloads/<folder>`),
  then Resume. Then repeat but **replace the file on the server** with different content of the same size
  before pressing Resume. Then repeat with a server that sends neither header and a catalog entry without
  `size` and `sha256`.
- **Expect:** the plain resume continues from the saved byte count and the finished file matches its
  checksum. After the file was replaced, the download starts over from zero and the result is the new file
  (or, with a `sha256`, fails with the checksum message if the catalog still lists the old one). With no
  validator and nothing to verify by, the part is dropped and the download starts again.
- **Code:** `download/FileDownloader.kt:75-88,141-149,176-235` (`If-Range`, `saveValidator`, `fetch`).
  **Assumption:** the server honours `If-Range` and sends a stable strong `ETag` or `Last-Modified`.

## Part D: the interface that says what is happening

Every step here is unverified, and most can only be judged on the headset. The pictures in
`docs/screenshots/` are 1.5x density renders on a PC; they look sharper than the panel at arm's length.

### D1. First run and the welcome card
- **Do:** with QuestShelf's data cleared, open it.
- **Expect:** the Library shows the "Welcome to QuestShelf" card (what it is, that it shows a demo library
  until you set an address, the one permission it needs; "Allow installing", "Open Settings", "Got it"). While
  the catalog loads: "Loading your library from the built-in demo catalog..." with a spinner and, after
  2 seconds, a playful line (if the switch is on). "Got it" removes the card for good (also after a restart).
- **Code:** `ui/LibraryScreen.kt:170-175,215-225,302-347`, `ui/ScreenText.kt:44-56`, `data/Settings.kt:34-41`.

### D2. Does the system prompt appear after the APK is handed over, and does Stop install close it?
- **Do:** as C14, but look at the order of texts and at the headset view too.
- **Expect:** "Handing the game to Android" (bar) -> "Confirm the install in the system prompt". The
  prompt is visible in the panel or the headset view. After 15 s without an answer the text adds "Can't see
  it? Look behind this window. Or press Stop install". Note whether the prompt ever appears **behind** the
  QuestShelf panel, and whether Stop install closes it or leaves it open.
- **Code:** `ui/TaskText.kt:199-218` (`HandingOver`, `Installing`, `PROMPT_HINT_AFTER_MS`),
  `install/ApkInstaller.kt:195-215`, `tasks/GameTaskManager.kt:825-838`.

### D3. Legibility at arm's length
- **Do:** read the Library, Downloads, Updates and Storage pages at normal distance with the headset on.
- **Expect:** the 14 sp secondary text (status details, scan lines, "Details") and the **italic playful
  lines** are readable without leaning in; the progress bars (8 dp) are visible from across the room; the
  red failure text and the red Downloads badge stand out. Write down anything you had to squint at.
- **Code:** `ui/Common.kt:98-106` (type sizes), `ui/Controls.kt:54` (`BarHeight`), `ui/Quips.kt:334-344`.

### D4. Do the rail, the activity indicator and the targets fit and hit well?
- **Do:** start a download, switch to Settings; look at the rail; try pressing every button on a row of
  Storage (Open, Archive, Uninstall) and the filter chips on the Library with the controller pointer.
- **Expect:** the 128 dp rail shows the tab labels and the activity indicator (headline, game title, a few
  words, a bar) without clipping; pressing it opens Downloads; the 48 dp buttons are easy to hit; the 40 dp
  chips and the 24 dp gap before the red Uninstall button prevent mistakes. Note any misses.
- **Code:** `ui/AppRoot.kt:73,213-276`, `ui/Controls.kt:54-60`, `ui/StorageScreen.kt:759-824`.

### D5. Do the bars really move on multi-gigabyte files, and does Pause answer quickly?
- **Do:** update or install a game with a multi-gigabyte APK and OBB with a `sha256`. Watch "Checking the
  downloaded file" (Verifying), "Checking the game data already on the headset", "Handing the game to
  Android" and "Moving game data into place". Press Pause during Verifying.
- **Expect:** each bar moves smoothly (not in jumps at the end); Pause during Verifying shows "Pausing..."
  and stops within a second or two, leaving the file; the activity indicator shows the same fraction.
  Note any step whose bar stays still (the bar is only as good as the byte count reaching it).
- **Code:** `download/FileDownloader.kt:105-124`, `tasks/GameTaskManager.kt:709-712,761-786,825-833,915-956`,
  `install/ApkInstaller.kt:103-123,150-190`, `install/ObbInstaller.kt:79-137`, `ui/TaskText.kt:151-156`.

### D6. The stall threshold and the retry countdown on real Wi-Fi
- **Do:** start a download and switch the PC server or the Wi-Fi off for 10 seconds, then on; later for a
  minute, then on.
- **Expect:** after 5 seconds with no data: "Waiting for the server" (no stale speed); when the connection
  breaks: "Connection dropped. Trying again in 3 s (retry 1 of 5)" with a counting-down number and the bar
  staying where it was; when the server returns the download carries on from there. After five retries
  with no byte it fails with a message (it must not retry for ever). Note whether 5 s is too eager or too
  slow on your Wi-Fi.
- **Code:** `tasks/GameTaskManager.kt:691-745,751-755` (`STALL_AFTER_MS` `:1203`), `ui/TaskText.kt:120-150`.

### D7. The notice bar and the waiting-downloads notice
- **Do:** make several notices appear (finish a download while on another tab; fail an uninstall; press
  Update all with a blocked update); look at where the bar sits at the bottom edge of the panel.
- **Expect:** the notice bar sits under the page and is fully inside the panel, readable, not hidden by the
  headset's panel edge; problems, information and good news look different; with several waiting, "N more"
  and "Dismiss all". A download that finished while you were away produces "<game> finished downloading
  while QuestShelf was not on screen. Press Install when you are ready." with an Open Downloads button.
  A job that ends on another tab produces "<game> is installed." (with a playful line if switched on) or
  "<game> did not finish: ...".
- **Code:** `ui/AppRoot.kt:105-125,285-325`, `tasks/GameTaskManager.kt:1146-1161`, `ui/TaskText.kt:340-360`.

### D8. Does the app drop out of the list mid-archive, and does the placeholder row appear?
- **Do:** archive a game (B7) and watch the Storage page from the start of the archive.
- **Expect:** if Android sends its package-removed broadcast during step 5, the app's row leaves the list
  and a placeholder row "Archiving <name>: ... (step N of 8)" with a bar stays until the result notice;
  the activity indicator shows the step on every page. If the row never leaves the list, the same text
  shows on the app's own row. Note which happened.
- **Code:** `ui/StorageScreen.kt:188-190,327-329,424-430,812-816`, `archive/ArchiveManager.kt:148-151`,
  `archive/ArchiveText.kt:133-154`. **Assumption:** `pm uninstall -k` sends the package-removed broadcast
  (unknown); the audit could not judge it.

### D9. The playful lines and the switch
- **Do:** with "Playful messages" on (Settings, Display), watch a long download, the empty Downloads page,
  a search with no result, and finish an install while on another tab; then turn the switch off.
- **Expect:** a light italic second line appears under the plain status only after about 2 seconds and
  changes every 8 seconds, never twice in a row; it never appears on a failure, an archive, a delete or
  uninstall dialog, a permission banner, the helper card, the system-prompt wait, or a problem notice.
  With the switch off none appears anywhere and nothing else changes.
- **Code:** `ui/Quips.kt:274-330`, `ui/SettingsScreen.kt:139-157`, `data/Settings.kt:24-32`,
  `ui/AppRoot.kt:127`.

### D10. Things the audit could not judge without a headset
Write down what you see for each; they decide whether the corresponding text or bar needs changing.
- How long reading a large APK, hashing multi-gigabyte game data and copying an APK into the installer
  session take on a Quest 3 (whether the busy bars are acceptable) - see C9, D5.
- Whether moving a download from `Android/data/dev.questshelf/files/downloads` into `Android/obb` is a rename
  or a full copy (if a copy, "Moving game data into place" is a long wait with a moving bar) - see A6.
- Whether the system prompt appears if the APK copy finished after you looked away, and what abandoning the
  session does to a prompt that is already open - see C14, D2.
- Whether `USER_ACTION_NOT_REQUIRED` skips the prompt for updates of apps QuestShelf installed, which would
  make "Confirm the install in the system prompt" briefly wrong - see C5.
- Whether `pm uninstall -k` sends the package-removed broadcast, and how long `rm -rf` of a large OBB folder
  takes - see B15, D8.
- Readability of 14 sp text and 8 dp bars in the panel, and pointer accuracy on adjacent 48 dp buttons -
  see D3, D4.
- Where the notice bar sits relative to the Quest's panel edge, and whether the "Allow USB debugging?"
  prompt can appear behind the QuestShelf panel - see D7, B3.
- What the Quest system uninstall prompt says (whether it mentions data) - see A7.
