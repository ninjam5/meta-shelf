# Headset testing checklist

**Nothing in this checklist has been done yet.** QuestShelf has never been run on a Meta Quest or an
emulator. Everything it is known to do, it is known to do only on a PC (it compiles, and its unit tests
and screenshot tests pass against fakes). Every step below is a claim that still has to be checked on
the real device.

How to use it: go in order. Part A covers the app's older, unverified parts; Part B covers archive
mode and depends on Part A step 1. For each step, write down what actually happened, especially when
it differs from "Expect". "Code" names what depends on the step, so a failure points to where to look.
Tests that talk to a fake ADB server on the PC (`DadbLinkOpenerTest`) do not count as having done any
of Part B.

Use a **throwaway game or app** for archive steps, one whose saves you could lose. Archive mode has not
been tried on any headset software version. Keep a PC with `adb` connected for the steps that need it.

Paths are relative to `app/src/main/java/dev/questshelf/`.

## Part A: the app itself

### A1. Install and first start
- **Do:** from the PC, `adb install -r app\build\outputs\apk\debug\app-debug.apk` (build it first with
  `scripts\verify.ps1`). Open QuestShelf from the headset's library of apps.
- **Expect:** a 2D panel about 1280 by 800 dp; the Library shows the 5 demo titles (Fossify apps from
  F-Droid).
- **Code:** `app/src/main/AndroidManifest.xml` (`<layout>`), `data/CatalogRepository.kt` (`AssetCatalogSource`),
  `ui/LibraryScreen.kt`. Also note whether the demo downloads still exist on f-droid.org (the catalog
  names fixed file versions).

### A2. "Install unknown apps"
- **Do:** open Settings; press Allow on "Install unknown apps"; allow QuestShelf in the system screen;
  come back.
- **Expect:** the permission row says Allowed and the "Allow QuestShelf to install apps" banner
  disappears from Library, Downloads and detail pages.
- **Code:** `install/ApkInstaller.kt:44-49` (`canInstall`, `permissionIntent`), `ui/Common.kt:186`
  (`rememberCanInstall`), `ui/Common.kt:145-182` (`openSystemScreen`), `ui/SettingsScreen.kt:113`.

### A2b. What the system screens really do when opened from the app
- **Do:** note, for each of these buttons, exactly what happens on the headset: Settings, "Install unknown
  apps" Allow; Settings, "Usage access" Allow; the Storage page's "Sizes are estimates" Allow; and the
  "Open setting" button on the install-permission banner (Library, Downloads, detail).
- **Expect:** the matching system screen opens (nobody has seen this on a Quest). If a screen does not exist
  or is refused, a message appears at the bottom of QuestShelf saying so and naming an `adb` command instead.
  Write down which of the four buttons did which, and whether the screen that opened was usable in the
  headset's panel and let you allow QuestShelf.
- **Code:** `openSystemScreen` and `systemScreenProblem` in `ui/Common.kt:154-182`; the intents are
  `ACTION_MANAGE_UNKNOWN_APP_SOURCES` (`install/ApkInstaller.kt:47`) and `ACTION_USAGE_ACCESS_SETTINGS`
  (`storage/StorageRepository.kt:93`). Only a missing screen or a refusal (`ActivityNotFoundException`,
  `SecurityException`) is turned into a message; any other failure would not be.

### A2c. The `adb` alternative for "Install unknown apps"
- **Do:** with the permission not yet allowed, on the PC run
  `adb shell appops set dev.questshelf REQUEST_INSTALL_PACKAGES allow`, then return to QuestShelf.
- **Expect:** the permission row says Allowed and the banner disappears (or it does not: the command may do
  nothing on this headset). Then try A3. Write down whether the install prompt appears and the install works.
- **Code:** `install/ApkInstaller.kt:44` (`canRequestPackageInstalls`), `ui/Common.kt:154-158` (this command
  is what the app tells the user when the screen cannot be opened). Nobody has run it.

### A3. Download and install an APK (the system prompt flow)
- **Do:** with QuestShelf in front, open "Fossify File Manager" and press Download.
- **Expect:** `Queued`, then a progress bar with size, speed and time left; a "Downloading" notification
  (may be hidden: the app never asks for the notification permission); then the system's install
  confirmation appears over QuestShelf; after you confirm, the task shows Installed and the button becomes
  Open and Uninstall.
- **Code:** `tasks/GameTaskManager.kt:231-336`, `install/ApkInstaller.kt:52-119` (session) and `:123-150`
  (`InstallStatusReceiver` starting the confirmation), `download/DownloadService.kt`.
- **Why it matters:** the confirmation being launched from a broadcast receiver is the riskiest unverified
  part of the install flow. If the prompt never appears, the task will show "Could not open the system
  confirmation".

### A4. Install prompt declined, and install while away
- **Do (a):** start another download and press Cancel/deny in the system prompt.
- **Expect (a):** the task returns to "Ready to install" (not Failed); pressing Install asks again.
- **Do (b):** start a download, press Home to leave QuestShelf, wait for the download to finish, then come back.
- **Expect (b):** the download keeps going while away; when it finishes the task says "Downloaded. Ready
  to install" and waits (no prompt can be shown from the background); pressing Install installs it.
- **Code:** `tasks/GameTaskManager.kt:241-246,309-312`, `QuestShelfApp.kt:42` (`AppForeground`),
  `download/DownloadService.kt` (foreground service, wake and Wi-Fi locks).

### A5. Resume after the app is killed
- **Do:** start a larger download, force-stop QuestShelf from the system app settings halfway, reopen it.
- **Expect:** the task is back as Paused with the bytes already downloaded; Resume continues from there
  (not from zero).
- **Code:** `tasks/GameTaskManager.kt:173-187` (`restore`), `download/FileDownloader.kt:44-60` (Range request).

### A6. Game data (OBB) placement
- **Do:** with a catalog of your own that has a game with an OBB file (a game you own), download and
  install it. Then check on the PC: `adb shell ls -l /sdcard/Android/obb/<package>`.
- **Expect:** the OBB file is in that folder with the right size, no `.tmp` file left; the task passes
  through "Copying game data" to Installed; the game starts. If the folder cannot be written, the task
  fails with "Could not create the game data folder ... Allow QuestShelf under Install unknown apps".
- **Code:** `install/ObbInstaller.kt:46-84`. Unverified assumption: "Install unknown apps" alone is enough
  to write into `Android/obb` on this headset, and the final atomic rename works there.

### A7. Uninstall and the Storage page
- **Do:** open Storage. Check the used/free bar. Uninstall an app from its row (system prompt). Delete
  a downloaded-files row, and a "Leftover game data" row if one exists.
- **Expect:** the bar shows real totals; each delete asks first; a refused or failed uninstall shows a
  message at the bottom (OK to dismiss); lists and bar update afterwards.
- **Code:** `storage/StorageRepository.kt`, `ui/StorageScreen.kt:330-361`, `Notices.kt`.

### A8. Exact sizes (usage access)
- **Do:** press Allow on "Usage access" in Settings, or run `adb shell appops set dev.questshelf GET_USAGE_STATS allow`.
- **Expect:** the Storage banner "Sizes are estimates" disappears; app sizes lose the word "about" and
  show "Saves and data". If the system's usage-access screen does not exist on the headset, Allow does
  nothing visible; the adb command is then the way.
- **Code:** `storage/StorageRepository.kt:83-94,173-195`, `ui/SettingsScreen.kt:120`,
  `ui/Common.kt:159-162` (the notice text if the system screen is missing).

## Part B: archive mode

Every step here is unverified. The Android facts the code relies on are marked **assumption**.

### B1. Helper card before any setup
- **Do:** Settings, scroll to "Archive helper (advanced)".
- **Expect:** the setup text and "Not connected." with a Connect button.
- **Code:** `ui/SettingsScreen.kt:141-200`, `privileged/PrivilegedShell.kt:7`.

### B2. Connect before `adb tcpip` was run
- **Do:** press Connect.
- **Expect:** "Not connected." followed by "The headset is not listening for the helper. Plug it into a PC
  and run adb tcpip 5555 ..."; the button is Connect again.
- **Code:** `privileged/AdbShellHelper.kt:179-181,195-206` (a refused connection), `privileged/DadbLinkOpener.kt`.

### B3. First connection and the approval prompt
- **Do:** plug the headset into the PC, run `adb tcpip 5555`, press Connect.
- **Expect:** "Connecting..." then "Waiting for you: choose Allow in the 'Allow USB debugging?' prompt"; the
  headset shows that prompt (it may appear in the headset view, not in the QuestShelf panel); tick Always
  allow and choose Allow; then "Connected. Archive is available on the Storage page." in green.
- **Code:** `privileged/AdbShellHelper.kt:64-136`, `privileged/DadbLinkOpener.kt:22-35`,
  `privileged/AdbKeyStore.kt`. **Assumption:** the headset's adbd accepts a connection to `127.0.0.1:5555`
  from an app on the headset itself, and shows the prompt for QuestShelf's key. The connection counts as
  Connected only if `id` reports uid 2000 (shell).

### B4. Denied or ignored prompt
- **Do:** press Disconnect, then Connect, and deny the prompt (or wait without answering).
- **Expect:** denied: "The headset did not allow the connection ... choose Allow ... Always allow ticked".
  Ignored: "... was not answered in time ..." after up to about 2 minutes (the read timeout is 120 s).
- **Code:** `privileged/AdbShellHelper.kt:182-187,195-206`, `privileged/DadbLinkOpener.kt:19`.

### B5. App restart reconnects quietly
- **Do:** with the helper connected earlier and Always allow ticked, force-stop QuestShelf and reopen it
  (do not restart the headset).
- **Expect:** a little later Settings shows Connected without any prompt.
- **Code:** `QuestShelfApp.kt:139-143` (quiet connect when a key file exists), `privileged/AdbKeyStore.kt:21`.

### B6. Headset restart
- **Do:** restart the headset, open QuestShelf.
- **Expect:** the quiet try at start-up fails and Settings shows the **calm** line, in the normal text colour,
  not red: "Not connected. This is normal after a headset restart. To archive games, plug the headset into a PC,
  run adb tcpip 5555 again, then press Connect." No error message appears anywhere else. After `adb tcpip 5555`
  and Connect it connects without the prompt (key remembered). Then restart the headset again and, **before**
  `adb tcpip`, press Connect yourself: this time the line should be the red "The headset is not listening ..."
  failure (a user-pressed Connect that fails is a real failure).
- **Code:** `QuestShelfApp.kt:139-143` (`connectQuietly`), `privileged/AdbShellHelper.kt:72,213-216`
  (`NotConnectedAtStart`, `START_NOT_LISTENING`), `ui/SettingsScreen.kt:171-175,194` (colour and text).

### B7. Archive a throwaway game
- **Prepare:** a game with saves in `Android/data/<package>` (check `adb shell ls /sdcard/Android/data/<package>`)
  and an OBB folder. Helper connected.
- **Do:** Storage, press Archive on it, read the dialog, confirm.
- **Expect:** a notice "<name> is archived. Its saves are kept on the headset." with the freed size; the app
  leaves "Installed games and apps"; a row under "Archived, saves kept" shows date, size and its icon. On the PC:
  `adb shell pm list packages -u <package>` still lists it; `/sdcard/Android/data/<package>` still exists;
  `/sdcard/Android/obb/<package>` is gone.
- **Code:** `archive/ArchiveManager.kt:195-318`, `privileged/ShellCommand.kt`, `archive/ArchiveStore.kt`,
  `ui/StorageScreen.kt:226-256,363-388`. **Assumptions:** `pm uninstall -k --user <id> <package>` run as the
  shell user succeeds and prints `Success`; `pm list packages -u` lists a kept package.

### B8. What Android says about an archived package
- **Do:** after B7, check Library and Storage; on the PC run `adb shell pm list packages <package>` (without
  `-u`) and `adb shell id` for your user.
- **Expect:** the package is **not** in the plain list (QuestShelf treats "not found" as "not installed"),
  Library shows the title as archived (not installed), and the user id used by the code (the app's uid
  divided by 100000, normally 0) matches the user you archived for.
- **Code:** `install/InstalledApps.kt:54-73`, `archive/AndroidAppFacts.kt:25-32`, `QuestShelfApp.kt:111`
  (`userId`). **Assumptions** the whole feature depends on.

### B9. Restore
- **Do:** Library or Storage, press Restore on the archived title; confirm the system install prompt.
- **Expect:** a normal download and install (the download is repeated); the install succeeds over the kept
  data; open the game: the saves are back and the game can write new saves; the archived row disappears
  within moments (record removed).
- **Code:** `ui/Common.kt:397`, `tasks/GameTaskManager.kt`, `archive/ArchiveManager.kt:167-177`
  (`forgetReinstalled`). **Assumption:** Android re-attaches kept data when the same package is installed
  again with the same signer and the same or newer version.

### B10. Catalog has an older version
- **Do:** with a catalog listing the archived package at a lower version code than the archived build, look
  at the Library card, the detail page and the Storage row.
- **Expect:** no Restore button; the text "Your library has build N, older than the archived build M ...".
- **Code:** `ui/Common.kt:116-127`, `archive/ArchiveText.kt:112-122`.

### B11. Sideloaded app, not in any catalog
- **Do:** archive an app that is not in your catalog (sideloaded). Then reinstall it another way
  (`adb install`).
- **Expect:** while archived, its row says it is not in your library and cannot be reinstalled by
  QuestShelf; after the other install, the archived row disappears.
- **Code:** `archive/ArchiveText.kt:84-90,125`, `archive/ArchiveManager.kt:167-177`.

### B12. Delete kept data (both endings)
- **Do:** on an archived row press Delete kept data, confirm. Do it for two different archived apps if you
  can.
- **Expect:** either "The kept data of <name> is deleted." and the row goes; or "The files of <name> on shared
  storage are deleted, but Android still holds some of its data ..." and the row stays with a note. Then
  reinstall the app: its saves should be gone (fresh start). Report which ending happened and whether saves
  were really gone.
- **Code:** `archive/ArchiveManager.kt:347-398`, `archive/ArchiveText.kt:21-24`. **Assumption:** a full
  `pm uninstall` clears Android's kept data.

### B13. Force-stop during an archive
- **Do:** archive a large game and, while "Archiving" shows, force-stop QuestShelf from system settings.
  Reopen it.
- **Expect:** the archive record is settled at start: if the app is still installed, no archived row; if it
  is gone, a row in the separate group "Removed, saves not confirmed" with the note "QuestShelf could not
  confirm that its saves were kept."
- **Code:** `archive/ArchiveManager.kt:139-164` (`start`, `reconcile`), `:321-336` (`settle`).

### B14. A game with internal saves only
- **Do:** archive a game that has no `Android/data/<package>` folder, then restore it.
- **Expect:** no "Android/data folder" warning on its row; after restore its saves are back.
- **Code:** `archive/ArchiveText.kt:20-32`, `archive/ArchiveManager.kt:223-241,261-263`.

### B15. A very large game
- **Do:** archive a game with a multi-gigabyte OBB folder.
- **Expect:** it finishes; the OBB removal fits inside the 120 s command limit. If not, the result says the
  archive "stopped part way", and the record is settled by what Android reports.
- **Code:** `privileged/DadbLinkOpener.kt:19` (`socketTimeoutMs`), `archive/ArchiveManager.kt:286-294,310-317`.

### B16. Archive without the helper
- **Do:** press Disconnect on the helper card, then Archive on any app.
- **Expect:** a dialog "Archiving needs the archive helper" with a button to Settings; nothing is changed.
  The same for Delete kept data.
- **Code:** `ui/StorageScreen.kt:298-303,657-661`, `archive/ArchiveManager.kt:204`.
