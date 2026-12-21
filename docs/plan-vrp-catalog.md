# Plan: option A — the Rookie (VRP) catalog inside the app

Written 2026-12-20 on branch `feature/vrp-catalog` (created from `feature/updater` at `4be7325`; no
files were moved by the branch, and the working tree's existing uncommitted changes belong to other
agents — this plan adds one file and touches nothing else). Nothing is committed: this file, the
research file and the three helper scripts are all still untracked, so whichever branch is checked out
next is where they will be committed.

**Outcome.** You open the app on the headset, pick a title from the VRP list, press Download, and it
appears installed — no PC in the loop. Same for updates later.

**What is settled by measurement, and what is not.** Everything about the mirror itself is measured in
`docs/research/vrp-catalog.md` (list format, hash rule, split 7z payload, resume headers, the key, the
User-Agent rule). Two things are **not** verified and the plan is built so that each one can stop the
work early rather than derail it late:

1. **Gate 0** — can a JVM/Android library stream-decode this archive format at all, inside a Quest's
   memory (section 1). Nothing else should start before this passes.
2. **Gate D** — does the front end let OkHttp from a Quest through with the key and an allowed
   User-Agent (section 10). It let this PC through; a headset is a different client stack.

Legend as in the research file: **[C]** confirmed, **[I]** inference, **[?]** unknown.

---

## 1. Gate 0: the 7z spike — do this first, on its own

Half a day, throwaway code, no production files.

**Must prove, on a desktop JVM, against the owner's real files** (`C:\RSL\meta.7z` is 63.8 MB; a real
release volume is on the mirror at 174 MB):

- 7z container, **split volumes** (`.7z.001`, `.002`, …) opened as one stream,
- **AES-256 header + data decryption** with the archive password,
- **solid LZMA2 with a 2^26 (64 MB) decode dictionary** — this is what the operator actually packs
  with (`LZMA2:26 7zAES:19`, `Solid = +`, read from the real archive) [C],
- streaming extraction to disk (never buffering a whole entry), with per-entry progress,
- CRC verification that **fails loudly** on corruption, not silently.

**Also report, do not assume:**

- peak Java heap and peak native memory during the 64 MB-dictionary decode. A Quest gives an app a
  limited heap and a 64 MB LZMA2 dictionary is usually native, so "it works on a PC JVM with 2 GB" is
  not a pass [I]. If the library allocates the dictionary eagerly and unconditionally, that is a
  finding against it.
- wall-clock for `meta.7z` (63.8 MB in, ~57 MB out, about 2,660 entries) — this is the number that
  decides whether a catalog refresh is bearable on a headset.
- whether the library can read the **archive header** given only a seekable/random-access source, and
  from it report the file list with **uncompressed sizes** before extracting. This matters a lot
  (section 4): the list's own `Size (MB)` column is the *archive* size, so the extracted size — which
  is what the free-space check needs — has to come from the archive header or from a guess.
- whether it can open a split archive when the volumes are **not** contiguous in one file — i.e. can
  we feed it ranges over HTTP rather than downloading every volume to disk first. Nice to have, not a
  pass condition [I].

**Candidates, all to be re-checked, none trusted** [?]: `org.tukaani:xz` reads LZMA2 but not the 7z
container and not AES; Java 7-Zip-Binding (`sevenzipjbinding`) is the usual answer and needs a native
library; `xz-embedded`/`XZ for Android` variants exist. For each candidate record: latest release
date, licence, whether an arm64 Android artifact exists or must be built, and the memory numbers
above. Rule 6 of `AGENTS.md` means the chosen dependency is stated with its reason in the report.

**Stop rule:** no library passes Gate 0 inside a realistic memory budget → option A is off the table
and option B (a converter on an always-on box, no 7z in the app) becomes the plan. Say so and stop;
do not work around a failed gate by pre-extracting on a PC inside the app's job, which is option B
wearing an A costume.

### Gate 0 result — measured on this PC, 2026-12-20: **pass**

Throwaway code, nothing in `app/` touched. JDK 21 (Android Studio's JBR), `org.apache.commons:commons-compress`
1.28.0 + `org.tukaani:xz` 1.10 (both **Java 8 bytecode**, so Android-usable; Apache-2.0 and public
domain). Spike sources and jars live in `%LOCALAPPDATA%\Temp\qs-7z-spike\` (`Spike.java`, `Split.java`);
they are not part of the repo.

| Measured | Result |
| --- | --- |
| Open `C:\RSL\meta.7z`, read the encrypted header, list all entries | 2,664 entries, **215 ms, 21 MB heap** |
| Decode all of `meta.7z` (57.3 MB out: the list + 2,521 icons) | **4.7–5.3 s, 93–102 MB heap**; runs at `-Xmx96m`, fails at `-Xmx64m` |
| Extracted `VRP-GameList.txt` | **320,265 bytes — byte-for-byte the size of the copy on disk**, so the password and decode are right |
| Worst case built with `C:\RSL\7z.exe` to the operator's own settings: `LZMA2:26 7zAES:19`, `Solid = +`, `-mhe`, split `-v120m` (194 MB in, 203 MB out) | decoded in **4 s, 93 MB heap**; runs at `-Xmx96m`, fails at `-Xmx64m` |
| Volume `.001` opened alone | **fails**, `IOException: nextHeaderOffset is out of bounds` — as expected, the library has no idea volumes exist |
| `.001` + `.002` fed as one stream through a ~30-line `SeekableByteChannel` (`Split.java`) | **works**, 2,523 entries, 203,224,942 bytes out, CRC verified per entry |
| Temp-file spill by the library | **none** (measured the whole `java.io.tmpdir` before and after: 0 KB). No hidden disk peak, and no in-memory dictionary copy |
| Uncompressed sizes from the header, before extracting | **yes** — `SevenZArchiveEntry.getSize()` gave exact sizes (e.g. `random.bin` → 146,800,640) |

**So:** the memory fear was misplaced — 64 MB of dictionary costs about **93 MB of Java heap total, not
native** (`SevenZFile` always goes through XZ for Java's `LZMA2InputStream`, and Commons Compress 1.26.1+
deps are `xz 1.9` + `commons-io` + `commons-lang3`). No `sevenzipjbinding`, no native code, no `.so` to
build for arm64.

**What the spike did *not* settle, and where each one belongs:**

1. **The Quest's own heap limit** (the plan's real pass condition). ~93 MB is comfortable against any
   plausible Android `largeHeap` budget, but the number has only been measured on a PC JVM. Add to
   `docs/HEADSET-TESTING.md`: read `dalvik.vm.heapgrowthlimit` / `largeHeap` on the device and confirm a
   decode of one real release volume completes in the app.
2. **A real release volume from the mirror** — the 194 MB test archive is *this* format, produced by
   *their* `7z.exe`, but it is not *their* file. The mirror returned **403 for every path including
   `meta.7z`** for the length of the spike (a rate limit, not a bad hash — live evidence for the
   cooldown rule in section 9). Re-run against one real volume when it answers.
3. **Speed on a headset.** ~50 MB/s of output here. Anything from 2× to 5× slower on Quest 3 silicon is
   plausible; at 15 MB/s a 1 GB title unpacks in about a minute and a 34 GB title in about half an hour.
   **Estimate, not measurement** — it belongs on the headset list too.
4. **Header sizes need the whole volume set on disk.** 7z keeps its header at the *end of the last*
   volume, and `-mhe` encrypts it, so exact extracted sizes are only known once every volume is there —
   which is also why `7z l` printed nothing without `-p`. The free-space check therefore still has to
   reserve from the list's *archive* size first and can tighten to the truth at unpack time (section 4).
5. **Dependency count (rule 6) — measured, decided: two jars.** `org.apache.commons:commons-compress`
   **1.21** together with `org.tukaani:xz` needs **nothing else** and passed the whole worst case
   (split volumes through the stitched channel, AES encrypted header, solid `LZMA2:26`, CRC checked):
   203 MB out in **4 s at 73 MB peak heap** under `-Xmx128m`.
   Newer versions cost jars, not speed: **1.26.2 fails at load without `commons-io`**
   (`NoClassDefFoundError: commons/io/input/BoundedInputStream`) and **1.28 also wants `commons-lang3`**.
   So the choice is 1.21 (two jars, no transitives) or 1.26.2 (three jars) — and the only reason to pay
   for the third is upstream maintenance, since 1.21 is from 2022. Known `commons-compress` CVEs
   (`CVE-2024-26308` and the 2021 ones) are in XZ/AR/Tar readers, not the 7z path used here [?]; if the
   owner would rather not carry a 2022 jar, take 1.26.2 + `commons-io` and say so in the report.
   Either way: **no `sevenzipjbinding`, no native code**, and both licences (Apache-2.0, public domain)
   are fine. `xz` 1.10 is Java 8 bytecode, as is every `commons-compress` above.


---

## 2. Stage 1 — mirror config and request identity (small)

Everything the mirror needs is already plumbed except where it is stored.

- **Verified:** `CatalogSource.headersFor(url)` flows through `AppContainer` (`QuestShelfApp.kt:150`)
  into `GameTaskManager` (`:158`, used at `:969`) and into `FileDownloader.download(headers = …)`
  (`download/FileDownloader.kt:76`, applied at `:107`). So a VRP source can attach its headers to
  catalog **and** file downloads with no new plumbing [C].
- **New state:** `data/Settings.kt` today holds only the catalog address, "Playful messages", the
  welcome flag and last-check times. Add the mirror address, the archive password, the key, and the
  User-Agent, each with a default that is today's value so an existing install keeps working.
- **Secrets discipline.** The password and the key are secrets: same treatment rule 9 gives the ADB
  key — never logged, never in a notice, never in a task message or a screenshot. That rule is about
  the ADB key; extend it deliberately, and put it in `AGENTS.md` (section 12).
- **User-Agent must be scoped to the mirror host, not global.** OkHttp's own default is
  `okhttp/4.12.0`, which the mirror refuses [C]. Setting a blanket UA on the shared client
  (`QuestShelfApp.kt:92`) would rewrite it for every other catalog and for the owner's own server,
  which is a needless change of behaviour for everyone else. Send it from `headersFor` only for
  requests to the mirror host [I].
- **Never hard-code the host.** The owner's own saved mirror address has already died once
  (`there-is-a.vrpmonkey.help` no longer resolves) [C]. The address is a setting; the defaults are
  just defaults.
- **The mirror publishes its own address, and Rookie uses that.** Rookie refreshes
  `vrp-public.json` from **`https://vrpirates.wiki/downloads/vrp-public.json`** (seen in
  `C:\RSL\debuglog.txt`); the file itself measured **85 bytes**, two fields: `baseUri` and `password`,
  the latter the base64 password `Z0w1OVZmZ1B4b0hS`. It contains **no API key** — the key only appears
  in the client binary (`scripts/find-rsl-key.ps1`) [C]. So a one-request, 85-byte read at first run
  can fill in the base
  address and password automatically and the key stays the one field the user might have to notice.
  Whether to do that now or later is a Stage 1 call; the default fields above stand either way, and a
  fetched value must pass the same http(s) check as one typed by hand.
- Tests: settings round-trip, `headersFor` returns the key/UA only for mirror hosts, and no
  exception message or notice text contains either secret.

---

## 3. Stage 2 — the catalog source (medium)

A new `CatalogSource` implementation (`data/CatalogSource.kt:17` is the seam; `CatalogRepository.sourceFor`
is where it is wired, `data/CatalogRepository.kt:169`).

**Fetch.** `GET <base>/meta.7z` (63.8 MB today) [C]. This is not a JSON fetch, so treat it as a
download: a private temp file, `Dispatchers.IO`, cancellable, resumable if the connection drops, and
**deleted after unpack** — the app must not sit on 64 MB of archive to show a list.

**Unpack.** Only two things are wanted from the archive: `VRP-GameList.txt`, and (later, section 6)
`.meta/thumbnails`. Everything else is ignored.

**Parse** (all of this measured on the real file [C]):

- **UTF-8 with a BOM** on the first line, and the header names the columns:
  `Game Name;Release Name;Package Name;Version Code;Last Updated;Size (MB);Downloads;Rating;Rating
  Count`. **Read by header name, never by index** — Rookie's own constants disagree with the file
  past column 4 [C].
- Keep **every** release in the catalog, one entry per release, and let the UI decide what to show —
  the owner asked for two views (decision 3, section 9). The Updates page and any "is it installed"
  answer still work per **package**, taking the highest `versionCode`, so the two views cannot make an
  update appear twice.
- `id` is release-scoped and stable, so `update/DownloadFolderRecord.kt` still binds a download
  folder to one exact entry (rule 16) unchanged [I].
- `updatedAt`: the file says `2024-03-20 18:56 UTC`; `Game.updatedAt` wants `yyyy-MM-dd`, so trim.
- `size`: the column is the **archive** size in whole MB, and 57 rows are `0`, which `RemoteFile.size`
  reads as "unknown". The free-space path must cope with unknown sizes (section 4).
- The download path is `GET <base>/<md5(releaseName + "\n")>/<hash>.7z.001` [C live]. **Verified a
  second way, offline:** Rookie's own log downloads the release `BattleGlide v52+0.4.0 -VRP` as
  `:http:/fde5c156e1c0923a6d6aa230c7d82b26/`, and `md5("BattleGlide v52+0.4.0 -VRP\n")` is exactly
  that hex — so the trailing newline is part of what is hashed, and `VrpMirrorTest` pins that pair. That URL is
  built by the source, so `Game` keeps its shape: one `RemoteFile` per volume. Which raises the one
  structural decision of this stage: **volumes must be listed up front** for the download step to
  iterate them. Two ways, both honest: ask the folder listing at parse time (an HTTP request per game
  at refresh time — 2,600 requests, too many [I]), or let the download step probe `.001`, `.002`, …
  until a 404 (what QuestLoader's client does [C]). Recommend the probe, and record the volume count
  in the download folder's record so a resume never re-probes.
- Everything that comes out of the parser still goes through `sanitizeCatalog` — do not add a second
  safety net (rules §5 of `AGENTS.md`). Measured: on the owner's copy of the list the rules reject
  nothing except 20 rows sharing a download-folder name [C].

**Refresh policy.** Once a day at most, not per launch: 63.8 MB is not a background fetch.
`Settings.lastCatalogCheck` already exists for exactly this shape of decision. **The owner has
accepted the 63.8 MB fetch** (decision 1 in section 9), so no loose-list request to the operator is
needed for this plan to work — though it would still be a nice future simplification.

**Failure wording** (rules 7 and 13, and `catalogProblemText` in `data/CatalogRepository.kt:52` is
where catalog words live): the mirror refused the key; the mirror address did not resolve; the archive
did not unpack; the list had no usable rows. Each says what happened and what to do, **never** hints at
removing an installed game, and none of them quotes a password or a key.

---

## 4. Stage 3 — the unpack step inside the job (the real work)

Today a job is: prepare → download files → check the APK → install → finish (`JobStep`,
`tasks/TaskState.kt:205`, and `jobSteps()` beside it). Option A inserts **unpack** between Download and
CheckApp.

- **New `JobStep.Unpack`** plus `jobSteps()` knowing when it runs, a `stateStatus` /
  `shortTaskLabel` / `taskStatus` branch (rule 19), and no playful line on it (rule 18: it is a task
  state, and a new failure kind on it is forbidden territory).
- **New `FailureKind`s**: the archive would not open (wrong password or a moved mirror), a volume was
  missing or truncated, the CRC did not match, no space during unpack, the archive held no APK. Each
  needs wording and a test — a swallowed `runCatching` here would be rule 7 broken.
  - **As built: one kind, not five.** `FailureKind` answers one question — *can a screen offer something
    for this?* — and only `NotEnoughSpace` is branched on today (`GameActions`). No room during unpack
    reuses it, so the screen still offers the Storage page. A missing part, a CRC mismatch, an archive
    with no app and a release whose shape is unsupported are carried by their **messages**: the first
    three as `TaskState.Failed` (`Other`), the last as `Failed(blocked = true)`, because the same release
    meets the same answer again. What the five kinds were asked for is in the text, where it belongs —
    `ReleaseFormatException` for an archive that will not open, `notEnoughSpaceToUnpackText` for the
    room, and the refusal texts of `unpack/ReleaseLayout.kt` and `unpack/ReleaseInstructions.kt`.
- **Free space.** The existing reservation (`tasks/GameTaskManager.kt:671-682`,
  `update/UpdatePlanner.kt:58`) covers "rest of the download + APK copy + largest working copy +
  256 MB". Unpack needs volumes **and** extracted output on disk together, so the reservation becomes
  the larger of the two. Prefer the archive header's own uncompressed sizes over a multiplier if Gate 0
  says the library can read them; otherwise state the multiplier in code with a comment and treat
  `size == 0` rows as unknown rather than small.
  - **This is the hard limit of option A, and it is worth stating in plain terms now.** Peak disk for
    one title is roughly the archive plus what it unpacks to — measured on the owner's copy of the
    list, the median entry is 603 MB (so about 1.2 GB at the peak, easy), but the top of the list is
    serious: 188 entries are over 4 GB and the six largest are 31, 34, 34, 40, 44 and 57 GB
    (`AGENTS.md` §5's free-space refusal is what protects the user here, not a later failure). For the
    57 GB title the peak is about 115 GB, which **no Quest has**: that game cannot be installed this
    way, and the app must say so *before* downloading 57 GB, not after 30 GB have arrived. The message
    is a `NotEnoughSpace` failure, worded with the number it wanted and the number it had (rules 7 and
    19), and it must not suggest removing anything (rule 13). A future "extract volume by volume, then
    delete it" refinement could lower the peak, but that is a new delete rule and out of scope here
    (section 12).
  - **As built: measured, not multiplied — and said as late as it can be known.** The header's own
    uncompressed sizes are used (`unpack/ReleaseArchive.kt` reads them without unpacking), so no
    multiplier is in the code. But the list gives only the *archive's* size, so the room for the output
    can only be checked once the archive is on the headset: a title whose contents will not fit fails
    **after** its download, with `tasks.JobMessages.notEnoughSpaceToUnpackText` — nothing installed,
    nothing deleted, the archive kept, so freeing space does not mean fetching the game again. Refusing
    the 57 GB title *before* downloading it would mean reading its header over a `Range` request first:
    a measured question, not a coded one (the mirror answers `Range`; nobody has read a huge title's
    header from a headset). A multiplier was rejected on purpose — these archives hold
    already-compressed OBBs, so real ratios sit near 1.1–1.5 and a 2× floor would refuse games that fit.
- **Where the output goes.** Extract into the game's download folder, then hand the APK and OBB to the
  **existing** placement code: `install/ApkInstaller.kt` and `install/ObbInstaller.kt` (atomic
  `.tmp` + rename) stay the only ways a file reaches Android. That keeps rule 15 intact: no new way to
  delete game data, because the extracted OBB is placed, not swapped in by a new path.
  - **As built, with two consequences worth naming.** The unpacked files go into the game's download
    folder under the release's own names, each checked by `SafePaths.isSingleSegment` and refused if it
    collides with one of the archive's own part names, or if a **game-data** name is one the catalog's
    file-name rules would clean (`RemoteFile.fileName`) — a game looks its data up by name, so renaming it
    silently would break the game it just installed (`tasks/GameTaskManager.unpackRelease`) — writing
    the app must not overwrite bytes that are still being read. So: the Storage page counts a packed
    game's folder as roughly *twice* the game's size while it installs (they are downloaded bytes, which
    is honest, and they go with the folder when the job finishes), and a paused packed download shows its
    size with **no total**, because `stateFromDisk` cannot know the other parts without asking the mirror
    — "1.2 GB" is true where "1.2 GB of 4 GB" would be a guess.
- **What the volumes are.** They are the **download itself** — the `.7z.001` files in the game's
  download folder — not the APK. Unpack has already handed the APK to the installer and copied the
  OBB into `Android/obb`, so deleting the volumes afterwards **cannot affect the installed game**; the
  only thing lost is the ability to install that same release again without re-downloading it (an
  interrupted download is a separate matter — the `.part` rules in `download/FileDownloader.kt` already
  handle resume, and "Delete download" already asks first, rule 20). Keeping them costs roughly the
  game's own size, forever, and helps again only for a reinstall of the *same* release: every update is
  a different hash and so a different folder. The owner's own Rookie is set to
  `"DeleteAllAfterInstall": true`, which is what most people want. **Open question 2** below.
  Two behaviours to decide with it: what Pause and what Cancel do with partly-downloaded volumes.
- **Deleting the volumes after success (decision 2: delete).** The rules for it, since an automatic
  delete is exactly the kind of thing this project argues about:
  - Only after the install is **confirmed** — the same moment `TaskState` reaches its done state.
    Never after a failure, and never after a block (`Failed(blocked = true)`), because those are the
    cases where keeping the files is the whole point.
  - What goes: this game's download folder — the archive volumes and the extracted working copy.
    Nothing under `Android/obb`, nothing in the app's private state (the install record, the folder
    record) and nothing the ledger reads. Rule 15 is not touched: this is not game data.
  - **Rule 20 tension, stated rather than glossed.** Rule 20 says every delete asks first. Here the
    confirmation is the setting the owner turned on; a dialog after every install for something the
    user configured would be noise. The honest part is the *result*: the success line says what was
    removed and how much — "Installed · 174 MB of archives removed" — so nothing vanishes silently.
    **`AGENTS.md` rule 20's wording should be amended in the same change** to carve out a delete the
    user enabled in Settings (section 12).
  - **Pause** keeps everything (that is what resume needs). **Cancel / Delete download** is unchanged:
    the existing dialog from `deleteDownloadText`, with "Pause instead" (rule 20).
  - Consequence to expect, not a bug: after a successful install the game goes back to "not
    downloaded", so there is no "already downloaded — install it now" offer for this source. The
    Downloads page and the row status must say that plainly (rule 19, `ui/TaskText.kt` /
    `ui/ScreenText.kt`).
  - Tests: success deletes; a blocked install does not; a failed install does not; and a delete that
    itself fails becomes a notice, never a swallowed `runCatching` (rule 7).
  - A Settings switch (**"Delete game archives after install"**, default on) keeps the other behaviour
    available without a code change, which is also what makes the deletion testable in both positions.
    - **As built, so far: the delete, without the switch.** `finish()` already deletes the download
      folder when a job ends — for every source, inside `NonCancellable`, with a notice when it fails —
      so the decision above cost nothing to honour and asked nothing of rule 20: nothing new is deleted,
      and the archive goes with the folder it was downloaded into. A refusal and a no-room failure keep
      it, which is what the "kept" wording promises. The switch (keeping the folder on purpose) is
      **not** built: it is a Settings addition with wording of its own, and belongs with the owner's
      call rather than smuggled in beside a job step.
- **Pre-install checks still apply.** `update/ApkCheck.kt` runs on the **extracted** APK: package and
  version code checks work; the publisher-key comparison has nothing to compare, because the list has
  no developer — it must fall through to Android exactly as it does today for an unreadable key, and a
  test should pin that it never *blocks* on absence of data.
  - **As built:** `runPipeline` hands `checkDownloadedApk` the unpacked file (`contents.apks.first()`),
    and `UpdatePipelineTest.aReleaseIsUnpackedIntoItsFolderAndItsGameDataIsPlacedLikeAnyOther` pins that
    the extracted app — not the archive part — is what reaches the installer.
- **Progress.** A 174 MB archive unpacking with no bar looks like a hang, and the audit already lists
  "measured bars for the long silent steps" as a must. Unpack progress from the entry count or the
  uncompressed bytes, not a spinner.
  - **As built:** the uncompressed bytes, from the header (`TaskState.Unpacking(doneBytes, totalBytes)`),
    and a busy bar when the header gives no total. One honesty note for whoever sees a strange bar on a
    headset: a job that resumes a partly-unpacked release leaves the files it already wrote whole, so the
    bar counts them when the archive is read *past* them, and can step rather than climb. Whether that
    reads well is a device question (`docs/HEADSET-TESTING.md`), not something a PC can tell anyone.

---

## 5. Stage 4 — updates, the ledger, and the honest sentence

- Updates stay version-code driven and the list supplies it, so `update/Updates.kt` and the ledger are
  untouched [C].
- **The sentence that must not be promised away:** an update can no longer skip an unchanged OBB,
  because the OBB only exists after unpacking the whole archive. `docs/research/game-updates.md`
  section 2's "typical update = download the APK only" does not hold for this source, and per rule 10
  the UI must not promise better than what happens. Say "re-downloads the game data" in the update
  confirmation.
- 20 rows of the list share a download folder with another row (`safeId` collision) and 57 have no
  size; both are silently survivable, but the counts should be logged once per refresh to a
  developer-visible place only — not a notice, and definitely not a playful line.

---

## 6. Stage 5 — icons, and the one seam it needs

The thumbnails (2,521 JPGs) are inside `meta.7z` and are **not** served as files (`/.meta/…` answers
404) [C]. And `sanitizeCatalog` deliberately drops any picture address that is not http(s)
(`data/CatalogSource.kt:69`) — so an extracted local file **cannot** travel as `Game.iconUrl` without
weakening that check, which rule §5 forbids doing casually.

**The owner wants icons in the first cut (decision 4), so the seam is in scope.** Its smallest honest
shape: unpack `.meta/thumbnails/<package>.jpg` into the app's cache during the catalog refresh, and
add one lookup — `iconFileFor(packageName): File?` — to `AppServices`, with its twin in
`screenshots/FakeServices.kt` in the same change (rule 4). The package name is already validated by
`PackageNames.isValid` before it is ever used as a file name, and the lookup goes through
`SafePaths.childOf` like every other name that becomes a path; the image loader is handed a file the
app itself wrote, never an address from the catalog. Screens then show nothing for the few dozen
packages with no thumbnail rather than a broken placeholder.

The one thing **not** to do is relax `sanitizeCatalog` to let `file:` addresses through: that check
exists so the loader cannot open private files or another app's data, and loosening it to save one
lookup would be exactly the kind of input-safety weakening rule §5 warns about.

---

## 7. Settings screen and wording

A "Rookie mirror" block on `ui/SettingsScreen.kt`: address, key, archive password, User-Agent, "last
refresh", the **"Delete game archives after install"** switch (decision 2), and a "Check now" action.
Password and key fields must not echo into any notice, and the screen already has an idiom for problems
(a `Banner` or `Notices`), which is what failures use (rule 7). No new permission, no new manifest
entry (rule 17) — this is still one HTTPS origin, the same as the catalog URL today.

---

## 8. Tests (the definition-of-done list this will be judged against)

MockWebServer is already a test dependency, so a fake mirror is available and the whole thing is
testable on a PC.

- **Parser:** the header-name rule, a BOM, a trailing CRLF, a bad package name, a blank title, a
  non-numeric version code, an out-of-range `Size`, several releases of one package, and two rows whose
  `safeId` collides.
- **Hash rule:** `md5(releaseName + "\n")` against a value taken from the real mirror, so a future
  refactor cannot silently change it.
- **Unpack:** a tiny fixture archive built with `7z.exe` (present at `C:\RSL\7z.exe`) containing a
  fake list, one AES-encrypted and one plain, one split into volumes, one with a deliberate CRC
  break, one holding no APK. Keep the fixtures small and in `app/src/test/resources`; note their
  licence in the report.
- **Order and failure placement:** `UpdatePipelineTest` gains a case for "unpack runs after the last
  volume and before the APK check" and one case per new failure kind at that step; `TaskPhasesTest`
  gains the entry/exit of the new step (rule 5).
- **Free space:** unknown sizes, and the "enough for the volumes but not for the extracted tree"
  case, which must refuse **before** downloading.
- **Headers:** the key and User-Agent go to mirror hosts only, and no logged message or `TaskState`
  text contains a secret.
- **Two views:** a catalog with two releases of one package shows both in All releases and only the
  newer in Newest; the Updates page shows one row either way; and a row whose release is **older** than
  the installed version is marked as such before Download (the three status cases of section 9,
  decision 3), with the refusal wording checked for rule 13 — no hint of removing the installed game.
- **Screens:** anything new the Settings screen reads goes into `AppServices` **and**
  `screenshots/FakeServices.kt` in the same change (rule 4), and screenshots get re-rendered and
  looked at (rule 3).

---

## 9. Decisions

Taken by the owner on 2026-12-20.

1. **The 63.8 MB refresh: accepted.** No request to the operator is needed for the plan to work.
2. **After a successful install, delete the downloaded archives. Decided.** With the Settings switch to
   keep them, and the full set of rules (what is deleted, when it is not, the rule 20 carve-out it
   needs) written into section 4 so Stage 3 cannot invent them later.
3. **Two views of the library — the full specification of this one, because it is now a UI feature and
   not a parser rule:**
   - The catalog keeps **every release** (2,649 rows; 56 packages have more than one, up to 8).
   - The Library page gets one control with two modes — **Newest** (default, one row per package, the
     highest version code) and **All releases**. A filter on the existing list, not two catalogs and
     not two `Catalog` objects: one `Catalog`, one `SearchIndex`, one list of tasks.
   - Words for the control and for the two modes come from a pure function next to the other page
     wording (`ui/ScreenText.kt`, rule 19) with a test, and the mode is remembered in `Settings`
     alongside the other display preferences.
   - **Statuses stay per package.** A release row for a package that is installed needs its own honest
     label, and there are three cases, not two: this release **is** the installed version; the
     installed version is **newer** (so this row is an older release, not an update); the installed
     version is older (an update). Existing status words must not be stretched to cover the middle
     case — a new branch in `statusOf` (`ui/Common.kt`) with a test.
   - **Installing an older release over a newer install will be refused**, by Android and by
     `update/ApkCheck.kt:58-71`, which already blocks an older version code. Rule 13 applies exactly
     here: the message says Android refused it, that nothing changed, and that the installed game and
     its saves are untouched. "Removing the installed game would let this in" may be **stated as a
     fact with its cost**; it may not be offered as the fix. The All-releases view should mark a row
     that is older than what is installed **before** Download is pressed, not after the failure.
   - The Updates page keeps showing newest-per-package rows only, whatever the Library is showing,
     and "Update all" is unaffected (`update/Updates.kt:37`).
   - Screenshots for both modes, and `FakeServices` for anything new the screen reads (rules 3, 4).
   - Cost: about half a day on top of Stage 2, plus the status-label test. It does **not** change the
     job, the folder rules or the download format.
4. **Icons in the first cut: yes** — so the cache seam in section 6 is in scope.
5. **Bandwidth etiquette: decided — "whatever is safest for us", so all of it, and it is binding
   rather than a nice-to-have.** The reasoning for the owner is the one line at the end of this item:
   the risk is not slow downloads, it is the operator blocking the app. Concretely:
   - **One download at a time: no change.** `tasks/GameTaskManager.kt:193` already holds
     `downloadSlot = Semaphore(1)`, so even "Update all" fetches one file at a time. This is the
     biggest courtesy on a one-person server and it is already the behaviour.
   - **A mirror cooldown on 403 and 429** (and on a host that will not resolve, which is what a moved
     mirror looks like): the first refusal puts the mirror on a **60-second** pause, each further
     one doubles it up to a **30-minute** cap, and a success clears it — the shape Rookie documents for
     its "Public (paused)" state since 3.5 [C]. While paused, the app says so in one plain line and
     stops asking, instead of burning five retries per file per game. `RETRY_DELAY_MS`/`MAX_RETRIES`
     (`tasks/GameTaskManager.kt:1610-1611`) stay as they are for ordinary network failures; the
     cooldown is a separate, longer thing, and honours `Retry-After` if the mirror ever sends one.
   - **Never re-fetch what has not changed:** `meta.7z` at most once a day, the volume count of a
     release remembered with its download folder, and no probe on an app start that already has a
     catalog.
   - **Visible, not playful, and not a mystery.** The cooldown state gets one honest line (rule 19) and
     is not a playful surface (rule 18); the Settings "Check now" action ignores the once-a-day rule
     but **not** an active cooldown — a person pressing it twice should not turn politeness back into a
     burst. Failure wording follows rule 13: the mirror refused or is pacing us, nothing was changed,
     installed games and saves are untouched.
   - Why bother at all: the mirror is one person's bandwidth, paid for by donations and a VIP tier, and
     it already gates on a key and a user-agent. The failure mode of being inconsiderate is not slow
     downloads — it is the operator blocking this client, after which the app shows an empty library
     and no code change of ours fixes it. The realistic worst case for a single user is an "Update all"
     of ten titles at ~2 GB each; that is 20 GB in one sitting from a home line either way, so pacing
     costs the owner nothing.

## 9A. What is open now

All five decisions in section 9 are taken. **Gate 0 has been run and passed** (section 1); what is left
open is technical, not procedural:

- **The dependency count** (rule 6) is measured and has a recommendation: `commons-compress` 1.21 +
  `xz` 1.10, two jars, no transitives (section 1). Only the "carry a 2022 jar or pay for `commons-io`"
  preference is the owner's; everything else is decided.
- **Two headset measurements the PC cannot make** — the device heap limit, and unpack speed (both now on
  the headset list). Gate D (does a Quest's OkHttp pass the Cloudflare rule?) still waits for a build.
- **One re-run against a real mirror volume** once the 403 rate limit lifts.

Two consequences of these decisions are for whoever writes Stage 3, not for the owner, and both are
written where they will be read: the rule 20 carve-out for the enabled auto-delete (section 4) and the
one plain line the cooldown needs (section 9, decision 5).

---

## 10. Risks, and the earliest sign of each

| Risk | Earliest sign | Mitigation already in the plan |
| --- | --- | --- |
| No 7z library fits a Quest's memory | Gate 0 peak-memory number | Gate 0 runs first and can cancel the whole plan |
| The front end refuses a Quest (not just a PC) | first device run, or the probe from the headset's network | Gate D, run as soon as a build exists, before Stage 3 is finished |
| The key rotates (RSL 3.5 moved to short-lived keys at `POST /key`) | 403 JSON from the origin | key is a setting, not a constant; failure text names the key, not "no games" |
| The mirror moves host again | DNS failure at refresh | address is a setting; the error names the address problem |
| A big archive fills the storage | failure at unpack, not at install | reservation computed up front, refused before download |
| The community mirror objects to the load | 429s | pacing is already one-at-a-time; a 403/429 cooldown is decided (decision 5) |
| The list changes columns | rows start dropping at parse time | parse by header name; a parser test on a fixture of the real header |

---

## 11. Order and rough size

| Step | Size | Depends on |
| --- | --- | --- |
| Gate 0 spike | half a day | — |
| Stage 1 config + headers | half a day | Gate 0 (not really — can overlap) |
| Stage 2 catalog source | 1–1.5 days | Stage 1 |
| Stage 6 two library views (specified in section 9, decision 3) | half a day | Stage 2 |
| Stage 3 unpack in the job | 2–3 days | Gate 0 |
| Stage 4 update wording + checks | half a day | Stage 3 |
| Stage 5 icons | half a day | Stage 2 |
| Settings screen | half a day | Stage 1 |
| Tests throughout | included above | — |

Roughly **1.5–2 weeks** of focused work, with Gate 0 deciding within half a day whether it is worth
starting at all. Stages 1, 2 and 5 land without touching the job, so useful, invisible-so-far progress
is possible while Stage 3 is still being argued about.

## 12. Out of scope, and hand-offs

- **This plan adds no file outside `docs/`.** The five documents (`AGENTS.md`, `CLAUDE.md`,
  `README.md`, `docs/ARCHITECTURE.md`, `docs/HEADSET-TESTING.md`) are the documentation agent's
  territory (`AGENTS.md` §9.5) and are **not** edited here. When Stage 1 lands, three things need a
  docs change in the same commit as that code: the secrets rule extended beyond the ADB key, the new
  task step in `AGENTS.md`'s task-state list, and the mirror's on-device unknowns added to
  `docs/HEADSET-TESTING.md` (Range against the real server, unpack on device, the 64 MB-dictionary
  decode, the front-end rule for OkHttp).
- `AGENTS.md` §1's "the game library source is deliberately not built" bullet, and the
  pirated-sources rule that is currently deleted only in a working copy (research file section 8), both
  want a deliberate decision recorded — this plan is the reason, but I have not written it. Nor has the
  owner's waiver of the pirated-sources rule been recorded anywhere but in conversation.
- **Rule 20's wording** needs the carve-out described in section 4 (a delete the user enabled in
  Settings), or the first reader of Stage 3 will report it as a violation.
- Out of scope entirely: silent installs, background or scheduled refreshes, delta/patch downloads,
  a local mirror of the VRP files, and any change to how archive mode works.

---

## 13. Built so far

**Where this work lives:** a separate worktree, `E:\LLM testing\qs-vrp-wt`, on branch
`vrp-catalog-impl` off `4be7325`. Reason, recorded because it is not obvious: the main checkout's
files are an **older snapshot than its own HEAD** (about 4,800 lines fewer, 112 tracked files, no
deletions, matching no commit), and that snapshot does not compile against its own tests
(`private class JobGate` in `tasks/GameTaskManager.kt` versus a test that needs `internal`). The plan
and the research file were copied in here; the main checkout was left untouched for the owner.

**Stage 1 — done: `data/VrpMirror.kt`** (+ `VrpMirrorTest.kt`). The mirror's request identity and its
address rule, as pure Kotlin with no Android imports: `headersFor` (key + User-Agent, and **only** for
the mirror's own host), `folderHash` (the newline included, UTF-8), `volumeUrl` (three-digit volumes,
1..999), and `passwordFromConfig` (base64 from the published config, decoded exactly once, printable
ASCII only). Defaults — today's address, key and User-Agent — sit in one companion object and are
constructor arguments, because all three rot.

Two deliberate deviations from section 2, both to keep a rule intact:

- **No Settings fields and no UI yet.** A setting nothing reads is the placeholder rule 5 forbids, so
  the fields arrive in Stage 2 together with the source that reads them. `VrpMirror` is built from
  plain values in the meantime.
- **No new dependency yet.** The two jars from section 1 are needed by the *unpacker* (Stage 3), not
  by this stage; adding them now would be a rule 6 change with no reason attached to it.

Still owed by Stage 1's idea, and not forgotten: the mirror **may** answer from a different host on a
redirect, which `headersFor` deliberately refuses to send a key to. That is a measured-behaviour
question for the first real run (Gate D), not a guess to code around now.

---

## 14. Where this stands (2026-12-21)

The sections above are the plan as written, stage by stage, and are **not kept up to date**; this
section is the current state, and `git log` on this branch is the detail. Everything here is PC-tested
only — and section 14 was written before the mirror had answered a Quest 3 at all. **Section 15 is
what has since been measured on a headset**, including one release installed and played.

Built, tested and committed on `vrp-catalog-impl` (14 commits over `4be7325`):

| Stage | What it gives | Files |
| --- | --- | --- |
| 0 | Gate 0 passed: the mirror's format decodes inside a realistic Quest memory budget | measurements in sections 1-2 |
| 1 | the mirror's request identity and its address rule | `data/VrpMirror.kt` |
| 2 | the list read out of `meta.7z`, the switch that picks it, the settings it reads | `data/VrpList.kt`, `data/VrpCatalogSource.kt`, `Settings`, `CatalogRepository.sourceFor`, `ui/SettingsScreen.kt` |
| 3 | how many parts a release has, a job that downloads every part, the parts read as one archive, what a release means, `install.txt` read as requests, its contents read from the header, **and the job step that unpacks it** | `data/VrpVolumes.kt`, `CatalogSource.volumesOf` + `releasePasswordOf` + `headersFor`, `GameTaskManager.partsOf` + `unpackRelease`, `unpack/VolumeChannel.kt`, `unpack/ReleaseUnpacker.kt`, `unpack/ReleaseArchive.kt`, `unpack/ReleaseLayout.kt`, `unpack/ReleaseInstructions.kt` |

**So a mirror release can now be installed**, end to end in the code: parts downloaded, unpacked into
the game's download folder, the app checked and installed, its game data placed by `ObbInstaller`, the
archive deleted with the folder. `TaskState.Unpacking` / `JobStep.Unpack` is the new step, and
`AGENTS.md` rule 21 is its contract. What is *not* built is nothing structural: the "keep the downloaded
archive" switch (section 4, decision 2) was left for the owner to ask for, since the delete it declines
is the one the job already does for every source.

**Open questions that need the mirror, not more code:**

- Which commands really appear in `install.txt`. The accepted subset is matched to the Windows client's
  own rules, not to a real sheet; if a real one uses something outside it, the release is refused today.
- How many releases carry `install.txt`, `Android/data` save data, or a nested `.7z` — all three are
  refused whole today. Sampling needs about 2 MB per release (the table of contents is at the end of a
  `7z`, and the mirror answers `Range`), not the whole game. The tool for that is
  `scripts/vrp-toc.java`: it reads one release's contents list over HTTP range requests and prints
  entry names, sizes, the uncompressed total, and whether a sheet / save data / nested archive is
  there. It re-implements the mirror's address rule and identity (as `data/VrpMirror.kt` does) and is
  verified offline against both `7z` fixtures, over files and over a range-answering local server —
  which produced the same entry list both ways. What it has never done is reach the mirror: from this
  PC the mirror answers 403, so the survey still has not run.
- Whether the mirror will answer QuestShelf at all. Measured on 2026-12-21, on a Quest 3 and on this
  PC in the same minutes: the headset's request goes out and is acknowledged, and nothing answers; this
  PC gets Cloudflare's block page. Ruled out by measurement, not by theory — **not the address** (it is
  the `baseUri` in the user's own `public.json`), **not the password** (same file), **not the key** (the
  only 64-hex string in the installed `AndroidSideloader.exe` is the one `data/VrpMirror.kt` sends), and
  **not the IP** (Rookie fetched `meta.7z` successfully from this machine while our requests were
  refused). **Solved a few minutes later, and it is the client: HTTP/2.** In the same minute, from the
  same address with the same key — rclone (Go, negotiates h2) returned `66924884` bytes, and
  `scripts/vrp-probe-okhttp.java`, which is OkHttp 4.12 with the app's own headers and defaults, returned
  `206 protocol=h2`; while `curl` on HTTP/1.1 and `java.net.http` pinned to HTTP/1.1 were both refused
  with the Cloudflare page. The only thing that changed between refused and served was whether `h2` was
  offered in ALPN. `scripts/vrp-probe-jvm.java` (HTTP/1.1, refused) and its HTTP/2 variant (206) are the
  pair that proves it. And the older rules still hold — the same probe, still on h2, with OkHttp's own
  `okhttp/4.12.0` User-Agent was refused, and so was a request with no key at all. The mirror therefore
  wants **three things at once: a valid key, a `rclone/...` User-Agent, and `h2` in ALPN.** QuestShelf
  sends the first two already (`data/VrpMirror.kt`), so the third is the whole remaining question.
- **The one thing still unknown, and it is a device question:** whether OkHttp on Quest 3 offers `h2`.
  Android has had ALPN since API 24, so it probably does — and if it does, the app already works and the
  headset's refusal was the HTTP/1.1 fallback or something beside it. If the device turns out to offer
  only HTTP/1.1 the ways forward are: a Conscrypt dependency (a new dependency, so the owner's call —
  rule 6), asking the mirror's operator to allow HTTP/1.1 too, or leaving the refusal message as the
  answer. Nobody should guess which: one load on a headset says which world we are in.
- What unpacking costs on a Quest: time, and the heap a solid LZMA2 + AES decode needs at the mirror's
  dictionary size. Measured on a PC JVM only (`docs/HEADSET-TESTING.md` A10).

**Traps already paid for, so nobody pays twice:**

- `Game.apks` means "the APK set to hand to Android". Split archive parts are a separate download list
  (`extraPartsOf`); merging them into `apks` hands the installer three files.
- OkHttp reports **no body length for a `HEAD`** — read `Content-Length`.
- **A nearly full `C:` makes task tests fail, and it looks like a code regression.** The task tests
  download into the system temp folder, and `GameTaskManager` refuses a download whose reservation
  (the rest of the file, the APK copy, the working copy, 256 MB) will not fit — so with a couple of
  hundred MB left on the volume the job is refused before it asks the server anything, and ~34 tests
  in `GameTaskManagerTest`/`PipelineSafetyTest`/`TaskPhasesTest` fail on an assertion that the server
  was never asked. Measured 2026-12-21: the same tree went from 933 green to 34 red with no source
  change, then went green again (936) with the tests' temp moved to another volume by a
  command-line property (`JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=E:/qs-tmp`, `JAVA_HOME` still the JBR —
  forgetting that second variable drops Gradle to system Java 8 and looks like a different failure).
  Nothing was edited in the build and no test was skipped: the cure is room on the volume (rule 3).
- **The mirror refuses bursts.** Rookie's own release notes say it now paces mirror requests — one
  minute after an error, growing to thirty — "instead of retrying in a burst". A script that polled
  every two minutes kept itself blocked for an hour. One request, then back off; `scripts/vrp-survey.sh`
  does this (`WAITS="60 180 600 1800"`). The app is already polite (nothing retries a list load by
  itself), and should stay that way.
- **Rookie is not a plain HTTP client.** It drives `rclone` (v1.72.1 for 3.4, 1.76.0 for the 3.5 beta)
  with the `:http:` backend, and `MainForm.PublicMirrorExtraArgs` in the client's own source is exactly
  `--tpslimit 1.0 --tpslimit-burst 3 --header "X-API-Key: <key>"` — one transfer per second, and **no
  User-Agent of its own**: rclone's default is what the mirror sees. The key is embedded at build time
  as `API_KEY` metadata (`3.4`'s release note is literally "Feat: Add api key header support"), so
  reading it out of the installed `.exe` is legitimate — it is the only 64-hex string in there.
- **The mirror's guard looks at the negotiation, not the identity: no `h2`, no answer.** Before this was
  known, the same request was refused for an hour and the natural conclusion was a rate penalty; the
  cost of that was an hour of waiting and a pacing theory that was only half right. Ask "which protocol
  did I offer?" before "am I being rate limited?" — and print the protocol in any probe (`scripts/`
  has two that do).
- The mirror's two 403s mean different things: a body of `Invalid API key` is the key, while
  Cloudflare's `Sorry, you have been blocked` page is the device or the request rate and the key is
  fine. The same status, opposite advice — `data/VrpCatalogSource.kt` `answerProblem` hedges for both.
- A second `SevenZFile` over the *same* seekable channel does not rewind it: the header walk leaves the
  position part way through and the next reader fails with `Bad 7z signature`. `ReleaseArchive.open`
  builds a fresh `VolumeChannel` per open, which is why the app never sees this; a throwaway tool that
  reused one did.
- The `7z` class this project compiles against has **no `builder()`** (constructor only) and its CRC
  accessor is **signed**, so compare masked to 32 bits.
- Android's platform jar carries a partial `org.apache.commons.compress`; a missing dependency shows up
  as `Unresolved reference`, not as a missing class.
- A `7z` header is cheap and its bytes are not: `SevenZFile.entries` gives names and sizes from the end
  of the archive without unpacking, but reaching one entry's content in a *solid* block means reading
  past everything before it. That is why `ReleaseArchive` reads the header first and opens the archive
  again only when a sheet is there to read.
- Tests can build archives with `SevenZOutputFile` (plain, single-part, and the password is ignored when
  nothing is encrypted) — fine for questions about the job's decisions, never for questions about split,
  solid or CRC behaviour, which need the real fixtures in `app/src/test/resources/vrp/`.
- A progress callback that is not `suspend` cannot notice a stop: capture `currentCoroutineContext().job`
  and call `ensureActive()` on it, or Pause waits for a multi-gigabyte loop to finish on its own.
- A `git checkout` of a file with uncommitted work reverts it to the commit, not to the state you
  verified. Two slices lost a cycle to that.

## 15. The first headset sessions (2026-12-21)

The mirror now works on a Quest 3, and one release went all the way: **downloaded, unpacked,
installed and played**. `com.ZynkSoftware.SecondsMatter` version 3, from the row
`10 Seconds;10 Seconds v3+1.0 -VRP v76;…;107` — installed 15:32:06, its record in
`files/updates/installed.json`, its download folder cleaned, no OBB placed (that release carries
none). Three things were learned the hard way, and each is now a test:

1. **The mirror guards its release files exactly as it guards `meta.7z`** — key, `rclone` User-Agent
   and HTTP/2, all three, on every request. The list load sent them; a download did not, because
   `VrpCatalogSource` had no `headersFor`, so the first attempt ended in `403` and the app's generic
   wording guessed "it may need a sign-in". Fixed by the source handing the job the same identity,
   for the mirror's own host only, so a key never travels to a server a catalog mentions elsewhere.
2. **The list's `Size (MB)` is not the size of the file on the server.** Measured on that row:
   `.001` is 95,783,841 bytes (`HEAD` says so; a one-byte range confirms the total) and `.002` is `404`
   — a *single*-volume release whose list figure is 107. What the column measures is unproven
   (its installed size is the likely answer); what matters is that it can never be a promise, because
   `download/FileDownloader.kt` holds a stated size to the byte. The job therefore now takes **all**
   of a release's files, first part included, from the source's answer: `GameTaskManager.partsOf`
   replaced `extraPartsOf`, and `VrpCatalogSource` no longer lets the first part inherit the archive's
   figure — a part whose length the mirror does not state is unknown (`0`), never a guess. Sizes for
   the room check, the progress totals and the resume rules are the mirror's byte counts; the rounded
   figure stays on the library row.
3. **A release can be one volume.** Every mirror address ends `.7z.001` whether or not there is a
   `.002`, so the probe is what tells the two apart. Two empty folders from the attempts before the
   fix (`WobblyKnightMaster_119-…`, `siege.metaquest_13-…`) show a refused file leaves nothing behind
   but its folder.

The list itself measured on the headset: 66,924,884 bytes in about 30 s over Wi-Fi, peak heap about
113 MB of the Quest 3's 256 MB growth limit, `vrp_catalog_cache.json` 1,061,950 bytes afterwards.
The 107 MB release downloaded and unpacked inside the same budget, unnoticed — but that was one
title, not a 6 GB one; the memory question for a large solid archive is still open (section 10).

Still open after these sessions: `scripts/vrp-toc.java` still pinning HTTP/1.1 (it would now be
refused), and the list fetched again on every start instead of revalidated.

## 16. Covers and notes, taken in the same pass (2026-12-21)

What else the archive carries, measured on the live mirror and counted from its own listing:

| Entry | Count | Bytes | What it is |
| --- | --- | --- | --- |
| `.meta/thumbnails/<package>.jpg` | 2,984 | 65.5 MB | cover art; matches 2,974 of the list's 3,055 packages (97%) |
| `.meta/notes/<release name>.txt` | 458 | 35,778 | the per-release text the Windows client shows (9-169 bytes: one-liners) |
| `.meta/nouns/whitelist.txt`, `blacklist.txt` | 2 | 0.5 MB | word lists for whoever uploads; nothing per game |
| `.meta/upload.config` | 1 | small | the same |

**There is no description anywhere in the archive, and no JSON.** The list's nine columns are Game Name,
Release Name, Package Name, Version Code, Last Updated, Size (MB), Downloads, Rating, Rating Count. That
the client's text panel is the note file is not a guess: its own code reads
`Path.Combine(NotesFolder, $"{releaseName}.txt")` into `notesRichTextBox`. So "the game descriptions"
means, on this mirror, those 458 notes — about one release in seven. A real description needs a source
the mirror does not have, which is the owner's decision and not this file's.

Built on `vrp-catalog-impl`, in one pass over the archive (`data/Thumbnails.kt`,
`VrpCatalogSource.readExtras`, `ui/Common.kt` `GameArt`):

- Covers are written to `ThumbnailCache` in the app's **cache** folder (every one can be fetched again)
  and looked up **by package name**, never put in `Game.iconUrl`: `sanitizeCatalog` refuses a picture
  address that is not http(s), and that rule stays exactly as it was.
- A cover is written as `<package>.jpg.part` and moved in one rename, so the image loader is never handed
  half a JPEG, and a name that is not a package name never becomes a path.
- A cover already on disk at the size the archive states is **not** written again, so a load of an
  unchanged mirror writes nothing. `GameList.txt` is the archive's last entry, so by the time the list is
  read every cover has already streamed past: taking them costs writes, not decoding.
- Notes are held in memory (35 KB) and become the entry's `description`, which the detail page already
  shows under "About" when there is one.
- A test fixture (`app/src/test/resources/vrp/meta-shape.7z`) is the mirror's shape in miniature: solid
  LZMA2, encrypted header, backslash-separated entry names, list last, covers, notes and a name that is
  not a package.

Not built, on purpose: any pruning of covers that leave the list (they are cache, and Android takes the
folder when it needs the room), and descriptions from anywhere else. **What has not been seen is the
thing itself: no human has looked at a cover on a headset** (`docs/HEADSET-TESTING.md` A9b).

## 17. A release build to hand out (2026-12-21)

The app is worth giving to somebody now that a real game installs from the mirror, and a debug APK is a
rude thing to ask a friend to download. `buildTypes.release` therefore shrinks: **42.8 MB debug → 3.2 MB
release**, signed with a key of the project's own. R8 ships with AGP, so this added no dependency.

One thing R8 would have broken silently, and this is the finding worth keeping:

- OkHttp chooses its platform integration with `Class.forName("okhttp3.internal.platform.…")`. Shrunk,
  those classes are renamed (measured in `app/build/outputs/mapping/release/mapping.txt`:
  `Android10Platform -> f4`), the lookup fails, and OkHttp quietly falls back without Android's TLS and
  ALPN handling. This mirror **answers 403 to HTTP/1.1** (section 12), so the failure would have looked
  like a dead mirror, on the one path the whole app is for. `app/proguard-rules.pro` keeps
  `okhttp3.internal.platform.**`; the APK grew 16 KB. OkHttp's own shipped rules only `-dontwarn` them.
- What did *not* need help: `kotlinx-serialization`, which the catalog cache, the ledger and the install
  and archive records all run on. Its own R8 rules are in the merged set (`configuration.txt` shows
  `kotlinx-serialization-common.pro`), so the generated serializers work renamed. This was checked on the
  built mapping file rather than assumed, because a renamed serializer would only show up as a cache that
  never loads.
- `commons-compress`, `xz` and `dadb` ship no rules and need none here: the 7z path is called directly and
  looks nothing up by name.

The key lives outside git: `keystore/questshelf-release.keystore`, with the four `questshelf.*`
properties in `local.properties` (also ignored). It is PKCS12, whose key password is its store password.
Losing it means every installed copy has to be uninstalled and reinstalled, so it is backed up outside
the project as well. `scripts/verify.ps1` now builds the release APK as well and prints which kind it
produced; on a machine or worktree without the key it comes out `UNSIGNED`, which is reported and not
failed, because such a checkout can still build, test and lint everything.

**That gap is closed (2026-12-21).** R8 problems appear at runtime and the unit tests run unshrunk code,
so the smoke test picked was the mirror list load - the one press that leans on OkHttp, TLS, HTTP/2, the
key, 7z decoding and the catalog cache at the same time. `QuestShelf-0.1.0.apk` (versionCode 1) replaced
the debug build on the owner's Quest 3, the mirror was switched on and the whole list came back: the
`okhttp3.internal.platform.**` keep rule holds under the shrink, and so does the rest of it.

Two facts for whoever does this again. A debug-signed and a release-signed copy cannot replace one
another, so the first release install needs an uninstall - which was free that evening only because a
successful job had already deleted its download folder; it still costs the settings, the catalog cache,
the cover pictures and the install records. And a release build is **not debuggable**: `run-as
dev.questshelf` refuses, so what it does on a device is read off the screen or from `dumpsys package`,
never from its private files.

## 18. The first big release, and the name rule it broke (2026-12-21)

`Little Nightmares VR- Altered Echoes v27+1.0.31 -JF3` downloaded completely on the Quest 3 - **15
volumes, 6,961,579,141 bytes (6.48 GiB), 500 MiB each but the last** - and was then refused at the step
that decides what to write, before a single byte was written:

> Little Nightmares VR- Altered Echoes's release cannot be unpacked because it keeps its game data under
> a name QuestShelf cannot use (localizations-asset-tables-arabic(ar)_assets_all.obb). Nothing was
> changed.

The cause was ours, and it was a rule rather than a limit: `RemoteFile.fileName` replaced every
character outside `A-Z a-z 0-9 . _ space -`, and game data has to keep its exact name because a game
looks its own files up by name - so the brackets in one Unity localization bundle refused the whole
release. The rule is a blacklist now: separators, control characters and `: * ? " < > |`. Brackets,
square brackets and accented letters are kept as they came. `util/SafePaths.kt` remains the only
containment check and is unchanged, and
`CatalogTest.aNameThatIsSafeIsKeptExactlyAsItCame` plus
`UpdatePipelineTest.gameDataNamedWithBracketsOrAccentsIsWrittenUnderExactlyThatName` hold the new line
(both red against the old rule).

Two facts from the same night are worth keeping. The download folder **survived** the refusal, which is
the design: a refused release keeps its archive, so a retry costs the header read rather than 6.5 GB -
and an **uninstall** of QuestShelf would have taken `/sdcard/Android/data/dev.questshelf/files/` with
it, which is how switching to the release-signed build in the middle of a big download can cost you the
download. And the list's `Size (MB)` column is again not the download size: that row says 8360 while the
archive on the mirror is 6.96 GB.

### What the big unpack cost, measured the same evening

The retry went through: 601 game-data files (7.3 GiB) were placed in `Android/obb`, the app installed at
19:33, and the game ran.

| Measured on Quest 3 | Value |
| --- | --- |
| Unpack of 7.9 GB out | 18:48 to 19:28 - **~40 min, ~3.3 MB/s** |
| CPU | `top -H`: **one thread at 103% of one core, 473% of the device idle** |
| Peak memory | **168 MB** TOTAL PSS (steady 141 MB while writing), against a 256 MB growth limit |
| Memory against archive size | none - the unpack streams, so 6.5 GB and 100 MB cost the same |
| After success | `finish` deletes the download folder (`FinishStep.CleaningUp`), so an update re-downloads |

Section 10's question is answered: **memory is a non-issue, and the wall is single-threaded decoding.**
`org.tukaani.xz` cannot decode a solid LZMA2 stream in parallel even though 7-Zip writes one as several
interleaved thread streams; 7-Zip's own decoder can. So the only real lever on those 40 minutes is a
native decoder over JNI - a dependency, native libraries per ABI and a licence mix, which is rule 6 and
therefore the owner's call, not a tuning. Nothing inside the current library is worth changing: the copy
buffer is already 64 KB, the UI thread sits at 0% while it runs, the wake lock and the foreground service
cover the whole job rather than only the download, and `ObbInstaller` renames where it can - so those
7.9 GB are written once, not twice.
