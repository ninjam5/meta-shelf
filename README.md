# QuestShelf

An on-headset library, downloader, installer and storage manager for Meta Quest.
It is a normal 2D Android app (Kotlin, Jetpack Compose) that runs as a panel in Horizon OS.

## What it does

- **Library**: lists the games in a catalog file you provide, with search (typo-tolerant), genre,
  status and sort filters, and a detail page for each.
- **Downloads and installs**: downloads APK and OBB files with resume (if the server's file changed in
  between, it starts over instead of gluing two files together), then installs through Android's own
  installer. Android shows its confirmation for every install; the app cannot skip it.
- **Always tells you what it is doing**: every job says which step it is in ("Getting ready", "Downloading",
  "Checking the downloaded file", "Handing the game to Android", "Confirm the install in the system prompt",
  "Moving game data into place", "Finishing"), with a real progress bar wherever there is a number to show,
  a retry countdown when the connection drops, and "Waiting for ..." when another download or install goes
  first. A small panel under the tabs shows the running job on every page; a failure turns the Downloads
  badge red and stays visible; a job that waits for you says "Needs you". "Delete download" always asks
  first and offers "Pause instead", and is not possible once the app has been handed to Android until
  the install has ended. "Stop install" only asks Android to drop an install it already has; the task
  keeps saying it is stopping until Android answers.
- **Playful messages**: under some waits and good news (loading, a long download, "up to date", an
  install finished) a light, one-line joke appears under the plain status after a couple of seconds. They
  are never shown for problems, deleting, uninstalling, archive, permissions or the install prompt. Turn
  them off with the "Playful messages" switch in Settings, under Display; the plain text says the same
  without them.
- **Updates**: when your library lists a newer version of a game that is installed, it shows on the
  Updates tab with a count, and one button updates it (see "Updates" below).
- **Storage**: a bar showing what is using the headset's space, downloaded files and leftover game data
  you can delete, and installed apps you can uninstall.
- **Archive mode (optional)**: remove a game to free space while keeping its saves, then restore it later
  by installing it again. It needs a one-time setup (below) and has not yet been tried on a headset.

On first start the Library shows a short welcome card (what the app is, that it shows a demo library
until you add your own catalog address, and the one permission it needs). Pages that load, are empty or
fail say so in plain words instead of showing a blank space.

Screenshots of the screens and their states (34 of them: Library, details, Downloads, Updates, Storage,
Settings, first start, loading, errors, dialogs and the activity panel) are in `docs/screenshots/`.

## Build and check

Command-line builds need Android Studio's bundled Java (the system Java 8 is too old). The scripts find
it for you.

```powershell
.\scripts\verify.ps1        # unit tests, screenshot tests, debug APK and lint; ends with RESULT: OK or FAILED
.\scripts\screenshots.ps1   # re-draw the screenshots in docs\screenshots
```

If the check fails with "not enough free space" or timeouts in the pipeline tests, look at drive C: on
this PC: the tests' temp folders live there by default and need a few hundred MB free. Point Java's temp
folder at the project for that run (create the folder first), without changing any test, the build or the script:

```powershell
New-Item -ItemType Directory -Force app\build\tmp-tests
$env:JAVA_TOOL_OPTIONS = '-Djava.io.tmpdir="<project>\app\build\tmp-tests"'
.\scripts\verify.ps1
```

To build only the APK yourself:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"; .\gradlew.bat assembleDebug
```

## Install on the headset

With the headset in Developer Mode and connected by USB:

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

Then open QuestShelf and, in Settings, allow it under "Install unknown apps".

Optional, for exact app sizes on the Storage page (same as allowing "usage access"):

```powershell
adb shell appops set dev.questshelf GET_USAGE_STATS allow
```

If the headset has no "Install unknown apps" screen for QuestShelf (the app then tells you so), this
command is offered instead. It is untried: nobody has checked on a real headset that it works.

```powershell
adb shell appops set dev.questshelf REQUEST_INSTALL_PACKAGES allow
```

## Handing it to somebody else

Build the release APK: the same app, shrunk from 42.8 MB to about 3.2 MB and signed with your own key.

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"; .\gradlew.bat assembleRelease
```

The signing key is not in the repository. `keystore\questshelf-release.keystore` and the four
`questshelf.*` lines in `local.properties` are both git-ignored, so **back those two up somewhere
safe**: if the key is lost, every installed copy has to be uninstalled and reinstalled, because Android
will not let a differently-signed app replace it. On a machine without the key the build still works and
the APK comes out unsigned (the check says so).

Then send `app\build\outputs\apk\release\app-release.apk` — chat, Drive, a link — and the other
person does this on their headset, with no PC:

1. Settings, System: turn on **Unknown sources** (the headset needs Developer Mode, which is free).
2. Open the file in the headset's Browser. It downloads and offers Install.
3. In QuestShelf's Settings, turn on **Rookie mirror**. Nothing to type: the mirror's address, key and
   archive password are built-in defaults.

The first build handed out, 0.1.0 (`versionCode` 1), was run on a Quest 3 before it went to anybody. A
newer build you send later needs a higher `versionCode` in `app\build.gradle.kts`, or Android will
refuse to update a copy that is already installed.

Two things worth telling them: the first library load takes around half a minute and writes about 65 MB
of cover pictures into the app's cache; and archive mode is the one feature that needs a PC, so that
switch can stay alone. A debug-signed copy and a release-signed copy cannot replace one another, so
switching from one to the other needs an uninstall — which clears QuestShelf's own records and any
download in progress.

## Archive mode setup

Archive mode uses Android's "uninstall but keep data", which an ordinary app is not allowed to do. So
QuestShelf connects to the headset's own debugging service. You set that up once:

1. Plug the headset into a PC and run `adb tcpip 5555`. Do this again after every headset restart.
2. In QuestShelf, open Settings, find "Archive helper (advanced)" and press Connect.
3. In the headset, choose Allow in the "Allow USB debugging?" prompt, with Always allow ticked.

When Settings says Connected, each app on the Storage page has an Archive button. Archived games are
listed on the same page with Restore and "Delete kept data". Try it first with a game whose saves you
can afford to lose: it has not been tested on a headset, and Android only brings kept saves back when
the same game, from the same publisher, at the same or a newer version, is installed again. QuestShelf
works without the helper; you then only have the normal uninstall, which deletes saves.
`docs/HEADSET-TESTING.md` is the list of things still to check on a real headset.

## Updates

QuestShelf compares the version of each installed game with the version your catalog lists. Where the
catalog's `versionCode` is higher, the game appears on the Updates tab. Nothing else is consulted:
updates come only from your catalog file. The check happens when the app starts, when you press "Check for
updates" and, while the app is open, about every three hours.

- **The app file is always downloaded in full.** Android cannot install only a difference.
- **Game data that has not changed is skipped.** A game-data (OBB) file already on the headset with the
  same name and size is not downloaded again. If your catalog gives its `sha256`, QuestShelf reads the file
  once to be sure it is the right one (this can take a while for a big file) and remembers the answer.
  Without a `sha256` it goes by name and size only. A file with neither a size nor a `sha256` is downloaded again.
- **Your saves are kept.** An update installs over the installed game the way any app update does. Android
  still asks you to confirm. Updating closes the game if it is running. QuestShelf does not back saves up.
- **Game data without installing an app is only put into a game QuestShelf installed itself.** That is
  the case for a catalog entry with game data and no app file, and for an entry whose app file is the
  build that is already installed. For a game that came from elsewhere (or that Android says another
  installer put there) such an entry is not offered as an update: the Updates tab lists it under "Not
  offered as updates" with the reason, and pressing Download or Update explains that nothing was changed.
  Such data could replace files of a game QuestShelf cannot check it against. Give the entry a newer app
  file to update that game.
- **Old game data is removed last,** and only data QuestShelf itself placed that the new version no longer
  lists, or an older numbered expansion file (`main.<n>...` / `patch.<n>...`) of that game. New-named game
  data is put in place before the update starts, so a cancelled or refused update leaves a working game.
  If you then delete that unfinished download, QuestShelf also removes the new game data it placed for
  it, but only when a fresh look at the installed apps shows the update never went in and the file is
  exactly as it was placed; the installed game's own files are never touched.
- **Before anything is installed**, the downloaded file is checked: the wrong app, an older version, or a
  file signed by a different publisher is stopped with a plain explanation, and nothing on the headset
  changes. If Android itself refuses an update, nothing changes either; the message says why.
- **The catalog must give a `versionCode`.** An entry without one (or with 0) is never offered as an
  update.
- A game installed by another app, or from a PC, can only be updated if the new file has the same
  publisher signature; the Updates page says so.
- "Update all" skips an update that was already refused for this exact version (it would only fail again)
  and tells you which; its row has a "Check again" button.
- While the page has nothing to show it says why: "Looking at what is installed...", "Checking for
  updates...", "Couldn't check for updates", and only then "Everything is up to date".
- Not built: patches or differences, background or scheduled checks, notifications, and any source of
  versions other than your catalog.

## The installed apps list

On first start QuestShelf scans the headset for the apps you installed and keeps a list of them (saved on
the headset). Next time the saved list is shown at once while a new scan runs. The scan runs again when
you press the refresh button on the Storage page or "Check for updates", whenever an app is installed or
removed, when you come back to QuestShelf, and about every three hours while it is open. If a scan fails,
the last list stays on screen, a line says so (once, not on every failed try), and QuestShelf does not
delete or install anything based on it until a scan works; buttons such as Uninstall and Archive say so
instead of acting. A list file that cannot be read is kept under a numbered `.unreadable` name, never
over an earlier copy. The same goes for the list of what QuestShelf installed and for the list of
archived games: a file that cannot be read is never saved over, so one failed read cannot wipe it.

## Catalog format

The library is a JSON file. Settings takes its address (an http or https link); when empty, the bundled
demo catalog (`app/src/main/assets/demo_catalog.json`, open-source apps) is used. Links inside the file
may be relative to the file's own address. Only `id`, `title` and `packageName` are required.

```json
{
  "name": "My library",
  "games": [
    {
      "id": "my-game",
      "title": "My Game",
      "packageName": "com.example.mygame",
      "versionCode": 12,
      "versionName": "1.2",
      "developer": "Example Studio",
      "description": "Shown on the detail page.",
      "genres": ["Action"],
      "tags": ["co-op"],
      "iconUrl": "art/my-game-icon.png",
      "bannerUrl": "art/my-game-banner.jpg",
      "screenshots": ["art/my-game-1.jpg"],
      "updatedAt": "2026-12-01",
      "apks": [{ "url": "files/my-game.apk", "size": 123456789, "sha256": "optional hex" }],
      "obbs": [{ "url": "files/main.12.com.example.mygame.obb", "size": 2345678901 }]
    }
  ]
}
```

What the app enforces. A game that breaks one of these rules is left out of the library (the Library says
that entries may have been dropped when nothing is left):

- `id` and `title` are not blank, and `id` is unique. Games are also kept apart by download folder (the id
  with anything other than letters, digits, `.`, `_`, `-` replaced, compared without case); the first one wins.
- `packageName` looks like a real package name: two or more dot-separated parts of letters, digits and `_`,
  each starting with a letter (for example `com.example.mygame`).
- Every file link is http or https once relative links are resolved, and `size` is not negative. A picture
  address (`iconUrl`, `bannerUrl`, `screenshots`) that is not http or https is ignored; the game stays,
  without that picture. `size` is
  optional (0 or missing means unknown; the free-space check and progress then have less to go on).
- File names (the `name` field, or the end of the link) become plain file names: other characters are
  replaced, leading dots are removed. Two files of one game must not end up with the same name, ignoring
  case, and no file may be named like another file's working copy (`<name>.part` or `<name>.tmp`).
- `sha256`, if given, is checked after the download; a mismatch deletes the file and fails the download.
- `size`, if given, is a limit as well as a progress figure: nothing is written past it, and a file on the
  server of another size fails the download once, with a plain message that says what the catalog and the
  server say (trying again would download the same wrong file). The catalog entry has to list the file that
  is on the server.
- `versionCode` decides whether an installed copy counts as up to date (an update shows when the installed
  one is lower). 0 or missing means "not given": the game is never offered as an update.
- Give `sha256` for game-data (`obbs`) files you want skipped reliably on updates; give `size` for every
  file so progress and the free-space check work.
- `obbs` are moved to `Android/obb/<packageName>/` after the APK installs.

## Where things are

| Area | Code |
| --- | --- |
| Catalog model and sources | `data/` (`CatalogSource` is the plug-in point for a new kind of library) |
| Search | `search/SearchIndex.kt` |
| Resumable downloads | `download/FileDownloader.kt`, `download/DownloadService.kt` |
| Install, uninstall, game data | `install/` |
| Download-then-install pipeline | `tasks/GameTaskManager.kt` (what a stop and a delete may do is in `docs/ARCHITECTURE.md`, section 4), `tasks/JobMessages.kt` (plain failure sentences) |
| Storage measuring and cleanup | `storage/StorageRepository.kt` |
| Updates | `update/` (what to download, skip and remove; the check of a downloaded file; the Updates list) |
| Installed apps list | `install/InstalledApps.kt`, `install/InstalledLedger.kt` |
| Archive mode | `archive/` (the procedure), `privileged/` (the helper connection and the fixed set of commands) |
| Screens | `ui/` (`TaskText.kt`, `ScreenText.kt` and `StorageText.kt` hold the words and rules, `TaskCounts.kt` how tasks are counted, `Quips.kt` the playful lines, `Controls.kt` the buttons and bars) |

Developers and AI agents: start with `AGENTS.md`, then `docs/ARCHITECTURE.md`.

## Known limits

- **What has been seen on a headset.** Almost nothing. On one Quest 3 (Android 14), on the build of
  commit `02dc1cb`, QuestShelf was installed over USB and started, and two demo apps (`org.fossify.clock`,
  `org.fossify.notes`) ended up installed with Android naming QuestShelf as their installer, so a download and
  install through QuestShelf worked at least twice. What QuestShelf's own screens showed was not observed,
  and nothing else was: updates, archive mode, Storage deletes, game-data (OBB) placement, resume and the
  notification have not been tried on a headset.
- Android shows its own confirmation for every install and uninstall. A normal app cannot skip it.
- A normal uninstall deletes the game's saves. Archive mode keeps them, but it needs the helper set up
  from a PC (and again after every headset restart), it is untested on a headset, and a game's saves can
  only be restored by installing the same game, same publisher, same or newer version.
- Archiving removes the game's `Android/obb` files (they are downloaded again on restore).
- Updates download the whole app file every time, never a difference. Updating a game that another app
  installed works only with the same publisher signature. Updating has not been tried on a headset.
- None of the new on-screen messages, bars and playful lines has been seen on a headset yet; whether the
  text is comfortable to read at arm's length is on the test list in `docs/HEADSET-TESTING.md`.
- Updates are noticed only from your catalog, and only while QuestShelf is open (at start, on request, and
  about every three hours); there are no notifications.
- Only loose APK and OBB files are supported, not `.zip` or `.7z` archives.
- The catalog source is a link to a JSON file. Connecting a cloud folder is not built yet.
