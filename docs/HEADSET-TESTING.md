# Headset testing checklist

**Almost nothing in this checklist has been done yet - except the mirror checks A9, A9a and A9b**, which
were done on the owner's Quest 3 on 2026-12-21, along with a release-signed build doing its first mirror
load. Those three sections carry the measured answers (what the mirror costs, what a 6.5 GB release
costs, what the covers cost); the rest of this file is still unwalked. One thing a device will not tell
you about a **release** build: `run-as` refuses it (not debuggable) and the app keeps no logs, so read it
off the screen or from `dumpsys package`. The only other things observed on a device are these,
read over `adb` from the owner's Quest 3 (Android 14, SDK 34) on the build of commit `02dc1cb`: QuestShelf
(`dev.questshelf`, installed with `adb install -r`) was started by the owner and its process was running;
Android's package manager shows two of the demo catalog's apps, `org.fossify.clock` 1.6.0 (versionCode 10)
and `org.fossify.notes` 1.7.0 (versionCode 13), installed with `installerPackageName=dev.questshelf` (each
with `firstInstallTime` equal to `lastUpdateTime`), and both apps' activities were opened afterwards, while
the adb-installed `dev.questshelf` itself shows `installerPackageName=null`. So a download and install through
QuestShelf's PackageInstaller session went through to an installed app at least twice, and Android names
QuestShelf as the installer of what it installs. **Not observed:** what QuestShelf's own screens showed
(whether the task ended as "Installed", any text, bar, notice or the system prompt), updates, archive,
Storage deletes, `Android/obb` placement (the demo apps have no game data), resume, the foreground
service, or anything on the build of `528cb8f`. Everything else it is known to do, it is known to do only
on a PC (it compiles, and its unit tests and screenshot tests pass against fakes). Every step below is
still a claim to be checked on the real device; write down what the app showed, which nobody has yet.

How to use it: go in order, and do A2d (do Android's install answers reach the job?) before any other step that installs. Part A covers the app's older, unverified parts; Part B covers archive
mode and depends on Part A step 1; Part C covers the installed-apps ledger, the updater and the rules
for stopping, deleting and finishing a job (stop after the prompt appeared, a delete while Android holds
the install, a file of the wrong size, a data-only entry, taking the headset off) and depends on Part A
steps 1 to 3 (an installed game to update); Part D covers the user interface that tells you what is
happening (task phases, bars, the activity indicator, playful lines) and can be done alongside A and C. For each step, write down what actually happened, especially when it differs from "Expect".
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
- **Code:** `install/ApkInstaller.kt:123-127` (`canInstall`, `permissionIntent`), `ui/Common.kt:291`
  (`rememberCanInstall`), `ui/Common.kt:226-267` (`openSystemScreen`), `ui/SettingsScreen.kt:122-129`.

### A2b. What the system screens really do when opened from the app
- **Do:** note, for each of these buttons, exactly what happens on the headset: Settings, "Install unknown
  apps" Allow; Settings, "Usage access" Allow; the Storage page's "Sizes are estimates" Allow; and the
  "Open setting" button on the install-permission banner (Library, Updates, Downloads, detail); also the
  "Allow installing" button on the welcome card.
- **Expect:** the matching system screen opens (nobody has seen this on a Quest). If a screen does not exist,
  is refused or fails to start for any other reason, a message appears at the bottom of QuestShelf saying
  so and naming an `adb` command instead. Write down which buttons did which, and whether the screen that
  opened was usable in the headset's panel and let you allow QuestShelf.
- **Code:** `openSystemScreen` and `systemScreenProblem` in `ui/Common.kt:235-267` (every failure except a
  cancellation becomes the notice); the intents are `ACTION_MANAGE_UNKNOWN_APP_SOURCES`
  (`install/ApkInstaller.kt:127`) and `ACTION_USAGE_ACCESS_SETTINGS` (`storage/StorageRepository.kt:130`).

### A2c. The `adb` alternative for "Install unknown apps"
- **Do:** with the permission not yet allowed, on the PC run
  `adb shell appops set dev.questshelf REQUEST_INSTALL_PACKAGES allow`, then return to QuestShelf.
- **Expect:** the permission row says Allowed and the banner disappears (or it does not: the command may do
  nothing on this headset). Then try A3. Write down whether the install prompt appears and the install works.
- **Code:** `install/ApkInstaller.kt:123` (`canRequestPackageInstalls`), `ui/Common.kt:235-239` (this command
  is what the app tells the user when the screen cannot be opened). Nobody has run it.

### A2d. First check of all: what do Android's install answers carry, and does the job hear them?
Do this before anything else that installs. The receiver hands an answer only to the request it belongs to:
an answer with a session id goes only to the install bound to that session, an answer without one goes to
the request whose package it names (or any, if it names none), and an uninstall rejects any answer that
carries a session id. A build that required the session id (`02dc1cb`) completed two installs on the Quest 3
(see the top of this file), which is *consistent with* the intents carrying it; nobody read them. A missing
session id no longer means no install completes. The point of this step is to **observe** what the intents
carry and what the app shows.
- **Do:** run A3 up to the system prompt and confirm it. Then uninstall that game from its Storage row and
  confirm the system prompt.
- **Expect:** after you confirm the install the task leaves "Confirm the install in the system prompt",
  goes through "Finishing" and ends as "Installed", and Library and Storage show the game. After you
  confirm the uninstall the row says "Uninstalling", then a notice "<name> is uninstalled." appears
  and the row shows "Uninstalled" until the list is scanned again. **If the game installs but the task
  stays at "Confirm the install in the system prompt" or "Handed to Android. Waiting for its answer"
  for good, QuestShelf did not match Android's answer to the job: write down what the intents carry.** If
  the uninstall is done but the row stays at "Uninstalling" until a rescan and no notice comes, the
  uninstall answer was not matched (it carries a session id, or names another package than expected).
  To read the intents themselves: `adb logcat` while you confirm (look for `INSTALL_STATUS` and
  `EXTRA_SESSION_ID`), or `adb shell dumpsys package <package>` for the installer afterwards. Write down,
  for both the prompt and the final answer, whether a session id was there.
- **Code:** `install/ApkInstaller.kt:283-388` (`InstallStatusReceiver.onReceive`, `ownerOf`),
  `:227` (`bindSession`), `:341` (`newUninstallRequest`), `ui/StorageScreen.kt:558-583`. **Assumptions:**
  Android's status intents carry `PackageInstaller.EXTRA_SESSION_ID` for both `STATUS_PENDING_USER_ACTION`
  and the final result of an install, and none for an uninstall; the receiver also works if they do not.

### A2e. A download that finished while QuestShelf was not in front
- **Do:** press Download on a title, then leave the panel (another app, or take the headset off) and let
  the download finish there. Come back to QuestShelf. Then repeat with "Install unknown apps" turned off,
  and allow QuestShelf from the system screen while the task is waiting (QuestShelf must still be running
  behind the settings screen — a job does not wake a stopped app).
- **Expect:** while you are away the task says it is ready to install and why (not on screen / not allowed
  yet). As soon as QuestShelf is in front of you again — or as soon as it is allowed — Android's install
  confirmation appears **by itself**, with no press of Install. What stays manual: a prompt you closed and
  an install you stopped (those are your answer, and nothing re-offers them), and a download found already
  finished after QuestShelf was restarted.
- **Code:** `awaitInstallAllowed` (`tasks/GameTaskManager.kt:1149`, called at `:1131` and `:1134`). The PC
  tests are `aGameThatWasReadyWhileQuestShelfWasOffScreenHandsItselfOverWhenItComesBack` and
  `aGameThatWaitedForTheInstallPermissionIsHandedOverAsSoonAsItIsAllowed` (`PipelineSafetyTest`); nobody
  has seen either on a headset.

### A3. Download and install an APK (the system prompt flow)
- **Do:** with QuestShelf in front, open "Fossify File Manager" and press Download.
- **Expect:** the task goes through "Getting ready", a progress bar with size, speed and time left
  (a "Downloading" notification may be hidden: the app never asks for the notification permission), then
  "Handing the game to Android" with a bar, then the system's install confirmation over QuestShelf and
  the text "Confirm the install in the system prompt"; after you confirm, "Finishing" and then
  "Installed"; the buttons become Open and Uninstall.
- **Code:** `tasks/GameTaskManager.kt:906-976,1285-1388`, `install/ApkInstaller.kt:137-174,206-264` (session and commit) and
  `:280-318` (`InstallStatusReceiver` starting the confirmation), `download/DownloadService.kt`.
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
- **Code:** `tasks/GameTaskManager.kt:959-976,1354-1359,1805-1821`, `QuestShelfApp.kt:52` (`AppForeground`),
  `download/DownloadService.kt` (foreground service, wake and Wi-Fi locks).

### A5. Resume after the app is killed
- **Do:** start a larger download, force-stop QuestShelf from the system app settings halfway, reopen it.
- **Expect:** the task is back as "Stopped when QuestShelf closed" with the bytes already downloaded and
  "Press Resume"; Resume continues from there (not from zero).
- **Code:** `tasks/GameTaskManager.kt:489-548` (`restore`, `restoreFromDisk`), `download/FileDownloader.kt:106-112`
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
  at the bottom (OK to dismiss); lists and bar update afterwards. When you confirm in the system prompt,
  the app's row (or the game's buttons) says "Uninstalling" while the prompt is up; once Android says yes
  an information notice says "<name> is uninstalled." (no playful line), the row shows "Uninstalled" until
  the list is scanned again, and the list is scanned again at once. Declining the system prompt gives no
  such notice and the row goes back to its buttons. With several apps selected it says "Uninstalling 2 of
  5: <app>", and one notice at the end names the apps that went.
- **Code:** `storage/StorageRepository.kt`, `ui/StorageScreen.kt:516-701` (confirmations, `:558-583` the
  uninstall run), `ui/Common.kt:546-580`, `ui/StorageText.kt:146-162` (`UninstallMark`, the notice text),
  `Notices.kt`.

### A8. Exact sizes (usage access)
- **Do:** press Allow on "Usage access" in Settings, or run `adb shell appops set dev.questshelf GET_USAGE_STATS allow`.
- **Expect:** the Storage banner "Sizes are estimates" disappears; app sizes lose the word "about" and
  show "Saves and data". If the system's usage-access screen does not exist on the headset, Allow does
  nothing visible except the notice; the adb command is then the way.
- **Code:** `storage/StorageRepository.kt:119-130`, `ui/SettingsScreen.kt:130-135`,
  `ui/Common.kt:240-244` (the notice text if the system screen is missing).

### A9. The Rookie mirror
- **Do:** turn on "Rookie mirror" in Settings and refresh the library. Leave the address, key and
  password as they are.
- **Expect:** the list appears after a few seconds (its archive is about 64 MB). A refused request says
  the mirror refused and does not repeat the key or the password anywhere. Turning the switch off brings
  back the catalog address or the demo list, and each keeps its own saved copy.
- **Download, today:** a mirror release downloads as its split parts (`.001`, `.002`, …), each resumed
  on its own; when the last part is in, its app and game data are written out into that same folder and
  installed like any other game's. The parts are what to look at first: they are fetched in order, the
  total counts all of them, and a mirror that refuses mid-probe ends the job saying so instead of
  downloading a shorter list.
- **Seen on a Quest 3 (2026-12-21, build 0.1.0, first time any of this ran on a device):** turning the
  switch on does change the source — the Library page said it was loading from `go.srcdl1.xyz` — and
  when the mirror does not answer, the failure reaches the screen as a message rather than a silent
  spinner or a crash. That is the whole load-and-report path, verified on a headset.
- **Also measured, from the PC while it ran:** the request really leaves the headset (TCP and TLS to a
  Cloudflare address, our request acknowledged) and nothing comes back; no scratch file is ever
  created, so the 64 MB never starts. Memory sat at about 40 MB the whole time (device growth limit
  256 MB, `heapsize` 512 MB), so the decode question below never got exercised.
- **Known now, and it decides what to look for on the device:** the mirror answers or refuses according
  to whether the client offers **HTTP/2**. From this PC in the same minute: rclone (h2) and OkHttp 4.12
  with QuestShelf's own headers (`h2`) both got the archive, while HTTP/1.1 requests were refused with
  Cloudflare's page. Address, password and key were each checked against the user's installed client and
  are right. So the device question is narrow: **does OkHttp on Quest 3 offer `h2`?** If it does, the
  list should simply load; if it refuses with 403 again, ALPN is the suspect and the options are in
  `docs/plan-vrp-catalog.md` section 14 (a Conscrypt dependency, or the mirror's operator allowing
  HTTP/1.1) — the owner's call, not a guess.
- **Still unknown:** how long a list load takes on a Quest and the memory a decode needs (a PC JVM only
  so far — about 93-101 MB there, against a 256 MB limit here). A9's download and A10's unpack have
  still never run on a device, because nothing has ever been downloaded.
- **Code:** `data/VrpMirror.kt`, `data/VrpCatalogSource.kt`, `data/VrpList.kt`,
  `data/CatalogRepository.kt` (`sourceFor`), `ui/SettingsScreen.kt` (`VrpMirrorCard`).

### A9a. A big release, and game data with awkward names
- **Do:** download a release of several GB (the one that found this: "Little Nightmares VR- Altered
  Echoes", about 6.5 GB of archive), let it finish, and let it go on to unpack and install.
- **Expect:** the parts download in order with a total that counts all of them; then a long phase of
  writing the game out of its archive that keeps moving (its total comes from the archive's own header);
  then the game data placed **under its own names, including names with brackets and accents**, which
  this app used to refuse outright. If it is refused, the message says nothing was changed and the
  download folder keeps the archive: press Try again, not Delete download, because only the header is
  read again. Never uninstall QuestShelf while a large download is unfinished - uninstalling takes the
  download folder with it.
- **Also write down, if you can:** how long the unpacking took on a *different* release or headset, and
  whether the app ever looked stuck or was closed by the system. The first figure exists now (below,
  ~3.3 MB/s on a Quest 3), but a release packed differently - or a game with a nested archive, which is
  still refused - has never been tried there.
- **Code:** `data/Catalog.kt` (`UNSAFE_NAME_CHARS`), `tasks/GameTaskManager.kt` (`unpackRelease`),
  `unpack/ReleaseUnpacker.kt`.
- **Measured 2026-12-21 on Quest 3: passed.** The 6.5 GB release unpacked, installed and ran. It came
  out as 601 game-data files (7.3 GiB) written between 18:48 and 19:28 - **~40 minutes, ~3.3 MB/s** -
  with one thread at 103% of one core while `top` showed 473% of the device idle, so it is busy decoding
  and not waiting on storage. Peak memory **168 MB** against this device's 256 MB growth limit, flat
  from start to finish: an archive ten times bigger costs the same memory, because the unpack streams.
  Afterwards the successful job deleted the download folder, as it always does, so an update of a mirror
  release downloads again.

### A9b. The covers and the note that ride along with the list
- **Do:** turn on the mirror, load the list, look at the Library grid; then open a title and look at its
  page.
- **Expect:** most tiles show the game's real cover instead of the coloured letter tile (97% of the
  mirror's packages have a picture, so a few letters are normal and not a fault). A title whose release
  has a note shows that text under "About"; roughly one release in seven has one, so most pages have no
  About section at all — the mirror publishes no descriptions.
- **Also check:** restarting the app and loading again should not feel slower: covers already on disk at
  the size the mirror states are not written again. Clearing the app's cache removes them and the next
  mirror load brings them back; nothing else about the library is affected.
- **Code:** `data/Thumbnails.kt`, `data/VrpCatalogSource.kt` (`readExtras`), `ui/Common.kt` (`GameArt`).
  PC-tested by `ThumbnailCacheTest` and the mirror-source tests; nobody has seen a cover on a headset.

### A10. A packed release, unpacked on the headset
- **Do:** with the mirror on, download a release of a few hundred MB (rule 21).
- **Expect:** after the last part arrives the task says "Writing the files out of the archive · X of Y"
  with a measured bar and "Step 3 of N: unpacking"; the service notification says "unpacking". Then the
  usual check of the downloaded app, the system prompt, and the game data placed in
  `Android/obb/<package>` by the normal path. At the end the whole download folder — archive and unpacked
  files together — is deleted, so the game is not left using its own size twice.
- **A release QuestShelf will not unpack** (an `install.txt` asking for something outside its rules, save
  data in `Android/data`, an archive inside the archive, no app or two of them) says so *before* writing
  anything, says nothing was changed, and keeps the downloaded archive. Its row offers "Check again", not
  "Try again": the same release meets the same answer.
- **No room for the contents:** the job stops after the download and before writing, naming what it needed
  and what was free, saying nothing was installed and nothing deleted. Free space and press Try again —
  the archive is still there, so nothing is fetched again.
- **Pause or Stop while it unpacks:** it stops between files, never in the middle of one. What was written
  stays in the folder, and the next run does not write those files again (the bar counts them when the
  archive is read past them, so it can step — see below).
- **Not known yet (these are measurements, not bugs to guess at):** how long a release takes to unpack on
  a Quest, and the heap a solid LZMA2 + AES decode needs at the mirror's dictionary size (a PC JVM at
  about 93 MB for the list archive: `docs/plan-vrp-catalog.md`); whether the headset's runtime ships its
  own `commons-compress` that the app's bundled one does or does not reach; whether a bar that steps for
  already-unpacked files reads as broken; whether writing a multi-gigabyte file into the app's own files
  folder and moving it into place is quick enough to look continuous; and whether the free space Android
  reports for that folder is the number the unpack should be asking for.
- **Code:** `unpack/ReleaseArchive.kt`, `unpack/ReleaseLayout.kt`, `unpack/ReleaseInstructions.kt`,
  `unpack/VolumeChannel.kt`, `unpack/ReleaseUnpacker.kt`, `GameTaskManager.unpackRelease`.

## Part B: archive mode

Every step here is unverified. The Android facts the code relies on are marked **assumption**.

### B1. Helper card before any setup
- **Do:** Settings, scroll to "Archive helper (advanced)".
- **Expect:** the setup text and "Not connected." with a Connect button.
- **Code:** `ui/SettingsScreen.kt:190-260`, `privileged/PrivilegedShell.kt:7`.

### B2. Connect before `adb tcpip` was run
- **Do:** press Connect.
- **Expect:** "Not connected." followed by "The headset is not listening for the helper. Plug it into a PC
  and run adb tcpip 5555 ..."; the button is Connect again.
- **Code:** `privileged/AdbShellHelper.kt:183-185,199-210` (a refused connection), `privileged/DadbLinkOpener.kt`.

### B3. First connection and the approval prompt
- **Do:** plug the headset into the PC, run `adb tcpip 5555`, press Connect.
- **Expect:** "Connecting..." then "Waiting for you: choose Allow in the 'Allow USB debugging?' prompt" with a
  bar that runs down ("About 1 min 40 s left to answer the prompt in the headset"); the card scrolls into
  view; the headset shows that prompt (it may appear in the headset view, not in the QuestShelf panel);
  tick Always allow and choose Allow; then "Connected. Archive is available on the Storage page." in green.
- **Code:** `privileged/AdbShellHelper.kt:66-140`, `privileged/DadbLinkOpener.kt:22-35`,
  `privileged/AdbKeyStore.kt`, `ui/SettingsScreen.kt:198-200,262-285`. **Assumption:** the headset's adbd
  accepts a connection to `127.0.0.1:5555` from an app on the headset itself, and shows the prompt for
  QuestShelf's key. The connection counts as Connected only if `id` reports uid 2000 (shell). Note whether
  the bar's countdown matches the real time the headset waits (the code assumes 120 s).

### B4. Denied or ignored prompt
- **Do:** press Disconnect, then Connect, and deny the prompt (or wait without answering).
- **Expect:** denied: "The headset did not allow the connection ... choose Allow ... Always allow ticked".
  Ignored: "... was not answered in time ..." after up to about 2 minutes (the read timeout is 120 s).
- **Code:** `privileged/AdbShellHelper.kt:186-197,199-210`, `privileged/DadbLinkOpener.kt:19`.

### B5. App restart reconnects quietly
- **Do:** with the helper connected earlier and Always allow ticked, force-stop QuestShelf and reopen it
  (do not restart the headset).
- **Expect:** a little later Settings shows Connected without any prompt.
- **Code:** `QuestShelfApp.kt:194-198` (quiet connect when a key file exists), `privileged/AdbKeyStore.kt:21`.

### B6. Headset restart
- **Do:** restart the headset, open QuestShelf.
- **Expect:** the quiet try at start-up fails and Settings shows the **calm** line, in the normal text colour,
  not red: "Not connected. This is normal after a headset restart. To archive games, plug the headset into a PC,
  run adb tcpip 5555 again, then press Connect." No error message appears anywhere else. After `adb tcpip 5555`
  and Connect it connects without the prompt (key remembered). Then restart the headset again and, **before**
  `adb tcpip`, press Connect yourself: this time the line should be the red "The headset is not listening ..."
  failure (a user-pressed Connect that fails is a real failure).
- **Code:** `QuestShelfApp.kt:194-198` (`connectQuietly`), `privileged/AdbShellHelper.kt:74,192-195,217-220`
  (`NotConnectedAtStart`, `START_NOT_LISTENING`), `ui/SettingsScreen.kt:230-247,287-296` (colour and text).

### B7. Archive a throwaway game
- **Prepare:** a game with saves in `Android/data/<package>` (check `adb shell ls /sdcard/Android/data/<package>`)
  and an OBB folder. Helper connected.
- **Do:** Storage, press Archive on it, read the dialog, confirm.
- **Expect:** while it runs, the row shows "Archiving <name>: ... (step N of 8)" with a bar, and the rail's
  activity indicator says "Archiving" with "Step N of 8" (the bar counts finished steps, so step 1 of 8 is an
  empty bar); a notice "<name> is archived. Its saves are kept
  on the headset." with the freed size; the app leaves "Installed games and apps"; a row under "Archived,
  saves kept" shows date, size and its icon. On the PC: `adb shell pm list packages -u <package>` still lists
  it; `/sdcard/Android/data/<package>` still exists; `/sdcard/Android/obb/<package>` is gone. See D8 for the
  placeholder row.
- **Code:** `archive/ArchiveManager.kt:244-375`, `privileged/ShellCommand.kt`, `archive/ArchiveStore.kt`,
  `ui/StorageScreen.kt:353-387`. **Assumptions:** `pm uninstall -k --user <id> <package>` run as the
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
- **Code:** `ui/Common.kt:506`, `ui/StorageScreen.kt:958-1030`, `tasks/GameTaskManager.kt`,
  `archive/ArchiveManager.kt:206-229` (`forgetReinstalled`). **Assumption:** Android re-attaches kept data
  when the same package is installed again with the same signer and the same or newer version.

### B10. Catalog has an older version
- **Do:** with a catalog listing the archived package at a lower version code than the archived build, look
  at the Library card, the detail page and the Storage row.
- **Expect:** no Restore button; the text "Your library has build N, older than the archived build M ...".
- **Code:** `ui/Common.kt:152-165`, `archive/ArchiveText.kt:184-210` (`restoreOption`, `olderCatalogText`).

### B11. Sideloaded app, not in any catalog
- **Do:** archive an app that is not in your catalog (sideloaded). Then reinstall it another way
  (`adb install`).
- **Expect:** while archived, its row says it is not in your library and cannot be reinstalled by
  QuestShelf; after the other install, the archived row disappears.
- **Code:** `archive/ArchiveText.kt:128-139`, `archive/ArchiveManager.kt:206-229`.

### B12. Delete kept data (both endings)
- **Do:** on an archived row press Delete kept data, confirm. Do it for two different archived apps if you
  can.
- **Expect:** the row shows "Deleting the kept data of <name>: ... (step N of 4)" and then either "The kept
  data of <name> is deleted." and the row goes; or "The files of <name> on shared storage are deleted, but
  Android still holds some of its data ..." and the row stays with a note. Then reinstall the app: its saves
  should be gone (fresh start). Report which ending happened and whether saves were really gone.
- **Code:** `archive/ArchiveManager.kt:406-461`, `archive/ArchiveText.kt:51-65`. **Assumption:** a full
  `pm uninstall` clears Android's kept data.

### B13. Force-stop during an archive
- **Do:** archive a large game and, while "Archiving" shows, force-stop QuestShelf from system settings.
  Reopen it.
- **Expect:** the archive record is settled at start: if the app is still installed, no archived row; if it
  is gone, a row in the separate group "Removed, saves not confirmed" with the note "QuestShelf could not
  confirm that its saves were kept."
- **Code:** `archive/ArchiveManager.kt:168-205` (`start`, reconcile), `:362-383` (`settle`).

### B14. A game with internal saves only
- **Do:** archive a game that has no `Android/data/<package>` folder, then restore it.
- **Expect:** no "Android/data folder" warning on its row; after restore its saves are back.
- **Code:** `archive/ArchiveText.kt:51-65`, `archive/ArchiveManager.kt:256-293,311-339`.

### B15. A very large game
- **Do:** archive a game with a multi-gigabyte OBB folder.
- **Expect:** it finishes; the OBB removal fits inside the 120 s command limit. If not, the result says the
  archive "stopped part way", and the record is settled by what Android reports. Note how long step 7 takes.
- **Code:** `privileged/DadbLinkOpener.kt:19` (`socketTimeoutMs`), `archive/ArchiveManager.kt:340-350,367-375`.

### B16. Archive without the helper
- **Do:** press Disconnect on the helper card, then Archive on any app.
- **Expect:** a dialog "Archiving needs the archive helper" with a button to Settings; nothing is changed.
  The same for Delete kept data.
- **Code:** `ui/StorageScreen.kt:686-699,1061-1064`, `archive/ArchiveManager.kt:254`.

### B17. A game whose `Android/data` folder disappears
- **Do:** archive a throwaway game that has an `Android/data/<package>` folder (B7). Afterwards check
  `adb shell ls /sdcard/Android/data/<package>`. (Whether Android removes that folder as part of
  `pm uninstall -k` is unknown; if it does not on this headset, this step cannot be done.)
- **Expect:** if the folder was there before and is gone after, the archive does not end with the green
  "<name> is archived. Its saves are kept on the headset." but with a problem notice: "<name> was removed,
  and Android lists its data as kept. But its folder Android/data/<package>, which was there before
  archiving, is not there now, so saves the game kept in that folder may be lost." The archived row
  sits under its own heading "Removed, some saves may be lost" (not under "Archived, saves kept"), says
  "Removed <date>", and carries the note "Android lists its data as kept, but its Android/data folder was
  gone after archiving (it was there before), so saves the game kept there may be lost." Restore it and
  write down whether its saves are there.
- **Code:** `archive/ArchiveText.kt:51-66,146-165` (`archivedNotes`, `dataFolderLost`, `archivedResultText`),
  `archive/ArchiveManager.kt:363-370` (`ArchivedDataFolderGone`), `ui/StorageText.kt:25-37`
  (`archiveNoticeKind`: a problem, never a success).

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
  `ui/Common.kt:191` (`InstalledScanLine`), `ui/ScreenText.kt:153`. **Assumption:** `getInstalledPackages(0)`
  returns every installed package on the headset (`QUERY_ALL_PACKAGES` is declared) and the system flag
  separates user apps.

### C2. A restart shows the saved list, then the scan
- **Do:** install or remove an app with `adb` while QuestShelf is closed. Force-stop QuestShelf, open it.
- **Expect:** the Storage list appears at once from the saved ledger with "Installed apps: the saved list
  from ..., scanning again..."; a moment later the line says "scanned just now" and the list matches
  reality (the app you changed appears or disappears). While the list is the saved one, Uninstall and
  Archive say "QuestShelf is still checking which apps are installed" instead of acting.
- **Code:** `install/InstalledApps.kt:104-132` (saved list first, then scan), `install/InstalledLedger.kt:95-103,201-300`
  (`listNotCheckedProblem`, `InstalledLedgerStore`), `ui/Common.kt:284`.

### C3. Rescans: refresh button, package changes, every few hours
- **Do:** (a) press the Refresh button on the Storage page; (b) with QuestShelf open, install and uninstall
  an app by `adb`; (c) leave the panel open (screen visible) for more than 3 hours, then check the scan
  line; (d) leave QuestShelf in the background for more than 3 hours, then bring it back to the front.
- **Expect:** (a) the button turns into a spinner, the line changes to "scanning again..." then a new time;
  (b) the list updates by itself within seconds; (c) the line shows a time within the last 3 hours (a check
  about every 10 minutes notices it is due); (d) a scan starts when the panel comes back. Nothing scans
  while the app is in the background.
- **Code:** `ui/StorageScreen.kt:237-244`, `install/InstalledApps.kt:93-101`, `QuestShelfApp.kt:52-64,188-212`
  (`AppForeground.onEnter`, the 10-minute tick, `refreshIfDue`), `install/InstalledLedger.kt:176-183`.

### C4. Check for updates and the list
- **Do:** with a catalog that lists a higher `versionCode` than the installed one, open the Updates tab and
  press "Check for updates".
- **Expect:** the rail badge shows the number of updates; each row shows "Installed 1.0 (build 10) ->
  New 1.1 (build 11)", a one-line summary ("Downloads ... · skips ... · needs ... free") and a Details
  toggle with what it downloads (the app, always in full), what it skips, what it would remove; "Last
  checked just now" (it moves on by itself); the explanation text at the top. A game with `versionCode` 0
  in the catalog never shows up. While checking: "Checking for updates..." and a disabled button.
- **Code:** `update/UpdateCenter.kt:45-98`, `update/Updates.kt:13-120`, `ui/UpdatesScreen.kt:52-250`,
  `ui/AppRoot.kt:144-177`.

### C5. An app-only update keeps saves
- **Do:** note a save in a game (and write a distinctive one), close the game, press Update on the Updates
  tab, confirm the system prompt.
- **Expect:** "Getting ready", "Downloading" (the APK), "Checking the downloaded app before installing",
  "Handing the game to Android", the system prompt, then "Finishing" and "Updated to <version>" once the new
  version shows; Open starts the new version and the save is there. Record whether the prompt appears every
  time or is skipped for updates QuestShelf installed itself (if it is skipped, the "Confirm" text is shown
  only briefly or not at all).
- **Code:** `tasks/GameTaskManager.kt:906-976,1285-1475`, `install/ApkInstaller.kt:206-264`
  (`USER_ACTION_NOT_REQUIRED`, `:218`). **Assumption:** installing over the installed package through
  `PackageInstaller` keeps app data and `Android/data`.

### C6. Unchanged game data is skipped
- **Do:** update a game whose OBB file has the same name and size (and `sha256`) in the new entry. Before
  and after, run `adb shell ls -l /sdcard/Android/obb/<package>`.
- **Expect:** only the APK is downloaded (the progress total is the APK size); the OBB file is untouched
  (same modified time). With a `sha256`, the first update shows "Checking the game data already on the
  headset" with progress while the file is read once (note how long it takes per gigabyte); a later update
  of the same file does not hash it again (the result is remembered). Without a `sha256`, name and size
  decide and no hashing happens.
- **Code:** `update/UpdatePlanner.kt:107-157`, `tasks/GameTaskManager.kt:1096-1270` (`downloadAll`,
  `checkInPlace`), `update/InstallRecordStore.kt`.

### C7. Renamed game data: placed first, old removed last
- **Do:** update a game whose new entry replaces `main.10.<package>.obb` with `main.11.<package>.obb`.
  While the system prompt is showing, run `adb shell ls -l /sdcard/Android/obb/<package>`; after `Done`, run
  it again. Then repeat once and **decline** the prompt.
- **Expect:** at the prompt both files are there; after `Done` only the new one. After declining, both are
  still there, the task says "You closed the install prompt. Nothing changed.", and the installed (old)
  game still starts.
- **Code:** `tasks/GameTaskManager.kt:1285-1388,1420-1475,1579-1587` (`installAll`, `finish`, `removeSuperfluous`),
  `update/UpdatePlanner.kt:257-273`, `install/ObbInstaller.kt:54-59` (`deleteFile`).

### C8. A wrong file is blocked before the prompt
- **Do:** (a) put an APK of the same package signed with a **different key** in the catalog with a higher
  `versionCode` and press Update; (b) an APK that really is an **older build** than the installed one but
  listed with a higher `versionCode`; (c) an APK of a **different app** under this entry.
- **Expect:** each ends as Failed after "Checking the downloaded app before installing", with the matching
  text (different publisher / older version / "the library entry ... is wrong"), no system prompt, and the
  installed game and its saves untouched. None of the texts tells you to uninstall. The row shows "Check
  again" (not "Try again") and "Update all" leaves it out with a notice.
- **Code:** `update/ApkCheck.kt:61-105`, `install/AndroidPackageFacts.kt:26-40,62-82`,
  `tasks/GameTaskManager.kt:940-958`, `update/Updates.kt:37-53`. **Assumptions:** `getPackageArchiveInfo`
  with `GET_SIGNING_CERTIFICATES` verifies and reads the signer of a downloaded file on this headset.

### C9. How long reading a large APK takes
- **Do:** update a game with a multi-gigabyte APK and watch the "Checking the downloaded app before
  installing" step (it has a moving busy bar, not a measured one).
- **Expect:** it finishes; write down how long. Reading and verifying the whole file may take a while on a
  big APK, and Pause during it must stop it. Do the same for the "Handing the game to Android" step: its bar
  should move with the copied bytes.
- **Code:** `install/AndroidPackageFacts.kt:26-40`, `tasks/GameTaskManager.kt:942-949` (`runInterruptible`),
  `install/ApkInstaller.kt:205-262`.

### C10. A game installed by another app
- **Do:** open the Updates tab with a game that was installed with `adb install` or by another app.
- **Expect:** its row carries the note "Installed by another app or from a PC ..."; its update works only
  with the same publisher key (C8 case a is the failure you would see).
- **Code:** `update/UpdateCenter.kt:87`, `update/Updates.kt:132-135`, `install/AndroidPackageFacts.kt:62-73`.
  **Assumption:** `getInstallSourceInfo` names the installer (or none) as the code expects.

### C11. A download from an older version is discarded
- **Do:** start downloading a game, press Pause, then change its version or files in your catalog and
  reload it (Library refresh or Updates "Check for updates").
- **Expect:** a message that your library lists a different version, the earlier download is deleted, and
  Storage no longer lists its folder; downloading again starts clean. A restart with a leftover folder
  from before the update feature existed also deletes it with a message.
- **Code:** `tasks/GameTaskManager.kt:489-636,745-768`, `update/DownloadFolderRecord.kt:66-67`.

### C12. If Android itself refuses
- **Do:** if any update ends with a failure text that came from the system after the prompt, copy it.
- **Expect:** it says what Android refused (older version, different publisher) and that nothing changed;
  it never tells you to uninstall.
- **Code:** `install/ApkInstaller.kt:95-110`, `tasks/InstallMessages.kt:31-76`.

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
  (accept the prompt, then delete the download folder from Storage): nothing is deleted. And the case of an
  update with the **same** `versionCode` as the installed build (new-named game data, changed APK): after
  decline, Delete download removes the new file only if Android's `lastUpdateTime` of the package is
  earlier than the file's modified time (C21 checks that it moves); if the APK did go in, the file is
  kept as the game's.
- **Code:** `update/PendingGameData.kt:83-137` (`resolveAbandoned`), `tasks/GameTaskManager.kt:1617-1720`
  (`cleanUpPending`, `installedUpdatedAt`, `sweepPending`; `cancel` and `abandonUpdate`), `install/ObbInstaller.kt:54-59`.
  **Assumption:** a file written into `Android/obb` keeps its size and modified time as recorded (the code
  deletes only a file exactly as placed); `lastModified` on that file system is stable.

### C14. Stop install: before the prompt, with the prompt open, and when Android installs anyway
- **Do:** start an update or install. (a) Press **Stop install** while the text is "Handing the game to
  Android" with a moving bar (the APK is not committed yet). (b) Press it while a second game waits
  ("Ready. Waiting for the install of ... to finish"). (c) When "Confirm the install in the system prompt"
  shows, press Stop install instead of answering. (d) Again, but this time confirm the system prompt
  right after pressing Stop install, so Android installs it anyway. (e) Again, and decline the prompt
  after pressing Stop install. (f) Press it at the moment "Handed to Android. Waiting for its answer"
  shows (every byte copied, no prompt yet).
- **Expect:** the button greys at once, and what it says follows the state. (a), (b): the button says
  "Stopping…" and the detail "Stopping before Android gets the app. The download is kept."; within a
  moment the task becomes "Install stopped. The download is kept." with Install; nothing reached Android;
  Stop while waiting for another install did not touch the other game. (f): the button says "Stopping…"
  and the detail covers both cases: "Stopping. If Android already has the app, QuestShelf asks it to drop
  the install and waits for its answer: the install may still finish." (c): the status line becomes
  "Stopping: waiting for Android's answer" (the library card and the rail say "Waiting for Android's answer"), the button "Waiting for Android…", and the detail
  "QuestShelf asks Android to drop the install and waits for its answer. The install may still finish:
  if the system prompt is still open, confirming it installs the game." QuestShelf **waits for Android's
  real answer**; it does not decide for Android. Write down: whether the system prompt closes (unknown),
  what the task says while it waits and for how long, and what it says in the end ("Install stopped"
  if Android dropped it, the download folder still there and nothing installed). (d): the task must not
  end as "Install stopped" for a game that is installed: it goes on to "Finishing" and "Installed" (or
  "Updated to ..."), the game starts, and the install record and game data are complete; note what the
  task says and whether Stop looked like it did anything. (e): after a stop, declining ends as "Install
  stopped", not "You closed the install prompt". While it says "Stopping…" or "Waiting for Android…"
  the Delete button is not offered and nothing is deleted. Pause during a download or while the downloaded
  app is checked says "Pausing…" and "Pausing. What is downloaded is kept."
- **Code:** `tasks/GameTaskManager.kt:364-399` (`pause`), `:80-143` (`JobGate`), `:309-313` (`stopJob`),
  `:1286-1312` (what the install does with Android's answer), `ui/TaskText.kt:131-157` (`STOP_PROMPT_LINE`,
  `stoppingDetail`, `stopButtonLabel`), `tasks/TaskState.kt:191-201` (`canStop`, `stopsBeforeInstall`),
  `install/ApkInstaller.kt:137-174,206-264` (`commit`, the abandon request: what `abandonSession` does to
  a committed install and to an open prompt is **unknown**; a PC test faked it).

### C15. Open on a VR game
- **Do:** press Open on an installed game and on an installed ordinary app, from its game page, the Storage
  row and the Updates row. Try one that has no launcher entry (a game that only starts from the headset's
  own library, if you have one).
- **Expect:** the app starts. If Android has no way to start it, a notice says "Could not open <name>:
  Android gave QuestShelf no way to start it. Try opening it from the headset's app library." and nothing
  else happens. Write down which games started and which gave the notice.
- **Code:** `install/InstalledApps.kt:212-215` (`launch`), `ui/Common.kt:269-278` (`openProblem`, `openApp`).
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
- **Code:** `download/FileDownloader.kt:99-112,171-179,216-249` (`If-Range`, `saveValidator`, `fetch`).
  **Assumption:** the server honours `If-Range` and sends a stable strong `ETag` or `Last-Modified`.

### C17. Delete download is refused while Android holds the install or game data is placed
- **Do:** (a) start an update or install of a game with a large OBB. While "Handing the game to Android" or
  "Confirm the install in the system prompt" shows, look for a Delete download button on the game's page and
  on Downloads, and open Storage. (b) Open Delete download on a game that is still downloading (do not
  confirm), let the job reach the install, and watch the dialog. (c) When "Moving game data into place"
  shows, look at the same three places. (d) Update a game whose new entry adds a new-named game-data
  file; force-stop QuestShelf while its system prompt is open, reopen QuestShelf and press Delete
  download on that game. (e) While a job of a game runs or has just finished, and Android's list of
  installed apps does not show the game yet, press Delete on its "Leftover game data" row (the
  row appears only for an `Android/obb` folder of a game that is not listed as installed).
- **Expect:** (a), (c): no Delete download button on the game's page or on Downloads; Storage marks the
  game's download row busy, says "In use by the install, so it cannot be deleted now." and offers no
  Delete. While a game only waits for another game's install ("Ready. Waiting for the install of ... to
  finish") Delete is not offered either; Stop install comes first. (b): the open dialog closes by itself
  when the install starts and a notice says "Could not delete the download of <name>: ..." with the reason
  and "Nothing was deleted"; nothing is deleted. If a delete is pressed at the very moment the state
  changes, the same notice comes, with one of three reasons: "Android has the install now and is waiting
  for its answer, so the download is still needed. Nothing was deleted. If the system install prompt is
  still open, answer or close it first.", "it is being installed right now, so the download is still
  needed. Nothing was deleted. QuestShelf deletes it when the install has finished.", or "it waits to be
  installed next, so the download is still needed. Nothing was deleted. Press Stop install first; then
  the download can be deleted." The install still finishes with complete game data. A Delete from Storage
  never returns as if it had deleted when the job installed meanwhile: it reports the refusal. (d): the
  files are not removed while Android may still hold the session: a notice says Android may still be
  installing an update that QuestShelf handed over earlier and that the game data placed for it stays for
  now. Write down what became of the system prompt and the install after the restart (still open, gone,
  installed). (e): the leftover row's delete is refused with a message that QuestShelf is installing the
  game right now (or has just finished), so its game data is in use and nothing was deleted; after the
  next scan lists the game it is installed anyway.
- **Code:** `tasks/JobMessages.kt:110-160` (`DeleteRefusal`, `deleteRefusal`, `deleteRefusedReason`,
  `deleteRefusedText`), `GameTaskManager.cancel` and `deleteDownloadFolder`, `GameTaskManager.kt:1617-1636`
  (`cleanUpPending` and `hasOpenInstall`), `:424` (`isUsingGameData`), `install/ApkInstaller.kt:176-182`,
  `storage/StorageRepository.kt:155-180`, `ui/StorageText.kt:62-103` (`folderOffer`),
  `ui/StorageScreen.kt:516-546`, `ui/Common.kt:420-421,522-545`.

### C18. A file on the server whose size is not the catalog's size
- **Do:** in your own catalog give an APK or OBB a `size`, then serve a file of another size from your PC
  server: once a bigger file, once a smaller one. If you can, once also a server that sends no length and
  closes the connection (for example HTTP/1.0 with no `Content-Length`) with a smaller file. Press Download.
- **Expect:** a bigger or smaller file with a length fails **once**, right away, without the "Trying again
  in 3 s (retry 1 of 5)" countdown: "The file <name> on the server does not match the catalog: the catalog
  says X, but the server's file is Y. QuestShelf did not keep it, and trying again will not help ..." The
  task shows "Check again" (not "Try again") and "Update all" leaves it out; pressing it fails the same
  way until the catalog or the server is fixed. No part file stays in the download folder (Storage shows
  no growing leftover). Nothing is written past the catalog's size on the headset's storage. For a short
  answer that has no length: it is first treated like a dropped connection ("Connection dropped. Trying
  again ... (retry 1 of 5)"); the retry asks for the rest of the file, and a server that then states its
  real size ends it with the size message above. A server that keeps ignoring the request is retried five
  times and then fails with "The connection to the server kept breaking off ...". A server that answers
  404 or 410 gets "The server does not have <file> (it answered 404). Check that the catalog entry for
  <title> points to the right address ...", and 401 or 403 "The server would not send <file> ..."; both
  fail at once. Fix the catalog's `size` and the download works.
- **Code:** `download/FileDownloader.kt:93-96,256-330,364` (`receive`, `mismatch`), `:216-249` (`fetch`),
  `tasks/JobMessages.kt:36` (`downloadFailure`), `tasks/GameTaskManager.kt:1110-1217`.
  **Assumption:** the server sends `Content-Length` or chunked answers the way the PC tests simulate.

### C19. A newer entry that would put game data into a game installed another way
- **Do:** (a) sideload a game (`adb install`) that has a catalog entry in your own catalog. Change the
  entry so it has `obbs` and no `apks`, with a `versionCode` higher than the installed one. (b) A game whose entry lists an APK and an `obb`: start its download while it is
  not installed, pause it, then `adb install` that exact build from the PC, and press Resume or Install. (c) A game QuestShelf installed itself, then a later data-only entry for it. Look at
  the Updates tab and the Library card, then press Download, Resume or Update on the game's page.
- **Expect:** (a): the Updates tab does not offer it as an update; instead it has a section "Not
  offered as updates" with the intro "Your library lists a newer version of these installed games, but
  QuestShelf does not install it. Each one says why. The installed game is not changed.", and a row with
  the installed and the library version and the reason (no Update button); a page with only such rows
  does not say "Everything is up to date". The Library card shows the game as installed (not "Update") and
  the game's page shows the reason. Pressing the button on the page ends at once as Failed, with the
  reason, "Check again" and nothing downloaded; `adb shell ls -l /sdcard/Android/obb/<package>` is the same
  before and after; no text tells you to uninstall. (b): a job whose APK is the build already installed (so no APK is handed to Android) ends
  the same way: refused, with a reason that says that build is already installed and that QuestShelf has no record that it
  installed that build, nothing changed. The Updates tab shows nothing for it (the entry is not newer). (c): the entry is offered, the data is downloaded
  and placed, and the task says Done; note whether the Updates tab still offers it afterwards (the
  installed app's version code does not change when only data is placed). Also check what a headset
  names as the installer for each way of installing (see C21): a game QuestShelf installed but that Android
  reports as installed by another package is refused as if it came from elsewhere.
- **Code:** `update/UpdatePlanner.kt:168-245` (`installedByAnother`, `installedByQuestShelf`,
  `gameDataRefusal`), `update/UpdateCenter.kt:62-92`, `tasks/GameTaskManager.kt:809-844,1053-1056,1313-1316`,
  `ui/UpdatesScreen.kt:191-228`, `ui/ScreenText.kt:176-205`, `ui/Common.kt:152-190`.
  **Assumption:** the install record's version code equals what `getInstalledPackages` reports for a
  game QuestShelf installed.

### C20. Taking the headset off while the job works
- **Do:** start an update or install of a game with a multi-gigabyte APK and OBB. Take the headset off
  (or let it sleep) for a minute or two in each of these: while it downloads, while "Handing the game to
  Android" shows, while "Moving game data into place" shows, and while "Finishing" shows. Once more
  while "Confirm the install in the system prompt" shows. Put it on again each time.
- **Expect:** the job carries on in the first four (the foreground service and its wake lock are held
  while the job downloads, checks, copies the APK, moves game data or finishes) and has progressed or
  finished when you come back: no stalled bar, complete game data, "Installed". While the system
  prompt waits for you, or another game's install is waited for, the service is not held; the prompt is
  still there when you come back. The service's notification, if it shows at all (the app never asks for
  the notification permission), reads "Working on a game" with the text "QuestShelf is downloading,
  checking or installing a game." in every one of those phases (it is not "Downloading" while game data
  is moved). Write down whether it stays in each case, and whether the copy into Android or the move into
  `Android/obb` was cut short or restarted.
- **Code:** `tasks/TaskState.kt:183-189` (`keepsServiceRunning`), `tasks/GameTaskManager.kt:222-231`,
  `download/DownloadService.kt:39-40,56-76`, `download/WorkNotification.kt:24-38`.
  **Assumption:** Horizon OS keeps an app with a foreground service and a partial wake lock running
  while the headset sleeps.

### C21. What Android reports as the installer, and whether install times move
- **Do:** with `adb`, note for three games the installer Android names: one QuestShelf installed, one
  installed from a store (if the headset has one), one installed with `adb install` / from a PC:
  `adb shell pm list packages -i <package>` (or `dumpsys package <package>`, look for `installerPackageName`
  and `installInitiatingPackageName`). Then: (a) install a game through QuestShelf and look at the Updates
  row of an update of it ("Installed by another app or from a PC ..." must **not** show); do the same for
  the other two (the note must show). (b) Install the **same version code** over an installed game from
  a PC (`adb install -r`), and check `adb shell dumpsys package <package> | findstr lastUpdateTime`
  before and after. (c) Put game data in `Android/obb` by moving a file and check that its modified time
  (`adb shell ls -l`) is the same as before the move (a rename or a copy that keeps the time).
- **Expect:** (a) QuestShelf's own installs name `dev.questshelf` (seen on the Quest 3 for `org.fossify.clock`
  and `org.fossify.notes`, on the `02dc1cb` build) and an adb-installed package names nothing (seen:
  `installerPackageName=null` for `dev.questshelf`); a store install is not seen yet and is expected to name
  something else (no installer named is **not** counted as another installer; a named other package is).
  Write down exactly what a store install and a PC/SideQuest install report; `installedByAnother` and the "installed elsewhere" note
  depend on it. (b) `lastUpdateTime` changes when the same version is installed over itself, and it
  is later than the modified time of any game data placed before. (c) a moved OBB keeps the modified time
  it was written with; if it changes, "exactly as placed" never matches again and an abandoned update's
  data is simply left alone (safe, but never cleaned).
- **Code:** `update/UpdatePlanner.kt:168-198` (`installedByAnother`, `installedByQuestShelf`),
  `install/AndroidPackageFacts.kt:41-70` (`installed`, `installerOf`), `update/PendingGameData.kt:83-137`
  (`resolveAbandoned`), `tasks/GameTaskManager.kt:1686-1701` (`installedUpdatedAt`),
  `install/ObbInstaller.kt:79-137`. **Assumptions:** `getInstallSourceInfo` names the installer as above;
  `lastUpdateTime` moves on an accepted same-version install (the record's `installedAt` is compared with it, so also a reinstall from elsewhere after QuestShelf's install is noticed); a rename or a copy keeps the modified time.

## Part D: the interface that says what is happening

Every step here is unverified, and most can only be judged on the headset. The pictures in
`docs/screenshots/` are 1.5x density renders on a PC; they look sharper than the panel at arm's length.

### D1. First run and the welcome card
- **Do:** with QuestShelf's data cleared, open it.
- **Expect:** the Library shows the "Welcome to QuestShelf" card (what it is, that it shows a demo library
  until you set an address, the one permission it needs; "Allow installing", "Open Settings", "Got it"). While
  the catalog loads: "Loading your library from the built-in demo catalog..." with a spinner and, after
  2 seconds, a playful line (if the switch is on). "Got it" removes the card for good (also after a restart).
- **Code:** `ui/LibraryScreen.kt:180-184,225-234,322-369`, `ui/ScreenText.kt:80-105`, `data/Settings.kt:34-41`.

### D2. Does the system prompt appear after the APK is handed over, and does Stop install close it?
- **Do:** as C14, but look at the order of texts and at the headset view too.
- **Expect:** "Handing the game to Android" (bar) -> "Handed to Android. Waiting for its answer" ->
  "Confirm the install in the system prompt" with the line "Once you confirm, Android installs it; large
  games take a while." The prompt is visible in the panel or the headset view. After 15 s without a change
  the line becomes one that covers both cases: "Already confirmed? Android is still installing it ... No
  prompt in view? It may be behind this window." It does not tell you to press Stop install, and the 15 s
  do not start over when you change page and come back. Note whether the prompt ever appears **behind**
  the QuestShelf panel, how long the state stays after you confirm (there is no signal for the confirm),
  and whether Stop install closes the prompt or leaves it open (see C14).
- **Code:** `ui/TaskText.kt:321-343` (`HandingOver`, `Installing`), `:63-80` (`PROMPT_HINT_AFTER_MS` and the two details),
  `install/ApkInstaller.kt:283-321`, `tasks/GameTaskManager.kt:1333-1351`.

### D3. Legibility at arm's length
- **Do:** read the Library, Downloads, Updates and Storage pages at normal distance with the headset on.
- **Expect:** the 14 sp secondary text (status details, scan lines, "Details") and the **italic playful
  lines** are readable without leaning in; the progress bars (8 dp) are visible from across the room; the
  red failure text and the red Downloads badge stand out. Write down anything you had to squint at.
- **Code:** `ui/Common.kt:100-115` (type sizes), `ui/Controls.kt:54` (`BarHeight`), `ui/Quips.kt:349-359`.

### D4. Do the rail, the activity indicator and the targets fit and hit well?
- **Do:** start a download, switch to Settings; look at the rail; try pressing every button on a row of
  Storage (Open, Archive, Uninstall) and the filter chips on the Library with the controller pointer.
- **Expect:** the 128 dp rail shows the tab labels and the activity indicator (headline, game title, a few
  words, a bar) without clipping; pressing it opens Downloads; the 48 dp buttons are easy to hit; the 40 dp
  chips and the 24 dp gap before the red Uninstall button prevent mistakes. Note any misses.
- **Code:** `ui/AppRoot.kt:74,235-318`, `ui/Controls.kt:54-60`, `ui/StorageScreen.kt:882-956`.

### D5. Do the bars really move on multi-gigabyte files, and does Pause answer quickly?
- **Do:** update or install a game with a multi-gigabyte APK and OBB with a `sha256`. Watch "Checking the
  downloaded file" (Verifying), "Checking the game data already on the headset", "Handing the game to
  Android" and "Moving game data into place". Press Pause during Verifying.
- **Expect:** each bar moves smoothly (not in jumps at the end); Pause during Verifying shows "Pausing..."
  and stops within a second or two, leaving the file; the activity indicator shows the same fraction.
  While a finished file is checked the bar stays on the whole download (it does not drop back to 0 for each
  file) and the words follow the file being read.
  Note any step whose bar stays still (the bar is only as good as the byte count reaching it).
- **Code:** `download/FileDownloader.kt:133-153`, `tasks/GameTaskManager.kt:1143-1158,1235-1270,1333-1351,1488-1576`,
  `install/ApkInstaller.kt:137-174,206-264`, `install/ObbInstaller.kt:79-137`, `ui/TaskText.kt:92-93,411-419`.

### D6. The stall threshold and the retry countdown on real Wi-Fi
- **Do:** start a download and switch the PC server or the Wi-Fi off for 10 seconds, then on; later for a
  minute, then on.
- **Expect:** after 5 seconds with no data: "Waiting for the server" (no stale speed); when the connection
  breaks: "Connection dropped. Trying again in 3 s (retry 1 of 5)" with a counting-down number and the bar
  staying where it was; when the server returns the download carries on from there. After five retries
  with no byte, or five attempts that do not get further than the furthest point reached before, it fails
  with a plain sentence about the server or the connection, not a raw error (it must not retry for ever). Note whether 5 s is too eager or too
  slow on your Wi-Fi.
- **Code:** `tasks/GameTaskManager.kt:1104-1235` (`STALL_AFTER_MS` `:1785`), `ui/TaskText.kt:241-271`.

### D7. The notice bar and the waiting-downloads notice
- **Do:** make several notices appear (finish a download while on another tab; fail an uninstall; press
  Update all with a blocked update); look at where the bar sits at the bottom edge of the panel.
- **Expect:** the notice bar sits under the page and is fully inside the panel, readable, not hidden by the
  headset's panel edge; problems, information and good news look different; with several waiting, "N more"
  and "Dismiss all". A download that finished while you were away produces "<game> finished downloading
  while QuestShelf was not on screen. Press Install when you are ready." with an Open Downloads button.
  A job that ends on another tab produces "<game> is installed." (with a playful line if switched on),
  "<game> is updated to 1.1." (also on the Updates page, where the row leaves the list) or "<game> did not
  finish. <first sentence of the reason>. The Downloads page has the details." (no second colon; with an
  Open Downloads button, and an Open Storage button when the reason is lack of space). A delete, an
  uninstall, an archive and a failure never get a playful line.
- **Code:** `ui/AppRoot.kt:106-134,324-364`, `tasks/GameTaskManager.kt:1805-1821`, `ui/TaskText.kt:490-535`.

### D8. Does the app drop out of the list mid-archive, and does the placeholder row appear?
- **Do:** archive a game (B7) and watch the Storage page from the start of the archive.
- **Expect:** if Android sends its package-removed broadcast during step 5, the app's row leaves the list
  and a placeholder row "Archiving <name>: ... (step N of 8)" with a bar stays until the result notice;
  the activity indicator shows the step on every page. If the row never leaves the list, the same text
  shows on the app's own row. Note which happened.
- **Code:** `ui/StorageScreen.kt:202-204,353-357,871-880`, `archive/ArchiveManager.kt:153-156`,
  `archive/ArchiveText.kt:223-251`. **Assumption:** `pm uninstall -k` sends the package-removed broadcast
  (unknown); the audit could not judge it.

### D9. The playful lines and the switch
- **Do:** with "Playful messages" on (Settings, Display), watch a long download, the empty Downloads page,
  a search with no result, and finish an install while on another tab; then turn the switch off.
- **Expect:** a light italic second line appears under the plain status only after about 2 seconds and
  changes every 8 seconds, never twice in a row; it never appears on a failure, a retry or a stalled download, an archive, a restore of an archived
  game, a delete or uninstall dialog or notice, deleting downloaded files, a permission banner, the helper
  card, the system-prompt wait, or a problem notice; a success notice carries one only for an install
  or an update.
  With the switch off none appears anywhere and nothing else changes.
- **Code:** `ui/Quips.kt:253-345`, `ui/SettingsScreen.kt:139-157`, `data/Settings.kt:24-32`,
  `ui/AppRoot.kt:136`.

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
- Whether Android drops a committed install when QuestShelf asks it to, and what the open prompt does -
  see C14, D2.
- Whether the foreground service and wake lock keep a long copy or move running with the headset off -
  see C20.

### D11. The "Needs you" indicator and the counts
- **Do:** start an install and, when the system prompt waits for you, look at the rail from the Library and
  from Settings. Let another download finish while QuestShelf is not on screen (so it waits for Install),
  and keep one more download running or one failed. Press the indicator.
- **Expect:** the indicator under the tabs says "Needs you" with the game's title and "Confirm the install"
  (the prompt) or "Press Install" (a finished download waiting), with an attention mark instead of a
  spinner; with several jobs it adds "N jobs", and "1 failed" in red when one failed. The number on the
  Downloads badge, the count in the Downloads page's header ("1 to confirm, 1 downloading, 1 failed") and
  the indicator's "N jobs" agree (paused downloads and failed ones are counted; finished ones are not).
  The header's "left" and time estimate count only running and waiting downloads. Pressing the indicator
  opens Downloads. After you answer the prompt it goes back to "Working". With the prompt open, press Stop install:
  the game is then no longer one to confirm: the indicator does not say "Needs you" for it, the card and
  the indicator say "Waiting for Android's answer", it is counted with the installs in the header, and the
  Downloads page sorts it with the running ones, not at the top.
- **Code:** `ui/TaskText.kt:538-611` (`Activity`, `activitySummary`), `ui/TaskCounts.kt:40-135`
  (`taskGroup`, `stopWaitsForAndroid`, `taskCounts`, `downloadsHeader`), `ui/TaskText.kt:128,378`, `ui/DownloadsScreen.kt:50`, `ui/AppRoot.kt:89-91,235-318`.
