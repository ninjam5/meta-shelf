# Game updates research: updating an installed game and keeping its saves

Researched 2026-12-19 for QuestShelf (non-system Kotlin app on Quest 3; minSdk 29, targetSdk 34; branch `feature/updater`).
Nothing here was run on a headset. AOSP statements are from the `android14-release` branch, which is what Meta says Horizon OS is based on (see `archive-mode.md` section 1).

Legend: **[C]** confirmed by the linked source. **[I]** my inference from sources (reasoning stated). **[?]** could not confirm.
Link keys like `[S1]` point to the Sources list at the end. Code references are `path:line` in the current tree.

---

## Summary and recommendation

**What an updater in this app can honestly promise**

1. **Saves: a normal update keeps them.** An update through `PackageInstaller` (full install over the installed package) goes down the same "keep data" path that `pm uninstall -k` uses: AOSP deletes the old package with `DELETE_KEEP_DATA` and never calls `destroyAppData`, so internal data, `Android/data/<pkg>` and `Android/obb/<pkg>` stay [C, S1, S2 for the code; I for the combined effect]. What can still stop an update is not data loss but refusal: a different signing key or a lower version code makes Android reject the install and leave the old version untouched [C, S3, S4]. The app must never answer a refusal with "uninstall the old one first" (that is what the current message does, `ApkInstaller.kt:71`), because that is the one action that loses the saves.
2. **Download size: for the APK, a full download every time. For OBB files, only when they changed.** A normal app cannot ask Android to install a difference. `MODE_INHERIT_EXISTING` only helps when the version code stays the same (it adds or replaces splits); if the base APK changes version, Android requires every inherited split to have the new version code, so all splits must be supplied again [C, S5, S6]. Patching an APK on the headset (bsdiff style) is technically possible but needs a patch tool, the exact old APK, and a server that builds patches; it is a project of its own, and classic bspatch needs memory of old size + new size, which is not workable for multi-GB files [C for the memory formula, S7; I for the conclusion]. The saving that is real and cheap: games whose bulk is an OBB often keep the same OBB between versions, and QuestShelf already skips an OBB that is in place. Make that check stricter (below) and the typical update is "download the new APK only".
3. **Sideloaded vs store-installed:** a game installed from the Meta Horizon Store can only be updated by QuestShelf if the APK in the owner's library is signed with the same certificate as the store build. Meta requires one certificate across versions of a store app [C, S8]; whether Meta re-signs uploads is **not stated anywhere I found** [?]. An owner's APK obtained from outside the store is very likely signed with a different key and will be refused [I]. The Meta store also auto-updates its own installs in place (a forum report says it replaced a running sideloaded test build with the live build) [C that the report exists, S9].
4. **No confirmation prompt on update only under strict conditions** (section 5): QuestShelf must be the installer of record of the installed copy, the game must target API 31 or higher on Android 14, the permission `UPDATE_PACKAGES_WITHOUT_USER_ACTION` is already in the manifest, and repeated updates of the same game within 30 seconds fall back to the prompt [C, S10, S11, S12]. Nothing I found says whether this works on Quest [?]. Design the UI so that the prompt is normal and silence is a bonus.
5. **A running game is killed by the update** unless `setDontKillApp` applies (it only applies to adding splits) [C, S13]. The updater should refuse or warn when the game is running; there is no sourced way to detect that from a normal app on Quest [?].

**Recommended design** (facts only; the design is the lead's call): keep the existing pipeline; add a pre-install check of the downloaded APK (package name, version code, signing certificates) so a refusal is explained before the system dialog, with Android remaining the final judge; replace the conflict message for updates; key download folders by version or verify file size and checksum before reusing a file; tie OBB handling to a per-game record of the files QuestShelf placed, so stale OBBs can be removed without touching anything else.

**Q9 in one line:** the current code has real problems for updates: the download folder is keyed only by game id and a leftover file is reused if its size matches or is unknown (`FileDownloader.kt:38`), OBB "in place" ignores checksums (`ObbInstaller.kt:32`), old OBBs are never deleted, the conflict message tells users to uninstall (`ApkInstaller.kt:71`), and a downgrade is mislabelled as a damaged APK (`ApkInstaller.kt:74`). Full list in section 9.

---

## 1. Installing a newer APK over an installed app (full install, not shell)

**What is kept and what is reset**

| Item | On update | Basis |
| --- | --- | --- |
| Internal data (`/data/user/0/<pkg>`) | **Kept.** The old package is deleted with `DELETE_KEEP_DATA` during a replace | [C, S2: `ReconcilePackageUtils` builds `deleteFlags = DELETE_KEEP_DATA \| ...` for `isInstallReplace()`; S1: data is destroyed only when that flag is absent] |
| `Android/data/<pkg>`, `Android/media/<pkg>`, `Android/obb/<pkg>` | **Kept** (inferred). The code that deletes them (`installd destroyAppData`, `FLAG_STORAGE_EXTERNAL`) is reached only when keep-data is not set | [C for installd code, S14; I for the conclusion] |
| The APK and splits | Replaced. Old code is removed after the new one is committed | [C, S15] |
| Code cache | Cleared (`FLAG_CLEAR_CODE_CACHE_ONLY` when the install is a replace) | [C, S15] |
| Runtime permissions | Kept (inferred). Permission-state clearing (`onPackageUninstalled`) is in the per-user uninstall path, not in the replace path; Android documents that an installer cannot revoke runtime permissions even in an update session | [I; C for the SessionParams sentence, S10] |
| Keystore entries | Kept (inferred). `clearKeystoreData` is called in the per-user uninstall path (`DeletePackageHelper.clearPackageStateForUserLIF`), which a replace (user = all) does not take | [I from S1; the code of both paths was read, no source states the result] |
| Update owner | Cleared if the installer is not the existing update owner (section 4) | [C, S16] |
| Installer of record | Becomes the new installer (QuestShelf), i.e. if a different installer installed the old copy, QuestShelf now becomes the installer of record | [I from `InstallSource` being replaced in S16; not separately verified] |
| App process | Killed (section 7) | [C, S13] |

An exception to "permissions are kept": `INSTALL_FAILED_PERMISSION_MODEL_DOWNGRADE` exists as a failure status (a package going from the runtime-permission model back to the old one) [C, S4]; irrelevant for modern games.

**Conditions under which Android accepts the update** (from `InstallPackageHelper.preparePackageLI`, `PackageManagerServiceUtils` and the session code):

1. **Same package name.** All APKs in a session must have the same package name; with `setAppPackageName` set, a different one fails with `INSTALL_FAILED_INVALID_APK` ("specified package ... inconsistent with ...") [C, S5, S10].
2. **Signing key.** The new APK's signing details must be accepted against the installed ones: `parsedSigningDetails.checkCapability(oldSigningDetails, INSTALLED_DATA)` or the old one is allowed to roll back (`ROLLBACK` capability); otherwise `INSTALL_FAILED_UPDATE_INCOMPATIBLE` with the text `New package has a different signature: <pkg>` (this path) or `Existing package <pkg> signatures do not match newer version; ignoring!` (`verifySignatures`) [C, S3, S17]. Key rotation (APK Signature Scheme v3 lineage) is honoured through those capability checks [C for the code, S3].
3. **Version code.** A lower version code than the installed one is refused unless a downgrade is permitted; `isDowngradePermitted` is true only when the installed app is debuggable and the installer asked for it (or on debuggable platform builds) [C, S18]. Equal version code with a lower `baseRevisionCode` is also a downgrade [C, S19]. Equal version code is otherwise accepted (a reinstall of the same version works) [I from `checkDowngrade` only throwing on lower values, S19].
4. **Nothing else about the APK content**: no requirement about target SDK for an update except the usual platform rules (for example "package must target at least SDK 24" for new installs on Android 15, not relevant on Android 14) [C for the Android 15 note, S20; I that nothing else applies].
5. **Install permission:** `REQUEST_INSTALL_PACKAGES` plus the user having allowed "Install unknown apps" for QuestShelf (already how the app works) [C, S10].

**Failure statuses and messages** (`PackageManager.installStatusToPublicStatus`, S21; message text is `<STATUS_NAME>: <detail>` from `installStatusToString`, S22):

| Cause | Internal status | Public status (`EXTRA_STATUS`) | Detail text (AOSP source) |
| --- | --- | --- | --- |
| Different signing key | `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | **`STATUS_FAILURE_CONFLICT`** | `New package has a different signature: <pkg>` or `Existing package <pkg> signatures do not match newer version; ignoring!` [C, S3, S17] |
| Lower version code | `INSTALL_FAILED_VERSION_DOWNGRADE` | **`STATUS_FAILURE_INVALID`** (not conflict) | `Downgrade detected: Update version code <new> is older than current <old>` [C, S18, S19, S21] |
| Splits/base with different version codes (inherit mode) | `INSTALL_FAILED_INVALID_APK` | `STATUS_FAILURE_INVALID` | `Existing version code <x> inconsistent with <y>` [C, S5] |
| Base and a split signed with different keys | `INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES` / `INSTALL_FAILED_INVALID_APK` | `STATUS_FAILURE_INVALID` | `signatures are inconsistent` [C, S5, S21] |
| Not enough storage | `INSTALL_FAILED_INSUFFICIENT_STORAGE` | `STATUS_FAILURE_STORAGE` | - [C, S21] |
| Missing split | `INSTALL_FAILED_MISSING_SPLIT` | `STATUS_FAILURE_INCOMPATIBLE` | `Missing split for <pkg>` [C, S5, S21] |

The exact human text on a real Quest may differ if Meta changed the platform [?]. The public status is what code can rely on; the detail string is for display only.

---

## 2. Installing only a difference: what is possible

**Clear statement.** For a sideloaded APK, **Android has no "download only the update" mechanism that a normal app can use.** Google Play's delta updates are done by Play itself (patch applied on the device, then a full APK is installed) [C, S23]. A normal app can reproduce this only by shipping its own patch applier. Per part of a game:

| Part | Can only the difference be fetched? | Basis |
| --- | --- | --- |
| Base APK (changed version) | Only with a custom patch step: download a patch, apply it to the installed `base.apk`, install the result as a full APK. Not offered by Android | [C that Play does it, S23; I for the rest] |
| Split APKs, same version | Yes: `MODE_INHERIT_EXISTING` inherits existing APKs "unless they have been explicitly overridden (based on split name)" [C, S24] | |
| Split APKs, new version | No. With inherit mode every inherited existing split must have the same version code as the session's base, otherwise `INSTALL_FAILED_INVALID_APK` ("Existing version code ... inconsistent with ...") [C, S5]. So a version change needs the full set | |
| OBB files | Yes, file by file: skip files that are already correct. A smaller diff inside one OBB needs the same patch machinery as the APK | [I] |

**`MODE_INHERIT_EXISTING` in detail.**
- Documented use: "add one or more split APKs to an existing installation"; behaves like a full install if nothing is installed [C, S24].
- The session code, for an existing install: stages the new files, inherits the old base (if not overridden) and the old splits not replaced or removed, and asserts the *existing* package's name and version code equal the session's, and that the signatures match exactly [C, S5].
- A running process is killed by default; `setDontKillApp(true)` (API 34) only applies to sessions that add splits, not to a new base [C, S13 and S5: "Installing base.apk. Make sure the app is restarted"].
- Practical meaning: it does not let you ship a new base APK without re-sending the old splits. It is not a delta mechanism.
- Whether the owner's catalog uses splits at all: the app accepts several `apks` (`Catalog.kt:30`); most Quest games are a single APK [I; not sourced].

**File-level patching (what the serving side would need)** [all I unless marked]:
- A patch per (old version, new version) pair, produced offline (bsdiff/xdelta style) and listed in the catalog next to the full APK, with the SHA-256 of both the old and new APK.
- On the device the old APK is the installed `base.apk` (`ApplicationInfo.sourceDir`); installed APKs are written with mode 0644 by the installer, so another app can read them [C that the installer writes 0644, S25 (`openWrite`); I that the final location is readable]. It must be byte-identical to the one the patch was made from; check its SHA-256 first, otherwise fall back to the full download.
- The result must be bit-identical to the original new APK, which keeps its signature intact; verify with the new SHA-256, then install as usual.
- **Memory:** the original bsdiff/bspatch needs memory of "n+m" for bspatch and "max(17n, 9n+m)" for bsdiff (n old size, m new size) [C, S7]. Not workable for multi-GB APKs on a headset unless a streaming implementation is used [?; I did not research one].
- Google's own variant (file-by-file patching) decompresses both APKs, diffs the contents and recompresses on the device; it needs "a little over a second per megabyte" of processing on 2015 hardware and is "open source" as Archive Patcher [C, S23].
- Rough value: games on Quest are often dominated by OBB or native libraries rather than the APK shell, so APK deltas may save little [?; no data found].
- **Block-level alternative for OBBs** (rsync/zsync style; server publishes a block-hash manifest; client fetches only changed blocks by HTTP Range): needs only a static file server that honours Range, which the downloader already uses (`FileDownloader.kt:57`) [I; no source read on zsync].

---

## 3. OBB expansion files

**Naming** [C, S26]: `[main|patch].<expansion-version>.<package-name>.obb`, in `<shared-storage>/Android/obb/<package-name>/`. Android's page: the version "is an integer that matches the version code of the APK with which the expansion is *first* associated"; the file keeps that name when a later APK reuses it ("the expansion file's name does not change"). "For each app, there are never more than two expansion files in this directory"; "previous versions are overwritten when you update your app with new expansion files"; "when updating an expansion file manually, you must delete the previous expansion file"; "do not save other data into your `obb/` directory"; "do not delete or rename the `.obb` expansion file (unless you're performing an update)" [C, S26].

**Does the number have to match the installed version code?** Not by the platform: Android treats the file as opaque and the app decides what name to look for [I from S26: the doc's own sample code builds the path from `mainVersion`/`patchVersion` integers the app supplies; the doc's patch example even uses `mainVersion` for the patch name, a documentation slip]. For Unity on Quest, Meta's tech note says the expected name is `main.<version>.<package>.obb`, "where `<version>` and `<package>` are defined in the player settings", that Unity does not expose the bundle version at runtime, and shows a plugin that builds the path from the app's `versionCode` and package name; it also says each uploaded APK needs a higher version and the expansion file version has to increase [C, S27]. Unity's manual says the OBB is built next to the APK as `<name>.main.obb` and must be renamed to Google's format; a patch file needs an empty file named after `unity.build-id` [C, S28]. So: the number is whatever the game's own code looks for; for Unity-on-Quest apps that follow Meta's sample it is the installed `versionCode` [I]. For games that hard-code a different number it is independent [?].

**How games find them:** by building the path `Android/obb/<package>/main.<n>.<package>.obb` (Unity via a plugin, native/Java via `Context.getObbDir()`/`getObbDirs()`) [C, S26, S27]; Unity reads `main` and, for a patch, needs the `unity.build-id` file inside it [C, S28].

**How common is an OBB unchanged across versions?** Android explicitly supports it (reusing the file keeps its first-association name) [C, S26], but I found **no data on how often it happens in practice** [?]. Meta's guidance for Unity points the other way (the number increases with each build) [C, S27]. Do not assume it; design for both.

**Safe rule (a): skip downloading an OBB that is already in place** [I, mine]. Skip only if all hold: same file name as the catalog entry; size equals the catalog size (when the catalog gives one); **and** a SHA-256 on record that matches (either the catalog's `sha256`, or QuestShelf's own record of the hash it verified when it placed that exact file). When the catalog gives no size and no hash, do not skip: an unknown file under a known name could be from an older version. The current rule skips on name + size only, and on name alone when the size is unknown (`ObbInstaller.kt:34`, section 9).

**Safe rule (b): delete OBBs a new version no longer uses** [I, mine]. Never decide from the directory listing alone. Keep a per-game record of the file names QuestShelf itself placed (with size and hash). After the new APK installs and the new OBBs are in place, delete only files that are (1) in that record, (2) not listed in the new catalog entry, and (3) not a name the new APK could use (a catalog entry that lists no OBBs at all must not trigger deletion: the files might be needed by an APK-only entry that is simply incomplete). Never delete files that are not in the record (the game or the user may have put them there; Android says to keep other data out of `obb/`, but games do download extra files there [?]). Delete after the swap succeeded, never before. A file QuestShelf did not place is left alone and reported (Storage page) rather than removed.

---

## 4. Android 14 update ownership

**What the platform says** [C, S10, S29]: `setRequestUpdateOwnership(true)` (API 34, needs `ENFORCE_UPDATE_OWNERSHIP`) lets an installer ask to be the only installer that can update without the user's approval. "Any other installer, including those making use of the `INSTALL_PACKAGES` permission, must receive explicit user approval in order to install an update. If a user decides to proceed with an update from another source, update ownership is lost." It can only be requested on the initial install; "set this to `true` on package update is a no-op".

**When installer B updates an app whose update owner is A** [C, S16, S30]:
- The system asks for user action with the reason "remind ownership" (`USER_ACTION_REQUIRED_UPDATE_OWNER_REMINDER`, public reason `REASON_REMIND_OWNERSHIP`), unless B is root, system, shell (`adb`) or a device owner. This is checked before the permission and silent-update rules, so even `UPDATE_PACKAGES_WITHOUT_USER_ACTION` does not help [C, S30].
- If the user proceeds, the install goes through and the update owner is cleared (`setUpdateOwnerPackageName(null)` when the installer is not the same update owner) [C, S16].
- Enforcement can be switched off remotely (`DeviceConfig` `isUpdateOwnershipEnforcementAvailable`, default true) [C, S31].
- Apps on an update-ownership denylist (provided by system apps) never get an owner [C, S16].
- What the user sees: the standard system install confirmation, with a reminder text about the update owner (the exact wording on Quest is not sourced) [?].

**Do Horizon Store apps have an update owner?** **Could not confirm.** I found no Meta document or source describing the installer package of store installs or update ownership on Horizon OS [?]. A forum report says the store updates a running sideloaded build in place [C that the report exists, S9]. QuestShelf can tell a game's installer and update owner on the headset with `PackageManager.getInstallSourceInfo(pkg)` (`getInstallingPackageName()`, `getUpdateOwnerPackageName()`, API 30/34) [I; APIs exist per S29 context]. This is the cheapest test for the headset test list.

**Can a store-installed game be updated by a sideloaded APK at all?** Only if signing keys are compatible. Meta's rule for store apps: signed with APK Signature Scheme v2 and "all subsequent versions of your app must also be signed with the same certificate" [C, S8]. Forum posts show the platform's usual error for a mismatch on Quest ("INSTALL_FAILED_UPDATE_INCOMPATIBLE: ... signatures do not match newer version") [C that posts exist, S32]. Whether Meta re-signs store builds so that the key on the headset differs from the developer's own key is **not stated** [?]. Even with a matching key, an update owner would force the confirmation dialog (above), and the store may later re-update the app [C, S9].

---

## 5. `setRequireUserAction(USER_ACTION_NOT_REQUIRED)`

**Android's documented conditions** [C, S10]. For installers with `REQUEST_INSTALL_PACKAGES`, no user action is needed when **all** hold:
1. `requireUserAction` is `USER_ACTION_NOT_REQUIRED` (QuestShelf sets it for SDK >= 31, `ApkInstaller.kt:92-97`).
2. The installed app being updated targets at least: API 29 on Android 12 (API 31), API 30 on Android 13 (API 33), **API 31 on Android 14 (API 34)**, 33 on 15, 34 on 16, 35 on 17.
3. The installer is the **update owner** (if update ownership is enforced for that app) or the **installer of record** of the existing version, or is updating itself.
4. The installer declares `UPDATE_PACKAGES_WITHOUT_USER_ACTION` (protection level normal, API 31) [C, S33]. QuestShelf already declares it (`AndroidManifest.xml`).

**What the code adds** [C, S30, S12]:
- The order in `computeUserActionRequirement`: root/system/device-owner installers never need user action; then update-ownership enforcement (a non-owner needs it, except shell); then holders of `INSTALL_PACKAGES` (system installers); then installers with unknown-source blocks; then the NOT_REQUIRED rule above.
- The target SDK condition is evaluated against the platform compat change `SILENT_INSTALL_ALLOWED` with the target SDK of the *new* APK's validated manifest (`mValidatedTargetSdk`), not the installed one [C, S30; the public doc wording says "the app being installed targets"].
- **Throttle:** `SilentUpdatePolicy` allows one silent update per (installer, package) per **30 seconds**; a second one inside that window falls back to the prompt [C, S12].
- Sessions can always end in `STATUS_PENDING_USER_ACTION`; the doc says to be prepared for it [C, S10]. QuestShelf does handle it (`ApkInstaller.kt:44-51`) but only by starting the activity from a receiver; Android 14 limits background activity starts, so the prompt may not appear if the app is not in the foreground [I]. The pipeline already holds the install back unless the app is in the foreground (`GameTaskManager.kt:241`).

**Evidence about Quest:** Obtainium's stock installer requires exactly these conditions (installer of record is Obtainium, SDK >= 31, installed app target >= SDK - 3) and logs why it declined [C, S34]. I found **no report, issue or Meta document about `USER_ACTION_NOT_REQUIRED` working or failing on Quest** [?]. The "installer of record" must be `dev.questshelf`: games installed with `adb`, SideQuest or the store will prompt on the first update by QuestShelf; after that update QuestShelf is the installer of record [I from S16: install source is replaced; verify on device].

---

## 6. Checking a downloaded APK before installing

**API** [C, S35, S36]: `PackageManager.getPackageArchiveInfo(path, flags)` or `(path, PackageInfoFlags)` (API 33). Android 14's implementation parses the file in the calling process with `PackageParser`; with `GET_SIGNING_CERTIFICATES` (or the deprecated `GET_SIGNATURES`) it calls `PackageParser.collectCertificates(pkg, skipVerify = false)` [C, S35]. It returns `null` and logs "Failure to parse package archive" on any parse failure (no reason is given to the caller) [C, S35].

- **Package name and version code:** `packageInfo.packageName`, `PackageInfoCompat.getLongVersionCode(info)`. Works without extra flags [I].
- **Signing certificates:** pass `PackageManager.GET_SIGNING_CERTIFICATES` (API 28+); read `info.signingInfo` (`getApkContentsSigners()`, `hasMultipleSigners()`, `hasPastSigningCertificates()`, `getSigningCertificateHistory()`, `signersMatchExactly(other)`) [C, S37]. `GET_SIGNATURES` is deprecated since API 28 and does not describe rotation [C, S36].
- **What `collectCertificates(skipVerify=false)` does:** `ApkSignatureVerifier.verify` with the minimum signature scheme required for the target SDK; the same loop runs over every split path [C, S35]. That is a full verification (v2/v3 digest over the whole file; v1 hashes each entry) [I for the cost, from the verifier being invoked without `skipVerify`].
- **Cost on a multi-GB APK:** it reads the whole file once, at storage speed, plus in-process parsing; nothing documents memory use beyond that. **No benchmark found** [?]. Do it on a background dispatcher, once, after the download and before the install; the install itself repeats the same verification on the staged copy [I].
- **Splits:** `getPackageArchiveInfo` accepts a directory: `PackageParser.parsePackage` calls `parseClusterPackage` for a directory, so a folder holding base and splits is parsed as one package and every APK is verified [C, S35]. For single files, each split can be parsed separately; a split's `PackageInfo` has its own `splitName` [I].
- **Pitfalls on API 29 to 34** [mostly I]: (1) the method is public API but its behaviour is the framework's; the 29 to 33 implementations are not identical to the 34 source I read [?]. (2) `applicationInfo.sourceDir` and `publicSourceDir` are not set for archive infos; set them to the path yourself if you want to call `loadLabel`/`loadIcon` (well-known idiom; not in the docs I read) [?]. (3) A non-APK or truncated file gives `null`, not an exception. (4) With `GET_SIGNING_CERTIFICATES` and a v1-only APK, the certificate comes from `META-INF` and `hasPastSigningCertificates()` is false [I]. (5) Calling it on the file while it is still being downloaded fails.

**Comparing with the installed app.** What Android does at install time: the new signing details must have `INSTALLED_DATA` capability for the old ones, or the old ones the `ROLLBACK` capability for the new ones [C, S3]. A normal app cannot read those capability bits. Practical, conservative comparison [I]:
- Get the installed package's `signingInfo` (`PackageManager.getPackageInfo(pkg, GET_SIGNING_CERTIFICATES)`) and the archive's. Compare the SHA-256 of each certificate in `getApkContentsSigners()`.
- **Same set -> will pass the key check.**
- **Different set, and the archive's `signingInfo.hasPastSigningCertificates()` with the installed certificate in `getSigningCertificateHistory()` -> probably a rotation; let Android decide** (the capability bits may or may not allow it).
- **Different set otherwise -> warn: "signed by a different publisher; Android will refuse the update"**, but still let the user try, because a false "different" (for example a rotation the lineage handles) is possible. Obtainium does exactly this: a mismatch warns in the foreground with an "install anyway" choice and blocks in the background [C, S34, S38]. `PackageManager.hasSigningCertificate(pkg, sha256, CERT_INPUT_SHA256)` is the public API for "has this installed package proven to be signed by this certificate", including past certificates [C, S36].
- Multiple signers: compare as a set; `hasMultipleSigners()` marks it [C, S37].
- v1/v2/v3 only matter for the *source* of the certificate; the comparison is by certificate. v3 lineage matters only for rotation [C, S37].

---

## 7. A running game, and Quest specifics

- **Running game:** "By default, all installs will result in the package's running processes being killed before the install completes" [C, S13]. `setDontKillApp(true)` only affects sessions that add splits [C, S13]. So an update closes the game, and unsaved progress is lost.
- **Update at a quiet moment:** Android 14 added `InstallConstraints` and `commitSessionAfterInstallConstraintsAreMet()`, which lets an installer commit "when the user is no longer" using the app [C, S29: Android 14 features]. QuestShelf could use it to wait while the game is in use; whether the Quest build implements it and how it detects "in use" for a VR app is **not documented** [?]. It requires API 34, which matches the headset.
- **Launcher state:** nothing sourced. Reports of sideloaded apps not showing or not launching after Horizon OS updates exist (v54, v66) but are about OS updates, not app updates [C that the threads exist, S39]. [?]
- **Entitlement checks after an update:** nothing sourced for sideloaded apps. For store apps Meta documents entitlement checks as an app-side Platform SDK call; a forum thread says the store updated a running test build in place [C, S9]. Whether a game's own license/entitlement check is affected by QuestShelf becoming the installer of record is [?].
- **Meta policy note (new since the archive research):** Meta delisted "VR Android File Manager" from the Horizon Store in August 2025, saying the app "facilitates the installation of other apps" [C, S40]. QuestShelf is itself sideloaded, so this does not apply, but it explains why on-headset installers are not available from the store.

---

## 8. How established updaters do it (design reference only)

**Obtainium** (GPL-3.0; last repo push 2026-12-18) [C, S34, S38, S41]:
- Detects updates by comparing the version the app's source (release page) reports with the installed version; it has a mode that uses the installed `versionCode` as the installed version [C, S38 `realInstalledVersionOf`].
- Checks in the background with WorkManager at a user-set interval (a zero interval disables it); failed checks are retried (up to 4 attempts, waiting at most 30 s) [C, S38].
- Silent installs only when its own installer is the installer of record, SDK >= 31 and the installed app's target SDK >= device SDK - 3; otherwise it notifies [C, S34].
- Signature handling: reads the installed certificates with `GET_SIGNING_CERTIFICATES`; before installing, compares the downloaded APK's certificate hashes; a user-supplied allowed-hash list is a hard block; a mismatch with the installed app shows a dialog with an "install anyway" option in the foreground and is **blocked** in the background [C, S34 `_verifyDownloadedApkSignatures`].
- Downgrades: compares version codes itself before installing; a downgrade throws a downgrade error and deletes the downloaded file, unless a helper app that lets Android downgrade is installed [C, S34].
- Installers are pluggable (stock, Shizuku, root, external) [C, S41 tree listing].

**F-Droid client** [secondary only]: forum and issue threads say it refuses to install a version whose signature differs from the installed one ("I can't install that version because apk signature does not match") and gives no override; since 1.20 only the preferred repository is used for updates, which can make an update appear stuck [C that the threads say so, S42]. I did not read its source.

**Take-aways for QuestShelf (facts, not decisions):** check signature and downgrade before bothering the user; explain refusals in plain words and never suggest uninstalling without saying saves are lost; make the background/silent path stricter than the foreground path; keep a retry limit for failed checks.

---

## 9. Where the current QuestShelf code would misbehave during an update

Checked in the current tree (`feature/updater`). Severity: **A** can lose data or install the wrong thing; **B** wrong or misleading result; **C** minor.

1. **A: `ApkInstaller.kt:71-72` tells the user to uninstall.** For `STATUS_FAILURE_CONFLICT` the message ends "Uninstall that one first". For an update that is the action that deletes the saves. `InstallMessages.kt:15` only replaces the text when the game is archived, so an installed game gets the old advice. A signature mismatch is the common update failure (section 1).
2. **B: `ApkInstaller.kt:74` mislabels a downgrade.** Android maps `INSTALL_FAILED_VERSION_DOWNGRADE` to `STATUS_FAILURE_INVALID`, not CONFLICT (`PackageManager.installStatusToPublicStatus`, S21), so a downgrade shows "The APK is damaged or does not match the catalog entry (...)". The line 72 text that says "different signature or a downgrade" never applies to a downgrade. `InstallResult.Failure.isConflict` (`ApkInstaller.kt:60`) is false for a downgrade, so `installFailureMessage` (`InstallMessages.kt:15`) will not give the archive wording for a downgrade either, only for a signature mismatch.
3. **A: `FileDownloader.kt:38` reuses any finished-looking file.** `dest.isFile && (file.size <= 0 || dest.length() == file.size)` returns without checking the checksum. Downloads live in `downloads/<safeId>/` (`GameTaskManager.kt:112-117`), keyed by game id only, so a leftover `my-game.apk` of the old version (an earlier failed cleanup, `GameTaskManager.kt:329-335`) is treated as the new version when the catalog gives no size, or the same size. The wrong APK is then installed (refused by Android if lower, accepted if it happens to be valid and newer than installed).
4. **A: `FileDownloader.kt:48-58` resumes a `.part` file from an older version.** A `<name>.part` left by an earlier download of the same file name is resumed with a Range request. If the file at the same URL changed (a new version published at a stable URL), the result is old head + new tail. It is caught only if the catalog size or `sha256` is given (`:75-86`); with neither, a corrupt APK is installed.
5. **B: `GameTaskManager.kt:220-229` (`stateFromDisk`) and `:173-187` (`restore`).** A leftover folder is reported `ReadyToInstall` when every pending file exists by name (`isFile`), with no size or checksum check, so a stale previous-version APK counts as "downloaded". `restore` then offers Install for it.
6. **B: `ObbInstaller.kt:32-35` (`isInPlace`) and `GameTaskManager.kt:210-211` (`pendingFiles`).** An OBB is skipped when a file with the same name exists and either the size matches or the catalog gives no size (`file.size <= 0`). `sha256` is ignored. For an update that re-uses a file name with new content (same size, or no size in the catalog) the old OBB is silently kept. Section 3 gives the stricter rule.
7. **B: `ObbInstaller.kt:51-102` never deletes anything.** A new version that renames its OBB (`main.12...obb` to `main.13...obb`) leaves the old multi-GB file in `Android/obb/<pkg>`. Storage shows it as game data of an installed app; nothing removes it.
8. **B: install order in `GameTaskManager.kt:304-325`.** The APK is installed first and the OBB afterwards. For an update the new APK runs between the install and the OBB copy; if the copy fails or the user launches early, the game starts with old or missing data. If the copy fails after the APK install, `needsApk` is false on retry (`:238-239`) which is correct, but the game stays installed in that half-updated state with `TaskState.Failed`. Android requires the OBB name to match what the new APK looks for, so for renamed OBBs the new APK cannot use the old file at all [I from S27].
9. **C: `GameTaskManager.kt:238-239` ("skip the APK if this version is installed").** It compares against `installedApps.versions.value`, which `InstalledApps.refresh()` fills asynchronously (`InstalledApps.kt:54-58`). After an update `refresh()` is called at `GameTaskManager.kt:327` and `Done` is set immediately at `:328`; the library can briefly show "Update" again until the broadcast-driven refresh completes. The rule is also written for `==`: when the installed version is **higher** than the catalog's (`installed > game.versionCode`) `statusOf` shows Installed (`Common.kt:118`), but a task restarted from disk (`restore`, `Try again` on a stale failed task) would still try to install the older APK and fail with the downgrade message of item 2.
10. **B: free-space check, `GameTaskManager.kt:255-266`.** It needs `(total - onDisk) + apk sizes + 256 MiB`. For an update the old copy is already on disk and is replaced, so the estimate is not too low for the APK. It does **not** account for the OBB swap in `ObbInstaller` (`:66-98`): the new file is moved or copied to `<name>.tmp` next to the old one, so while it is swapped both the old and the new OBB exist (if the move is a rename on the same volume it costs nothing; if it falls back to a copy it costs the OBB size again) [I; whether the move is a rename here is not tested]. The check also measures `dir.usableSpace` of the downloads folder only; nothing verifies it equals the free space the installer needs (no source states where the installer stages the file) [?].
11. **B: no check of the downloaded APK before the system dialog** (`GameTaskManager.kt:241-246` goes straight to `apkInstaller.install`). Wrong package name is caught by Android (`setAppPackageName`, `ApkInstaller.kt:93`, `INSTALL_FAILED_INVALID_APK`), but a signature mismatch or downgrade is only discovered after the session is written and committed, with the old messages (items 1 and 2).
12. **C: nothing detects a running game** (`Common.kt:381-384` offers Update next to Open at all times). The update will kill it (section 7). `InstalledApps.kt` has `launch()` only.
13. **C: silent-update throttle.** `ApkInstaller.kt:92-97` always requests `USER_ACTION_NOT_REQUIRED`. A retry or a second game within 30 seconds of a previous silent update of the *same package* shows the dialog (`STATUS_PENDING_USER_ACTION`, handled at `:44-51`); only a problem if the app is not in the foreground at that moment (`GameTaskManager.kt:241` guards the start only).
14. **C: `Common.kt:116-122` (`statusOf`).** Version code 0 in the catalog means no update is ever offered (`installed < 0` is false) and the "skip" check `game.versionCode > 0` (`GameTaskManager.kt:239`) never skips. That is consistent, but the owner should know a catalog entry without `versionCode` cannot be updated by this UI [I].
15. **A (design): `Common.kt:381-387` Update button runs the normal pipeline.** If the update fails after the new APK's download, `cancel` ("Delete download", `:358`) throws away the multi-GB download. It does not touch the installed game or its saves (it only deletes the download folder, `GameTaskManager.kt:153-165`), so this is not data loss, only wasted bandwidth.

---

## Open risks that only a real headset test can settle

1. **Does an update keep `Android/data/<pkg>` and `Android/obb/<pkg>` on Horizon OS?** The conclusion comes from AOSP 14 code (S1, S2, S14), not a device. Test with a game that writes a save in both internal and external storage, update with a newer APK, compare.
2. **Does the confirmation dialog appear on update?** And does `USER_ACTION_NOT_REQUIRED` work when QuestShelf is the installer of record, for a game that targets API 31 or higher? What does `getInstallSourceInfo(pkg)` return for a game installed by QuestShelf, by adb, and from the Meta store (installer, initiating package, update owner)?
3. **Signature of store builds.** Is a store-installed game's certificate equal to the developer's own signing key, or does Meta re-sign? If an owner's APK for a store-installed game is refused, what exactly does the system say?
4. **Does an update kill a running game, and does the game's own entitlement or license check still pass afterwards** (sideloaded games, games installed from the store, games that were installed by QuestShelf)?
5. **Does `setDontKillApp` / `InstallConstraints.commitSessionAfterInstallConstraintsAreMet` exist and behave on the Quest build?** What is "in use" for a VR app?
6. **Status codes for the two common refusals** (a different key, a lower version code) on this OS build: expect CONFLICT and INVALID (S21), confirm, and record the exact detail strings.
7. **OBB behaviour across versions:** how many of the owner's actual games keep their OBB name between versions, and does the game accept an OBB whose number differs from the new `versionCode`?
8. **Cost of `getPackageArchiveInfo` with signing certificates on a 1 to 4 GB APK** (time, memory) on a Quest 3, and whether it returns null on any of the owner's APKs.
9. **Free space:** peak storage during an update of a large game (download + staging + old + new OBB temp).
10. **Does the Meta store update a sideloaded QuestShelf-updated game in place** (for games that also exist in the store), and does that affect the saves?

---

## Where sources conflict or I could not confirm

- **Meta's installer / update owner on Horizon OS:** nothing found. **Meta re-signing:** nothing found; Meta's packaging page says only that all versions must use the same certificate and that a mismatch is only detected when a later build is uploaded [C, S8].
- **Quest-specific behaviour of `USER_ACTION_NOT_REQUIRED`, `InstallConstraints`, `setDontKillApp`:** no report found.
- **Runtime-permission and Keystore behaviour on update:** I read the replace and uninstall code paths and conclude "kept", but no document states it; I mark these inferred.
- **The exact detail text on Quest** for signature and downgrade refusals comes from AOSP source; Horizon OS may differ.
- **Android's own doc sample for expansion files** uses `mainVersion` in the patch file name, which looks like a documentation error; I relied on the naming rule in the text.
- **Obtainium's behaviour is from its current `main` branch source (read 2026-12-19), not a release;** the F-Droid statements come from forum threads, not its code.
- **Not researched:** whether any Quest game uses split APKs; zsync/casync style delta download; a streaming bspatch for large files; the Android 15+ developer verification service mentioned in the Android 16 docs I saw (`setExtensionParams`, `getDeveloperVerificationServiceProvider`), which does not apply to the Android 14 headset.

---

## Sources

- S1 AOSP `DeletePackageHelper` (keep-data handling; data destroyed only without `DELETE_KEEP_DATA`; `clearKeystoreData` in the per-user path): https://github.com/aosp-mirror/platform_frameworks_base/blob/android14-release/services/core/java/com/android/server/pm/DeletePackageHelper.java
- S2 AOSP `ReconcilePackageUtils` (replace installs delete the old package with `DELETE_KEEP_DATA`): https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/services/core/java/com/android/server/pm/ReconcilePackageUtils.java
- S3 AOSP `PackageManagerServiceUtils.verifySignatures` (capability checks, "signatures do not match newer version"): https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/services/core/java/com/android/server/pm/PackageManagerServiceUtils.java
- S4 AOSP `PackageManager` constants incl. `INSTALL_FAILED_PERMISSION_MODEL_DOWNGRADE`: https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/core/java/android/content/pm/PackageManager.java
- S5 AOSP `PackageInstallerSession` (inherit-existing validation, `assertPackageConsistentLocked`, "Existing signatures are inconsistent", `setDontKillApp` handling, user-action computation): https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/services/core/java/com/android/server/pm/PackageInstallerSession.java
- S6 Same file, lines around `INSTALL_FAILED_INVALID_APK ... version code ... inconsistent with` (`assertPackageConsistentLocked`).
- S7 bsdiff/bspatch memory requirements: https://www.daemonology.net/bsdiff/
- S8 Meta packaging requirements (v2 signing, same certificate): https://developers.meta.com/vr/resources/vrc-quest-packaging-2/
- S9 Meta forum, store updating a running test APK: https://communityforums.atmeta.com/discussions/dev-quest/quest-updates-to-oculus-store-build-while-im-trying-to-run-a-test-apk/1072355
- S10 `PackageInstaller.SessionParams` reference (`setRequireUserAction`, `setRequestUpdateOwnership`, `MODE_INHERIT_EXISTING`, `setDontKillApp`, `setAppPackageName`, `setPermissionState`): https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams
- S11 Obtainium stock installer (conditions as implemented): https://raw.githubusercontent.com/ImranR98/Obtainium/main/lib/installers/stock_installer.dart
- S12 AOSP `SilentUpdatePolicy` (30 s throttle): https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/services/core/java/com/android/server/pm/SilentUpdatePolicy.java
- S13 Same as S10 (`setDontKillApp`: "By default, all installs will result in the package's running processes being killed").
- S14 AOSP installd `destroyAppData` (deletes `Android/data`, `Android/media`, `Android/obb`): https://android.googlesource.com/platform/frameworks/native/+/refs/heads/android14-release/cmds/installd/InstalldNativeService.cpp
- S15 AOSP `InstallPackageHelper` (commit of a replace; `clearAppDataLIF` with `FLAG_CLEAR_CODE_CACHE_ONLY`; update-owner handling lines ~330-420): https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/services/core/java/com/android/server/pm/InstallPackageHelper.java
- S16 Same file, update-owner rules (clears owner when the installer differs).
- S17 Same file, `PrepareFailure(INSTALL_FAILED_UPDATE_INCOMPATIBLE, "New package has a different signature: ...")`.
- S18 `PackageManagerServiceUtils.isDowngradePermitted` (same file as S3).
- S19 `PackageManagerServiceUtils.checkDowngrade` ("Update version code ... is older than current ...", same file as S3).
- S20 Android 15 behaviour changes (minimum target SDK 24): https://developer.android.com/about/versions/15/behavior-changes-all
- S21 `PackageManager.installStatusToPublicStatus` (same file as S4; downgrade maps to `STATUS_FAILURE_INVALID`, update-incompatible to `STATUS_FAILURE_CONFLICT`).
- S22 `PackageManager.installStatusToString` (same file as S4).
- S23 Android Developers Blog, file-by-file patching: https://android-developers.googleblog.com/2016/12/saving-data-reducing-the-size-of-app-updates-by-65-percent.html and https://android-developers.googleblog.com/2016/07/improvements-for-smaller-app-downloads.html
- S24 `MODE_INHERIT_EXISTING` text: same page as S10.
- S25 AOSP session `openWrite` (file mode 0644): same file as S5.
- S26 Android APK expansion files (naming, location, rules): https://developer.android.com/google/play/expansion-files
- S27 Meta tech note, expansion files with Unity: https://developers.meta.com/horizon/blog/tech-note-expansion-files-with-unity/
- S28 Unity manual, OBB support (2021.1): https://docs.unity3d.com/2021.1/Documentation/Manual/android-OBBsupport.html
- S29 Android 14 features (update ownership, `InstallConstraints`): https://developer.android.com/about/versions/14/features
- S30 AOSP `PackageInstallerSession.computeUserActionRequirement` and `checkUserActionRequirement` (same file as S5).
- S31 AOSP `PackageManagerService.isUpdateOwnershipEnforcementAvailable`: https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/services/core/java/com/android/server/pm/PackageManagerService.java
- S32 Meta community / developer forum posts on `INSTALL_FAILED_UPDATE_INCOMPATIBLE` on Quest: https://communityforums.atmeta.com/discussions/Questions_Discussions/unable-to-test-app-because-conflicting-package/1372204 (read only through a search result summary).
- S33 `UPDATE_PACKAGES_WITHOUT_USER_ACTION` and `ENFORCE_UPDATE_OWNERSHIP`: https://developer.android.com/reference/android/Manifest.permission
- S34 Obtainium install provider (`_verifyDownloadedApkSignatures`, downgrade check): https://raw.githubusercontent.com/ImranR98/Obtainium/main/lib/providers/apps_provider_install.dart
- S35 `ApplicationPackageManager.getPackageArchiveInfo` and `PackageParser.parsePackage`/`collectCertificates` (android14-release): https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/core/java/android/content/pm/PackageParser.java and https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/core/java/android/app/ApplicationPackageManager.java
- S36 `PackageManager` reference (`getPackageArchiveInfo`, `GET_SIGNING_CERTIFICATES`, `GET_SIGNATURES` deprecated, `hasSigningCertificate`): https://developer.android.com/reference/android/content/pm/PackageManager
- S37 `SigningInfo` reference: https://developer.android.com/reference/android/content/pm/SigningInfo
- S38 Obtainium apps provider (WorkManager, retries, installed version, signing flags): https://raw.githubusercontent.com/ImranR98/Obtainium/main/lib/providers/apps_provider.dart
- S39 Meta community threads on sideloaded apps after OS updates: https://communityforums.atmeta.com/discussions/GamesApps/apk-sideloaded-apps-not-launching-on-quest-3-after-v66-update-%E2%80%94-anyone-else-faci/1357041 and https://communityforums.atmeta.com/discussions/dev-quest/apps-from-unknow-sources-not-showing-after-updating-v54/1055225 (search-result summaries only)
- S40 UploadVR, Meta delists an APK-installing app: https://www.uploadvr.com/meta-delists-quest-app-let-you-install-apks-without-pc/
- S41 Obtainium repository (GPL-3.0; installers folder: stock, Shizuku, root, external): https://github.com/ImranR98/Obtainium
- S42 F-Droid forum and issue threads on signature mismatch and repo priority: https://forum.f-droid.org/t/f-droid-client-blocks-updating-apps-if-signature-does-not-match/19506 and https://gitlab.com/fdroid/fdroidclient/-/issues/1208 (search-result summaries only)
