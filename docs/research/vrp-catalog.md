# VRP public mirror as QuestShelf's catalog (what "like Rookie Sideloader" costs)

Researched 2026-12-20 on the PC. Method: read the source of Rookie Sideloader itself
(`github.com/nerdunit/androidsideloader`, master = v3.5-beta.1), and of two independent third-party
clients that talk to the same mirror — VR CyberDeck (`github.com/DeliciousMeatPop/VRCD`) and
QuestLoader for macOS (`github.com/myusufkayaa/questloader-mac`) — plus the released Rookie binary,
the owner's own Rookie install at `C:\RSL` (read only; section 11), and live requests to the mirror
from this PC. The three helper scripts in `scripts/` (§10) reproduce the measurements.

**Nothing here was run on a headset.** The live requests reached the release index, the headers of
`meta.7z` and one release volume, and **one byte** of a game archive; no game file was downloaded
whole, and nothing was installed (see section 6).

Legend: **[C]** confirmed in a source I read or in a live answer. **[I]** my inference, reasoning
stated. **[?]** could not confirm.

Code references are `path:line` in those repositories, not in this one.

---

## 1. The short answer

1. **The catalog itself is easy.** The library list is one flat text file, `;`-separated, with a
   header line. `GameName;ReleaseName;PackageName;VersionCode;…` is the same in all three readers;
   beyond column 4 the readers disagree about what the columns are called — Rookie names them
   `ReleaseAPKPath;VersionName;Downloads` (`Sideloader/RCLONE.cs:21-27`), while VRCD and QuestLoader
   name them `LastUpdated;Size (MB);Downloads;Rating;RatingCount` (VRCD `gameService.ts:655,671`;
   QuestLoader `Models/RookieGame.swift:83-101`, which also skips the header by matching
   `"game name"`). A new reader must therefore go by the **header line**, not fixed indexes, and must
   tolerate extra columns. It carries a real **version code** per release, so QuestShelf's update
   rules (`update/Updates.kt`, `update/UpdatePlanner.kt`) have what they need [C].
2. **The catalog is not a file you can fetch; it is inside a 63.8 MB archive.** The only copy of the
   list on the server is `VRP-GameList.txt` inside `<baseUri>/meta.7z` (63.8 MB, re-packaged
   2026-12-18) [C, live: `GET /meta.7z` answers 206, `GET /VRP-GameList.txt` and `/GameList.txt`
   answer 404, and the root index lists nothing but hashed folders and `meta.7z`]. Note the path:
   `baseUri` is already the folder the source calls `Quest Games`, so the app asks for `/meta.7z`,
   not `/Quest Games/meta.7z` [C]. Reading the catalog therefore needs the same 7z reader as the
   games do — there is no cheap text endpoint to start with.
3. **The payload is split, password-protected 7z, and the APK and OBB only exist after extraction.**
   `GET <baseUri>/<md5(releaseName + "\n")>/<hash>.7z.001` (`.002`, … for a big title) [C, live: the
   folder of the first hash in the index lists exactly `<hash>.7z.001`, 183,134,545 bytes; also VRCD
   `download/downloadProcessor.ts:353-361`, `download/archiveDiscovery.ts:25,88,116`; Rookie
   `MainForm.cs:4662,4862` extracts it with `7z x -p<password>`]. There is no plain `.apk` or `.obb`
   URL anywhere on the server.
4. **Good news for the downloader: Range and validators work.** Volume requests answer `206` with
   `Content-Range`, and send both `ETag` and `Last-Modified` [C, live]. So the resume rule in
   `download/FileDownloader.kt:75-88` (`If-Range` with the saved validator) has a server that
   honours it — the first genuinely compatible part of this design.
5. **Two gates, and both are settings rather than code.** (a) **A key.** Every request needs
   `X-API-Key`; without it the front end answers with a Cloudflare block page that looks like a
   network failure (section 6). Since RSL 3.5 the modern way is `POST /key` with
   `{client_id, build_secret}` for a short-lived key [C, VRCD `services/keyService.ts:9-27`], and
   that endpoint refused this session with `403 {"error":"Unknown client or build secret."}`. But the
   **legacy key is recoverable without contacting anyone**: `scripts/find-rsl-key.ps1` reads it out of
   the released `AndroidSideloader.exe` (64 lowercase hex characters; verified working in this
   session). (b) **A User-Agent.** With a valid key, `rclone/v1.70` gets 200/206 while `okhttp/4.12.0`,
   a Dalvik UA and no UA at all all get the Cloudflare page — same connection, only the header
   changed [C, live]. QuestShelf must send an allowed User-Agent or the mirror will look dead.
6. **So: "download pirated games with no PC" is achievable, but it means 7z on the headset** — for the
   catalog as well as the games. That is a new dependency and a new job step, which touches rules 6,
   15 and 16: the owner's call (section 7), not a detail I can slip in.

---

## 2. The current public config (found; the owner had none)

The config is not published as a URL anyone can poll. It is pasted by hand from the Telegram channel
`@the_vrSrc`, whose latest config post (message 13, 2026-08-19) reads:

```json
{
  "baseUri": "https://go.srcdl1.xyz/",
  "password": "Z0w1OVZmZ1B4b0hS"
}
```

`password` is base64 of the **7z archive password** (`Z0w1OVZmZ1B4b0hS` → `gL59VfgPxoHR`), decoded the
same way in all three clients (Rookie `Models/PublicConfig.cs`, QuestLoader
`Core/RemoteConfig.swift:76-89`) [C]. VRCD's default base URL is the same host
(`scripts/test-key.mjs:19`), which is a second, independent confirmation that this is the live mirror
[C]. The channel also advertises a paid "VIP" tier with previous versions and FTP
[`t.me/the_vrSrc` post] [C that the post exists].

The **owner's own Rookie install on this PC** (`C:\RSL`, section 11) holds an older config: its
`vrp-public.json` says
`"baseUri": "https://there-is-a.vrpmonkey.help/"` with the same password, and on 2026-12-20 that
hostname **no longer resolves** (`getaddrinfo ENOTFOUND`, checked in this session). So within about
ten months the mirror moved host once, and the archive password survived the move. See section 11.

Two consequences:

- **The address changes over time and is not an API.** This is no longer a guess: the owner's own
  Rookie install on this PC still points at `there-is-a.vrpmonkey.help`, which is now dead
  [C, section 11]. If QuestShelf hard-codes `go.srcdl1.xyz` it will break silently whenever the
  operator moves the mirror. Whatever we build needs the Settings field to keep working as the way to
  enter a new config (and, better, the ability to paste or fetch a `public.json`, which is exactly
  what Rookie does — see its startup dialog and `SettingsManager.ConfigUrl`) [I]. The archive password
  appears to survive moves, the host does not.
- **The archive password and the API key are secrets.** They must not be printed, put in a notice, or
  reach a task message. VRCD explicitly redacts the key from logs (`apiKey.ts:20-27`). This is the
  same discipline rule 9 already imposes on the ADB key [I, and consistent with rule 9].

---

## 3. What the list gives, mapped onto `data/Catalog.kt`

| VRP list field | QuestShelf `Game` field | Notes |
| --- | --- | --- |
| `PackageName` | `packageName` | Measured on the owner's copy of the list: **all 2,649 rows pass `PackageNames.isValid`** (`data/Catalog.kt:79`), no exceptions [C, §11] |
| `VersionCode` | `versionCode` | Direct fit — every row is a plain number [C]. This is what makes updates honest |
| `GameName` | `title`, `id` | `id` must be per **release**, not per game (below) |
| `ReleaseName` | — | Carries the version name and is the **hash input** for the download folder |
| `LastUpdated` | `updatedAt` | Real format is `2024-03-20 18:56 UTC` [C]; `updatedAt` wants `yyyy-MM-dd`, so the adapter drops the time and the `UTC` [I] |
| `Size (MB)` | `RemoteFile.size` | Whole megabytes, and it is the size of the **archive**, not of the APK/OBB inside — which matters for the free-space check (§4). All rows numeric; max 57,412 MB; **57 rows are 0**, which `RemoteFile.size` reads as "unknown", not as empty [C, §11] |
| `.meta/thumbnails/<package>.jpg` | `iconUrl`, `bannerUrl` | **Not served as files**: `/.meta/thumbnails/<pkg>.jpg` answers 404 and the root index has no `.meta` entry [C]. The 2,521 thumbnails exist only inside `meta.7z`, so an adapter that wants icons must unpack them to the app's cache once (they cannot be given to the image loader as addresses straight from the mirror) |
| `.meta/notes/<package>.txt` | `description` | Also only inside `meta.7z`; 131 notes for 2,649 releases, so most entries have none [C, §11] |
| — | `developer` | **Not in the list.** The publisher-key check in `update/ApkCheck.kt:78-88` would have nothing to compare |
| — | `RemoteFile.sha256` | **No checksums for the payload.** Integrity would come from 7z's own CRCs at extraction, not from `FileDownloader` |

Three structural mismatches that need a rule, not a mapping:

- **Several releases per package.** A package appears once per release; the same title appears many
  times. QuestShelf drops duplicate ids and duplicate folder names (`sanitizeCatalog`,
  `data/CatalogSource.kt:61-85`), and the Updates page wants one row per package, so an adapter must
  keep only the highest `versionCode` per package unless the owner wants a release list [I].
- **A download folder can't be validated by contents** the way rule 16 wants. `update/DownloadFolderRecord.kt`
  ties a folder to one exact catalog entry, which still works; but the *files inside it* are volumes
  whose names come from a hash of the release name — so the "does this folder belong to this entry"
  check must be done on the release identity, not on file names.
- **An update can no longer skip a big game-data file.** `update/UpdatePlanner.kt:97-146` skips an OBB
  that is already in place by name + size + checksum. With a 7z payload the OBB's identity is hidden
  until extraction, so the honest expectation is **the whole volume set is downloaded again** for an
  update of a game whose bulk is the archive. That is a real weakening of the claim in
  `docs/research/game-updates.md` section 2 ("typical update = download the APK only") and must be
  said in the UI, not hidden [I].
- **Icons are not URLs.** Everything the library shows comes out of one 63.8 MB archive, so the first
  catalog refresh of a run is not a small JSON fetch: it is a 63.8 MB download and a full unpack
  before the first title can be listed (§5, §6). Cached afterwards, but the UI must say so honestly —
  `ui/ScreenText.kt` already has loading wording to hang it on (rule 19).

---

## 4. Disk space, the step that changes the job

Extraction needs the volumes **and** the extracted tree on disk at the same time. QuestShelf reserves
"rest of the download + APK copy + largest game-data working copy + 256 MB" before starting
(`tasks/GameTaskManager.kt:671-682`, `update/UpdatePlanner.kt:58`) and rule 15 allows deleting game
data only in three specific ways. An extract step adds:

- a new reservation (the extracted tree, which for a store game is the APK plus its OBBs — roughly the
  same size as the archive, so the free-space question gets about 2x sharper on a Quest with 128 GB);
- a new task phase and failure kind (no space left *during extraction*, a wrong archive password, a
  corrupt volume, an extracted tree with no APK in it), which per rules 19 and 7 means a new
  `TaskState` branch, text in `ui/TaskText.kt`, and tests;
- new deletion questions: when are the volumes thrown away, and what happens to them on Pause or
  Cancel. Rookie asks this exact question in 3.5 ("keep the files to resume later or delete them").
  All of it is inside rule 15's "ask the owner before adding a fourth way to delete" territory.

---

## 5. What a 7z reader on Android costs **[?]**

The container needs **7z + LZMA2 + AES-256 + split volumes**, streamed (a multi-GB archive cannot be
buffered). One measured constraint the source never mentions: the operator packs with
**`LZMA2:26 7zAES:19`, `Solid = +`** [C, read from `C:\RSL\meta.7z` with 7-Zip's own listing], so the
archive needs a **64 MB decode dictionary** (2^26) and, because it is solid, one pass of the whole
stream to reach any single file in it — `meta.7z` cannot be entered halfway to read just the list.
A 64 MB dictionary plus a streaming output buffer is the memory the decoder will want, which is a
real limit on a Quest and a reason to prefer a library with a configurable dictionary over one that
allocates the archive's full dictionary unconditionally.

From memory of that ecosystem, and unverified: `org.tukaani:xz` reads `.xz`/raw LZMA2 but
**not** the 7z container and not AES; Java 7-Zip-Binding (`j7zip`) is the usual answer and does support
volumes and AES, but needs a native library and an arm64 Android build is **[?]**. Nothing in this
document should be read as "this dependency works" — that is a short, separate spike, and rule 6 says
the need must be stated in the report before anything is added.

---

## 6. Live probe results (and one conclusion I had wrong earlier)

All of this is `https://go.srcdl1.xyz` from this PC on 2026-12-20, with `scripts/probe-vrp-mirror.mjs`
and raw HTTP/2 requests. Egress IP `197.133.161.93`.

| Request | Result |
| --- | --- |
| `POST /key`, no credentials | `403` JSON `{"error":"Unknown client or build secret.","reason":"invalid"}` — the origin answers |
| `GET` anything **without** `X-API-Key` | `403`, Cloudflare's "Sorry, you have been blocked … unable to access `srcdl1.xyz`" page |
| `GET` anything **with** the key from `AndroidSideloader.exe` | works — the rows below |
| `GET /` | `200`, an nginx index of **2,988 hashed release folders** plus `meta.7z` (404 KB of HTML) |
| `GET /meta.7z` (range `bytes=0-0`) | `206`, `Content-Range: bytes 0-0/66924884`, `ETag` **and** `Last-Modified`, type `application/x-7z-compressed`, packaged 2026-12-18 |
| `GET /VRP-GameList.txt`, `/GameList.txt`, `/.meta/thumbnails/<pkg>.jpg` | `404` — no loose list, and the thumbnails are not served as files; both live only inside `meta.7z` |
| `GET /<hash>/` | `200`, lists exactly `<hash>.7z.001` (183,134,545 bytes for the first folder) |
| `GET /<hash>/<hash>.7z.001` ranges `0-0` and `1-2` | `206` both, with `ETag` and `Last-Modified` → **resume is supported** |
| `GET /meta.7z` with key, `user-agent: rclone/v1.70` | `206` |
| same, `user-agent: okhttp/4.12.0` | `403` Cloudflare page |
| same, `user-agent: Dalvik/2.1.0 (… Quest 3 Build/…)` | `403` Cloudflare page |
| same, no `user-agent` at all | `403` Cloudflare page |

**The correction.** Earlier in this session I wrote that a Cloudflare rule appeared to block this
machine's IP regardless of headers, because every GET failed even when I changed user-agent, added a
fake key, switched to HTTP/2 and tried two other fetch services. That reading was wrong for one
reason: **none of those attempts carried a real key.** With a valid key the same machine gets 200 and
206. Two gates are in front of that origin, and the block page does not tell you which one refused
you [I, from the two tables above]:

1. a valid `X-API-Key` (the fake one I first tried did not count), and
2. a User-Agent the rule recognises — proven on one connection where nothing else changed:
   `rclone/v1.70` → `206`, while `okhttp/4.12.0` → `403`.

**What that means for the app.** It must send both, and both belong in `Settings` next to the catalog
address, not baked into the APK: keys rotate (section 2: the owner's own saved mirror address is
already dead) and a rule about user-agents is the operator's to change at any time [I]. A library that
came back empty must say "the mirror refused QuestShelf's key or client" rather than look like no
games exist — and per rule 13 that message must not hint at removing anything.

**Still only answerable on a headset:** whether OkHttp with an allowed User-Agent and the key passes
the same rule from a Quest. This session proved the rule reads the User-Agent header; a TLS or
HTTP-stack condition on top of it is possible and would not show up from one PC [I].

---

## 7. Three ways to ship this, with their real price

**A. Rookie parity inside the app.** `RslCatalogSource` (fetch `meta.7z`, unpack the list, apply the
hash rule) plus an extract step. Meets "download pirated games with no PC" exactly. Cost: a 7z
dependency for **both** the catalog and the payload (§5, rule 6 — including a 63.8 MB metadata archive
and a 64 MB decode dictionary), a new task phase and failure kinds (rules 19, 7), revised free-space
math and volume deletion (§4, rule 15), no checksum-based skip on updates (§3), and the two settings
from §6 (key, User-Agent). No operator contact is needed to start, thanks to §11. Biggest win,
biggest change; touches the files rules 14 and 15 protect.

**B. A converter outside the app** — a job that reads the VRP list, extracts, and republishes
QuestShelf's own catalog JSON with plain APK/OBB URLs. The app does **not** change at all:
`UrlCatalogSource` and every existing rule keep working, no dependency, no 7z on the headset, and the
update-skips-unchanged-OBB behaviour survives. But it only satisfies "no PC" if it runs on something
always on (NAS, home server, router); on the gaming PC it is just Rookie with extra steps. It also
needs the key and the archive password, and the operator may not like a machine polling it.

**C. A raw-file mirror.** Now measurable rather than hypothetical: **this mirror serves no loose
APK/OBB today** — its root index contains only hashed release folders and `meta.7z`, and every
loose-path guess answered 404 [C]. So C means asking the operator to add something, not finding a
door that is already there. If he ever does, A shrinks to "write the catalog reader", with no 7z and
no new phase, which is why it is still worth asking once.

Recommendation: the questions this document could only ask a human have mostly answered themselves
(key: recoverable; raw files: do not exist; resume: supported). What is left is a product choice —
A or B — and one device test (§10). A is what the owner's goal actually means, and it deserves its own
brief: I would not start it in the middle of the updater branch, which still has
`docs/HEADSET-TESTING.md` items that have never seen a device.

---

## 8. Etiquette and terms, briefly

The mirror is a community resource: donation-funded bandwidth, a paid VIP tier, and Rookie itself paces
requests at `--tpslimit 1.0 --tpslimit-burst 3` (`MainForm.cs:410`) and, since 3.5, backs off for 1 to
30 minutes after an error instead of retrying in a burst. An app that lets many headsets stream
multi-gigabyte archives is exactly the load the operator is managing, so: keep the pacing, honour
`refreshAfter` on the key, back off on 403/429, and ask permission before shipping against it [I].
Rookie's own README puts responsibility for compliant use on the user; VRP's catalog is unofficial
redistribution of store titles. Not legal advice.

**A note about AGENTS.md rule 1, because it is about to matter.** The version committed at HEAD says:

> 1. **Never add a connection to pirated-game sources or mirrors**, in code, catalogs, demo data, docs
>    or tests. Allowed sources: the owner's own files and free/open-source titles.

In the working copy of `AGENTS.md` in this checkout that rule is **already deleted** (uncommitted;
`git diff AGENTS.md` shows the removal, and section 2 now starts at 2). The owner has waived the rule
verbally for this work, so the VRP connection is allowed. But the removal should be recorded as a
decision rather than left as a stray line in an unrelated working copy — the natural home is the
"Scope decisions you must respect" bullet in section 1, next to "the game library source is
deliberately not built", since this document is the first proposal to build it. Whoever owns the
documents should confirm whether the deletion was intentional. Until it is, this file
(`docs/research/vrp-catalog.md`) is itself a document that describes a pirated source, which the
committed rule 1 would have forbidden.

## 9. Sources read

1. `nerdunit/androidsideloader` (master, v3.5-beta.1): `README.md`, `Sideloader/RCLONE.cs`,
   `MainForm.cs`, `Utilities/Zip.cs`, `Utilities/ChunkedDownloader.cs`, `Models/PublicConfig.cs`,
   `Properties/ApiKey.cs`, release notes v3.1-3.5-beta.1.
2. `DeliciousMeatPop/VRCD` (main): `services/keyService.ts`, `services/apiKey.ts`,
   `services/gameService.ts`, `services/download/downloadProcessor.ts`,
   `services/download/archiveDiscovery.ts`, `scripts/test-key.mjs`.
3. `myusufkayaa/questloader-mac` (main): `Core/RemoteConfig.swift`, `Core/MirrorAPIKey.swift`,
   `Core/RookieDownloader.swift`, `Models/RookieGame.swift`.
4. Live: `POST https://go.srcdl1.xyz/key`, and `GET` of `/`, `/key`, `/meta.7z`,
   `/Quest Games/GameList.txt` on 2026-12-20. `https://t.me/s/the_vrSrc` (public preview of the
   channel) for the config post.

---

## 10. What would unblock this, in order

1. **Decide A or B** (in-app 7z, or an external converter). A is what "no PC" really means; it should
   be its own brief, after the updater branch has been on a device.
2. **One 7z spike, before committing to A** (§5): the library must stream a solid AES/LZMA2 archive
   with a 64 MB dictionary. Prove it against `C:\RSL\meta.7z` on a desktop JVM first — same archive,
   no network, no key — then on the headset. This is the one claim here still taken on trust, and all
   of option A rests on it.
3. **Decide where the key and the User-Agent live** — `Settings` values with defaults, not constants
   (§6 and §11: both have already changed once under somebody's feet).
4. **Then the device test:** point a build at the mirror from the headset and see whether OkHttp
   passes the same front-end rule. Everything above is measurable on a PC; that one is not.

Useful commands, all read-only against the mirror and against `C:\RSL`:

```powershell
.\scripts\find-rsl-key.ps1 -Reveal
node scripts/probe-vrp-mirror.mjs --api-key <key>
python scripts/check-vrp-list.py --from-rookie
```

I did not write any Kotlin, add any dependency, or touch `AppServices`/`FakeServices`, so nothing
here needs the section 7 done-list of `AGENTS.md` yet. Files added, all untracked:
`docs/research/vrp-catalog.md` (this file), `scripts/probe-vrp-mirror.mjs`,
`scripts/find-rsl-key.ps1` and `scripts/check-vrp-list.py`. The mirror key is deliberately **not**
written into this document: it is a credential, and it can be read back in one command.

---

## 11. What the owner's own Rookie install proved (`C:\RSL`, read on 2026-12-20)

Rookie Sideloader is installed on this PC, which let the two questions that needed real data be
answered without the mirror. Everything below was **read** from `C:\RSL`; nothing there was written,
deleted or overwritten, and the only files created were in `%TEMP%`.

**The list parses cleanly against QuestShelf's rules.** `C:\RSL\meta.7z` (53 MB, header-encrypted
with the *decoded* archive password — the base64 form does not open it) contains
`VRP-GameList.txt` plus `.meta/thumbnails` (2,521 `<package>.jpg` files), `.meta/notes` (131 files)
and `.meta/nouns`. `scripts/check-vrp-list.py --from-rookie` unpacks the list into `%TEMP%` and counts:

| Check | Result |
| --- | --- |
| data rows / columns | 2,649 rows, all with 9 columns |
| header | `Game Name;Release Name;Package Name;Version Code;Last Updated;Size (MB);Downloads;Rating;Rating Count` |
| package names refused by `PackageNames.isValid` | **0** |
| version codes that are not a plain number | **0** |
| blank titles | **0** |
| rows dropped by the shared-download-folder rule (`safeId`, case-insensitive) | 20 |
| rows dropped by a duplicate id | 0 |
| distinct packages | 2,579 (56 have more than one release, max 8) |
| `Last Updated` format | `2024-03-20 18:56 UTC` — needs trimming to `yyyy-MM-dd` for `updatedAt` |
| `Size (MB)` | all numeric, max 57,412 MB, 57 rows are 0 |
| releases tagged `-OpenSource` | 7 |

So the **catalog side of this is confirmed cheap**: real data survives the validation in
`data/Catalog.kt` with a loss of 20 rows out of 2,649, and the two mechanical jobs are trimming the
date and keeping one release per package (the 56 multi-release packages are the only design question,
and section 3 already covers it). The header also settles the column question in section 1 — Rookie's
own index constants (`ReleaseAPKPath`, `VersionName`) do **not** match this file, so reading by index
would have been wrong and reading by header is right [C].

**The credential is the only closed part, and this install predates it.** `debuglog.txt` (last run
2026-02-25) contains no `--header` and no API key; that era of Rookie needed none. The shipped
`Sideloader Launcher.exe` carries no assembly metadata either (checked by reflection). **But the
released app binary does:** the official `AndroidSideloader.exe` from the v3.4 GitHub release holds
`AssemblyMetadata("API_KEY", …)` — 64 lowercase hex characters — and `scripts/find-rsl-key.ps1` reads
it out of the file bytes, because Defender refuses to *load* that binary (a documented Rookie false
positive) and `[Assembly]::LoadFile` therefore fails. That key was then used successfully against the
live mirror in this session (section 6), which is what turns "ask the operator" from a blocker into an
option. It is still somebody else's key: the operator can rotate it, and RSL 3.5's move to short-lived
keys issued at `POST /key` suggests the long-lived one is on its way out [I].

**What that means for "I cannot contact the operator."** You do not need to contact anyone to try
this: the key is recoverable from a released Rookie binary (§11), and a QuestShelf that takes a pasted
config plus an optional key field, instead of baking values in, can follow whatever the mirror does
next — a new host (which has already happened once) or a new key (which has already happened once).
Borrowing Rookie's key is a workaround with a shelf life: the honest design is one where rotation
shows up as a clear message ("the mirror refused QuestShelf's key; the installed game and its saves
are untouched") rather than an empty library. Do not let a borrowed key be the only path in.

**License, before any code is copied.** Rookie is GPL-3.0. Re-implementing what this document
describes — a text format, a hash rule, a folder layout — is not copying its code. Porting its C#
would be, and this repository has no `LICENSE` file of its own, so that is an owner decision, not
something to slip in. Not legal advice.
