# QuestShelf

An on-headset library, downloader, installer and storage manager for Meta Quest.
It is a normal 2D Android app (Kotlin, Jetpack Compose) that runs as a panel in Horizon OS.

## What it does

- **Library**: lists the games in a catalog file you provide, with search (typo-tolerant), genre,
  status and sort filters, and a detail page for each.
- **Downloads and installs**: downloads APK and OBB files with resume, then installs through Android's
  own installer. Android shows its confirmation for every install; the app cannot skip it.
- **Storage**: a bar showing what is using the headset's space, downloaded files and leftover game data
  you can delete, and installed apps you can uninstall.
- **Archive mode (optional)**: remove a game to free space while keeping its saves, then restore it later
  by installing it again. It needs a one-time setup (below) and has not yet been tried on a headset.

Screenshots of every screen are in `docs/screenshots/`.

## Build and check

Command-line builds need Android Studio's bundled Java (the system Java 8 is too old). The scripts find
it for you.

```powershell
.\scripts\verify.ps1        # unit tests, screenshot tests, debug APK and lint; ends with RESULT: OK or FAILED
.\scripts\screenshots.ps1   # re-draw the screenshots in docs\screenshots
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

What the app enforces. A game that breaks one of these rules is left out of the library without a message:

- `id` and `title` are not blank, and `id` is unique. Games are also kept apart by download folder (the id
  with anything other than letters, digits, `.`, `_`, `-` replaced, compared without case); the first one wins.
- `packageName` looks like a real package name: two or more dot-separated parts of letters, digits and `_`,
  each starting with a letter (for example `com.example.mygame`).
- Every file link is http or https once relative links are resolved, and `size` is not negative. `size` is
  optional (0 or missing means unknown; the free-space check and progress then have less to go on).
- File names (the `name` field, or the end of the link) become plain file names: other characters are
  replaced, leading dots are removed. Two files of one game must not end up with the same name, ignoring
  case, and no file may be named like another file's working copy (`<name>.part` or `<name>.tmp`).
- `sha256`, if given, is checked after the download; a mismatch deletes the file and fails the download.
- `versionCode` decides whether an installed copy counts as up to date (an update shows when the installed
  one is lower). 0 or missing means "not given".
- `obbs` are moved to `Android/obb/<packageName>/` after the APK installs.

## Where things are

| Area | Code |
| --- | --- |
| Catalog model and sources | `data/` (`CatalogSource` is the plug-in point for a new kind of library) |
| Search | `search/SearchIndex.kt` |
| Resumable downloads | `download/FileDownloader.kt`, `download/DownloadService.kt` |
| Install, uninstall, game data | `install/` |
| Download-then-install pipeline | `tasks/GameTaskManager.kt` |
| Storage measuring and cleanup | `storage/StorageRepository.kt` |
| Archive mode | `archive/` (the procedure), `privileged/` (the helper connection and the fixed set of commands) |
| Screens | `ui/` |

Developers and AI agents: start with `AGENTS.md`, then `docs/ARCHITECTURE.md`.

## Known limits

- Android shows its own confirmation for every install and uninstall. A normal app cannot skip it.
- A normal uninstall deletes the game's saves. Archive mode keeps them, but it needs the helper set up
  from a PC (and again after every headset restart), it is untested on a headset, and a game's saves can
  only be restored by installing the same game, same publisher, same or newer version.
- Archiving removes the game's `Android/obb` files (they are downloaded again on restore).
- Only loose APK and OBB files are supported, not `.zip` or `.7z` archives.
- The catalog source is a link to a JSON file. Connecting a cloud folder is not built yet.
