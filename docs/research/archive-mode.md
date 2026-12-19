# Archive mode research: keeping saves when a game is removed

Researched 2026-12-19 for QuestShelf (non-system Kotlin app on Quest 3; minSdk 29, targetSdk 34).
Nothing here was run on a headset. Where a statement is about Quest behaviour and no source tested it, it says so.

Legend: **[C]** confirmed by the linked source. **[I]** my inference from sources (reasoning stated). **[?]** could not confirm.
Link keys like `[S1]` point to the Sources list at the end.

---

## Summary and recommendation

**Recommendation: build archive mode on `pm uninstall -k` (uninstall keeping data), executed with shell (uid 2000) privileges on the headset. Do not wait for Android 15 archiving, and do not make backup-and-restore the primary mechanism.**

- Android 15's `requestArchive` is API 35 [C, S1]. Horizon OS is Android 14 (API 34) since v76 [C, S2]. The API does not exist on the headset. [I] There is no sign Meta is moving to Android 15 (nothing found either way).
- `pm uninstall -k` is the same primitive the Android 15 archive uses internally (`DELETE_KEEP_DATA`) [C, S3]. In AOSP 14 it keeps the internal data dir, and (by code reading) `Android/data/<pkg>`, `Android/media/<pkg>` and `Android/obb/<pkg>` too [C for the code, I for the combined effect, S4, S5]. It also keeps the package record, so reinstalling needs the same signing key and a version code that is not lower [C, S6, S7].
- It is the only option that protects saves in internal storage (`/data/data/<pkg>`), which the shell cannot read or copy [C, S8]. A backup/restore approach cannot reach those.
- Shell privilege has to come from an ADB connection to the headset's own adbd. Evidence on Quest 3 is strongest for an **embedded ADB client talking to `127.0.0.1:5555`** (two independent open-source projects report it working on a Quest 3, one of them very new) [C, S9, S10]. Shizuku is a possible second backend, but its standard pairing flow is reported broken on Horizon OS v83+ and the issue is still open [C, S11]. Either way **a PC is needed once** (`adb tcpip 5555` and `pm grant ...WRITE_SECURE_SETTINGS`), and the reboot story is weak: something has to be re-done or re-approved after every restart [C, S9, S10, S12].
- Design implication: archive mode must be an optional "Advanced" feature with a clear "privileged helper is connected / not connected" state. The app must keep working without it (normal uninstall, with the existing warning that saves are lost).

Facts I am least sure of are listed in "Open risks that only a real headset test can settle".

---

## 1. Platform and the Android 15 archive API

**Which Android?** Meta's publishing guide: "All Horizon OS releases since HzOS version 76 on April 2025 have used Android 14 (SdkVersion 34). Previous Horizon OS versions used Android 12 (SdkVersion 32)." [C, S2]. Independent reports describe a Quest 3 as "Horizon OS, Android 14" [C, S10]. I found no source for an Android 15 base [?].

**Does it expose `requestArchive` / `requestUnarchive`?** Both are "Added in API level 35" [C, S1]. Android 14 is API 34, so a normal Quest 3 does not have them [I, from S1 + S2]. Calling them would throw `NoSuchMethodError`; guard with `Build.VERSION.SDK_INT >= 35` if ever used.

**What the API requires (for reference, if Meta ever ships Android 15):**
- Caller needs `DELETE_PACKAGES` or `REQUEST_DELETE_PACKAGES` for `requestArchive`; `INSTALL_PACKAGES` or `REQUEST_INSTALL_PACKAGES` for `requestUnarchive` [C, S1]. QuestShelf already declares both REQUEST_ permissions.
- Documented effect: "the apps APKs and cache are removed from the device while the user data is kept" [C, S1].
- AOSP `PackageArchiver` does not require the caller to be the installer of record. It does require that a "responsible installer" exists (update owner, else installer package), that this installer has a receiver for `ACTION_UNARCHIVE_PACKAGE`, that the app is not a system app and has a launcher activity; the receiver check is skipped when the caller is shell [C, S13 (summary of source), re-read the file before relying on details]. The unarchive request goes to that installer [C, S1].
- So even on Android 15, QuestShelf would only be able to archive apps it installed itself (it would have to be their installer of record and implement the unarchive receiver) [I]. Games installed some other way would fail.
- Whether archive keeps `Android/data` and `Android/obb` is **not stated** in the sources I read: the Javadoc says "user data" and `PackageArchiver` only passes `DELETE_ARCHIVE | DELETE_KEEP_DATA` [C, S13]; the external-dir behaviour follows from section 3 [I].

**Usable here? No.** Treat it as a future code path behind an SDK check, not the design.

---

## 2. Getting shell privileges on the headset

Common to all options: the privilege is "ADB shell" (uid 2000), so it can do what `adb shell` can do and no more [C, S8]. Shell cannot read other apps' `/data/user/0/<pkg>` [C, S8].

### 2a. Shizuku

| Item | Finding |
| --- | --- |
| Library | `dev.rikka.shizuku:api` and `dev.rikka.shizuku:provider`, latest on Maven Central **13.1.5** (index last updated 2023-09-21) [C, S14]. App/server (Shizuku manager) latest release **v13.6.0**, 2025-05-25, last repo push 2025-06-18 [C, S15]. |
| Licence | Shizuku app: Apache-2.0 [C, S15, S16]. Shizuku-API repo: MIT per its LICENSE file [C, S17]. The Shizuku README restricts using the name "Shizuku" or its app ID/permissions as your own [C, S16]. |
| Maintenance | The Shizuku app has had no commits since mid-2025 (as of today, 2026-12-19) [C, S15]. The API repo had a push on 2026-11-19 [C, S17], so it is not dead, but the Maven artifact is from 2023. |
| Android requirement | Shizuku needs Android 6+; start-from-device (wireless debugging) needs Android 11+ [C, S18, S19]. Quest 3 is Android 14. |
| How it is started (stock Android) | Enable Developer options, turn on Wireless debugging, pair from Shizuku via "Pair device with pairing code" (code typed into a Shizuku notification), then press Start. Shizuku's own text: the pairing dialog needs split-screen, "Wireless debugging is automatically disabled when network changes", and "do not disable Developer options or USB debugging, or Shizuku will be stopped" [C, S18, S20]. The alternative is `adb shell sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh` from a PC [C, S18]. |
| Survives reboot? | **No.** "the startup steps need to be performed again after each reboot" [C, S18]; also "On non-rooted devices, Shizuku needs to be manually restarted with adb every time on boot" [C, S19]. |
| Does it work on Quest 3 today? | **Unclear / conflicting.** (1) Shizuku issue #2114 (open, 6 comments, opened 2026-05-27): on Horizon OS v83+ on Quest 3, "Meta blocked the Intent to open the pairing screen", the notification input field never appears, and the in-app dialog never opens because of its `displayId > 0` and multi-window checks. A user-proposed patch (always use the in-app pairing dialog, pair manually from Developer Options > Wireless Debugging) was reported working by one commenter, but no maintainer response and nothing merged [C, S11]. Issue #1888 reports the same on Quest 2 [C, S21 via search result, not opened]. (2) A Japanese write-up (note.com) shows Shizuku + aShell working on Quest for "v74 and later": open Settings with Activity Launcher, unlock Developer Options, use Wireless debugging, **pair with the old Shizuku 11.5.0**, then start with 13.6.0; the author says it "works normally even after a restart", and calls it unsupported/at-own-risk [C for what it says, S22]. That "after a restart" claim contradicts S18/S19; the author may mean "after restarting you can start it again". [?] |
| Quest-specific problems | Pairing flow (above). "Please allow notifications to pair Shizuku" cannot be satisfied because Shizuku is not listed in notification settings on v74+ [C, S22]. Quest has no normal Settings page for Wireless debugging according to two other projects [C, S9, S10], while S22 reaches Developer Options through Activity Launcher; these two accounts conflict [?]. |
| User steps | Install Shizuku; get Developer Options reachable; pair (needs a workaround on Quest); start; grant QuestShelf permission in the Shizuku prompt. Repeat the start (and maybe pairing) after every reboot. |

### 2b. Embedded ADB client to the headset's own adbd

| Item | Finding |
| --- | --- |
| Libraries | **libadb-android** (MuntashirAkon): JitPack `com.github.MuntashirAkon:libadb-android:3.1.1` plus `org.conscrypt:conscrypt-android:2.5.3`; tags 3.1.1 / 3.1.0 / 3.0.0; no GitHub "Release" objects, JitPack only; commits as recent as 2026-12-14 [C, S23, S24]. Licence: dual GPL-3.0-or-later or Apache-2.0, with a README note that the Apache option has an LGPL dependency; README says it "has never gone through a security audit" [C, S23]. **dadb** (mobile-dev-inc): `dev.mobile:dadb:2.0.0` on Maven Central (2026-06-22), Apache-2.0; supports shell, install/uninstall, push/pull over adb TCP with your own `AdbKeyPair`; its README does not mention TLS or pairing [C, S25, S26]. |
| What it connects to | adbd on the headset itself, `127.0.0.1:5555` (classic TCP mode, RSA key auth) or the Wireless-debugging TLS port on loopback. libadb-android covers both (pairing + TLS); dadb covers TCP only as far as its README says [C, S23, S25]. |
| Proven on Quest 3? | Yes, by two projects, both new: **Quest Keepalive** (MIT, created 2026-12-17, v0.2.0 2026-12-18, 0 stars): generates its own RSA key, connects to `127.0.0.1:5555`, user approves "Allow USB debugging?" with "Always allow" once; "Only a Quest 3 on Horizon OS (Android 14) is documented as tested" [C, S9]. **DroidDeck PR #3445** (GPL-3.0 repo): same approach on a Quest 3; author tested that a fresh key is rejected on the wireless-debugging port until it has been accepted once via port 5555, after which wireless debugging accepts it too [C, S10]. Neither has had time to be field-proven [I]. |
| One-time setup (PC needed) | From a PC over USB: `adb tcpip 5555`, and `adb shell pm grant <pkg> android.permission.WRITE_SECURE_SETTINGS` (so the app can flip `adb_wifi_enabled`). Then open the app and accept "Allow USB debugging?" with "Always allow" [C, S9, S10]. Meta's own docs describe `adb tcpip <port>` for Wi-Fi ADB and "Always allow from this computer" [C, S27]. |
| After a reboot | `adb tcpip 5555` is lost. Keepalive re-enables adb over Wi-Fi (port 5555 or the wireless port) using the secure-settings grant; the key and grant survive; **Horizon OS asks "Allow wireless debugging on this network?" again after every restart**, and Keepalive offers an optional accessibility service that taps Allow by screen position, which it itself calls fragile [C, S9]. DroidDeck: after reboot, port 5555 is closed; it turns Wireless debugging on, scans loopback for the port, the user accepts Meta's popup (it waits up to 30 s), then trusted-key reconnect works [C, S10]. So: **no PC after the first time, but one tap on a system prompt per boot** (which also needs Wi-Fi up) [I, combining S9 and S10]. |
| Other facts | Android 14 background-start limits matter for any boot service [C, S9]. adb over TCP is unencrypted; "Never expire adb authorizations" setting would apply to all keys [C, S9]. App Manager (same author as libadb-android) closed its own "no pairing prompt on Quest 3" issue on 2026-09-01 with a commit "Re-add split-screen based pairing" in v4.1.1 [C, S28, S29]. |

### 2c. How existing on-headset Quest tools get privileges

| Tool | Mechanism | Evidence |
| --- | --- | --- |
| Quest Keepalive (MIT) | Own ADB client to `127.0.0.1:5555`, `WRITE_SECURE_SETTINGS` | [C, S9] |
| DroidDeck (GPL-3.0; Quest path is experimental, not an installer) | Own ADB client to loopback, `WRITE_SECURE_SETTINGS`, key trusted via 5555 first | [C, S10] |
| App Manager (GPL-3.0) | libadb-android; wireless-debugging pairing, split-screen pairing fallback from v4.1.1; maintainer says Permission Manager X scans for the port and shows its own pairing-code prompt in-app | [C, S28, S29] |
| Shizuku + aShell | Shizuku started via wireless debugging, per a community write-up (v74+) | [C, S22] |
| VR Android File Manager (Horizon Store), Quest APK Installer (itch.io), AnExplorer, Mobile VR Station | Installers/file managers marketed as "no PC". I could not establish their mechanism. UploadVR says only "no PC, no developer mode" and does not say how installs work; AnExplorer's page returned HTTP 403 and its Android/data/obb claims come from a search snippet only [C for what UploadVR says, S30; ? for mechanism]. Probably the normal system install prompt (like QuestShelf today) [I]. |

I did not find any on-headset tool that installs silently or reads other apps' `Android/data` without one of the ADB routes above [?, absence of evidence].

---

## 3. `pm uninstall -k` on Android 14 (AOSP `android14-release`)

`pm uninstall -k` sets `DELETE_KEEP_DATA` [C, S31 (`PackageManagerShellCommand`)]. Defaults: user = all users, versionCode = highest [C, S31]. I could not retrieve the exact help sentence for `-k`; secondary sources describe it as "keep the data and cache directories" [C, S32 snippet].

**What is kept / removed** (from `DeletePackageHelper`, `RemovePackageHelper`, `InstalldNativeService`):

| Item | Result | Basis |
| --- | --- | --- |
| Internal app data (`/data/user/0/<pkg>`, DE and CE) | **Kept.** `destroyAppDataLIF(... FLAG_STORAGE_DE\|CE\|EXTERNAL)` is only called when `DELETE_KEEP_DATA` is not set | [C, S4, S33] |
| `/sdcard/Android/data/<pkg>` | **Kept** (I). The same `destroyAppData` call is the code that deletes `Android/data`, `Android/media` and `Android/obb/<pkg>` (`installd`), and it is skipped under keep-data. Residual risk: something outside these three files (e.g. MediaProvider reacting to the package-removed broadcast) could still clean up; I did not check | [C for installd code, S5; I for the conclusion] |
| `/sdcard/Android/obb/<pkg>` | **Kept** (I), same reasoning | [C S5; I] |
| The APK (base and splits) | **Removed** (package code path is removed; `ps.setPkg(null)` when no other user has it) | [C, S4] |
| Package record (`PackageSetting`) | **Kept.** `mSettings.removePackageLPw` is inside the `DELETE_KEEP_DATA == 0` branch, so the record stays; the per-user installed flag is set false | [C, S4, S33] |
| Keystore entries, preferred activities, domain verification, runtime-permission state | **Removed even with `-k`** (run unconditionally in the per-user loop). Games that keep a login token in Android Keystore will lose it | [C, S4] |
| Broadcast info | `outInfo.mDataRemoved` stays false under keep-data | [C, S4] |

**How it appears afterwards:** `pm list packages -u` ("also include uninstalled packages") lists it [C, S31]; `PackageManager.MATCH_UNINSTALLED_PACKAGES` is the flag it maps to [C, S31]. A `getPackageInfo(pkg, MATCH_UNINSTALLED_PACKAGES)` should return an entry whose `ApplicationInfo.flags` lacks `FLAG_INSTALLED` [I; I did not verify the flag]. QuestShelf declares `QUERY_ALL_PACKAGES`, so visibility is fine [C, manifest]. The ghost has no APK, so no icon/label from the package manager; QuestShelf must keep its own metadata [I].

**On reinstall:**
- The install goes down the "new package" branch (`replace == false`) because the package is not in `mPackages`, but `preparePackageLI` still looks up the retained `PackageSetting` and runs `verifySignatures` against it. A different signing key therefore fails the install [C, S6]. (The exact error string for this path was not visible in the part of the file I read [?].)
- Downgrade: `InstallPackageHelper` takes the "data owner" package from the retained setting and runs `checkDowngrade` unless a downgrade is permitted, giving `INSTALL_FAILED_VERSION_DOWNGRADE` ("Downgrade detected") [C, S6]. `isDowngradePermitted` exists specifically because "the package will get access to data left on the device by its predecessor"; it is true only for debuggable predecessors with an explicit request [C, S7]. **So after archiving, QuestShelf can only restore the same or a newer versionCode.** If the catalog later offers an older build, the user must delete the kept data first.
- Data is "reattached" simply because the directory is still there and the app ID is retained [I]. Ownership problem: the retained `PackageSetting` keeps the same appId/uid, so file ownership stays valid [I]. After install, `StorageManagerService.prepareAppDataAfterInstall` re-fixes ownership of an existing `Android/obb/<pkg>` dir for the (new) uid [C, S34].

**Removing kept data later:**
- `pm uninstall <pkg>` without `-k`: `deletePackageX` only requires that a `PackageSetting` exists; I saw no "must be installed" check in the first part of the method [C for what I read, S33]. I did not trace the rest, so whether it fully wipes an already-uninstalled-with-data package is **[?]**.
- The robust fallback, [I]: delete `/sdcard/Android/data/<pkg>`, `/sdcard/Android/obb/<pkg>` with shell file operations, and for internal data **reinstall the APK and then plain uninstall** (full uninstall without `-k` goes through `destroyAppDataLIF` with all storage flags [C, S4]). This needs the APK again, so QuestShelf may want to keep a record that makes this possible.
- `pm clear` needs an installed package [I].

**Known failure modes (all [I] unless linked):**
- Different signature or lower versionCode on reinstall (above).
- Shared-library host packages cannot be removed [C, S33]; irrelevant for games.
- System apps: `-k` semantics differ; not a concern for games [C, S4].
- Device owner / profile policies: n/a.
- Stale: kept state is lost if the user does a factory reset, and the retained record can be removed by cleanup paths I did not examine (for example, `Settings > Apps` full removal is not exposed on Quest as far as I know [?]).
- Games that re-validate ownership online (Meta entitlement checks) may refuse to run after sideload-reinstall regardless of data. Not researched.

---

## 4. Exact operations with shell privileges

All run as uid 2000 (the shell). Any ADB route yields this uid; Shizuku UserService also runs as 2000 when started via ADB [C, S35, S19].

**Uninstall, keep data:** `pm uninstall -k --user 0 <pkg>` [C, S31 for flags]. (`--user 0` makes the removal per-user, which goes through the path in S4 that keeps the record; whether `--user USER_ALL` behaves differently on a single-user headset was not examined [?].)

**Install without the confirmation prompt:** the shell holds `INSTALL_PACKAGES`, so `pm install [-r] [-d] [-g] [-t] <file>` or the session commands (`pm install-create -S <total>`, `pm install-write -S <bytes> <session> <split> <path|->`, `pm install-commit <session>`) install with no prompt [C for the command names and flags, S31; I for "no prompt" because the shell has `INSTALL_PACKAGES`, S19]. `-d` allows a downgrade only for debuggable packages [C, S31]. Installer-of-record becomes `com.android.shell` rather than QuestShelf [I], which affects update-ownership logic and any future unarchive receiver. Reading the APK: the shell can read files under `/sdcard/Android/data/dev.questshelf/...` (below) [I], or stream with `pm install -S <size> -` over stdin [I].

**Read, copy, delete another app's `Android/data/<pkg>` and `Android/obb/<pkg>`:**
- Android 11+ FUSE: `MediaProviderWrapper.cpp` has `shouldBypassMediaProvider(uid)` returning true for `SHELL_UID` (2000) and `ROOT_UID` [C, S36]; the Android/data/obb restriction lives in MediaProvider's `isUidAllowedAccessToDataOrObbPathForFuse` [C, S37]. Together: a uid-2000 process using `/sdcard/...` paths is not subject to the per-app block [I; I did not read the FuseDaemon call site; it matches the widely known fact that `adb shell ls /sdcard/Android/data` works, which I could not source]. Rename/move from SHELL goes through MediaProvider to update database rows [C, S36 comment].
- Use plain `cp -a`, `rm -rf`, `du`, `mv` via the shell [I]. Prefer copy+verify+delete over `mv` across volumes.
- QuestShelf's own `REQUEST_INSTALL_PACKAGES` already gives it write access to `Android/obb` of other packages (installer mount mode) [C, S38 (`getMountModeInternal`), consistent with the existing `ObbInstaller`]. It does not give access to `Android/data` [C, S38, S37].

**Exact per-app sizes:**
- Internal data of an **installed** app: `StorageStatsManager.queryStatsForPackage` from the app, which needs the usage-access app-op (what the README already tells users to grant) [C, S39 for the permission check]. With shell privilege the same can be granted without the user's visit to Settings: `appops set dev.questshelf GET_USAGE_STATS allow` [C, README].
- External dirs: `du -sk /sdcard/Android/data/<pkg> /sdcard/Android/obb/<pkg>` through shell [I].
- Kept data of an **archived** package: internal size cannot be read by the shell (S8) and `queryStatsForPackage` on an uninstalled package is likely to throw [I]. **Record sizes at archive time in QuestShelf's own database** and show them as "about N GB, measured when archived".
- `dumpsys diskstats` reads a cache that is refreshed by a maintenance job, so it may be stale [I; code seen: `DiskStatsFileLogger` writes `appSizes`/`appDataSizes` JSON keys, S40]. Not recommended.

**Shizuku specifics:**
- `Shizuku.newProcess` is `private` in the current API source with this Javadoc: "should only be used when you are transitioning from 'su'... planned to be removed from Shizuku API 14" [C, S41]. The 13.1.1 changelog says developers "should have to use `UserService` instead" [C, S17]. **Do not use it.**
- Supported options: (a) `ShizukuBinderWrapper` to wrap a system service binder and call it with shell identity (for example `IPackageManager`/`IPackageInstaller`; needs hidden-API access, e.g. HiddenApiRefinePlugin or a bypass library, and framework stubs) [C, S17]; (b) `bindUserService` to run your own class in a separate process as uid 2000 and talk to it over AIDL [C, S17]. Caveat from the README: the UserService process "is not a valid Android application process", so `Context` APIs such as `registerReceiver` do not work [C, S17]; the process is not killed automatically on unbind, so implement the destroy transaction (code `16777115`, `16777114` in AIDL) calling `System.exit()` [C, S17].
- For QuestShelf the lowest-risk shape is a UserService whose AIDL methods run `Runtime.exec("pm", ...)` / `cp` / `rm` / `du` and return exit code + output [I]. That avoids hidden-API work entirely. Open-source silent installers (InstallerX Revived GPL-3.0, Universal Installer GPL-3.0) do silent installs through Shizuku, but I did not read their code to see which mechanism [C that they exist, S42; ? for mechanism].
- Manifest: `rikka.shizuku.ShizukuProvider` with authority `${applicationId}.shizuku`, `multiprocess="false"`, `enabled="true"`, `exported="true"`, `android:permission="android.permission.INTERACT_ACROSS_USERS_FULL"` [C, S17]. Add `<queries><package android:name="moe.shizuku.privileged.api"/></queries>` only if you drop `QUERY_ALL_PACKAGES` [I] (the app declares QUERY_ALL_PACKAGES today).
- Permission flow: `Shizuku.addRequestPermissionResultListener`, then `if (Shizuku.isPreV11()) unsupported; if (checkSelfPermission()==GRANTED) ok; else if (shouldShowRequestPermissionRationale()) denied-forever; else requestPermission(code)`; remove the listener on destroy. Binder arrival/death via `addBinderReceivedListener` / `addBinderDeadListener`; every `Shizuku.*` call before the binder is alive throws `IllegalStateException`. `Shizuku.getUid()` is 0 for root, 2000 for ADB [C, S17].
- Minimal shape (illustrative, not for pasting): `Shizuku.bindUserService(UserServiceArgs(ComponentName(pkg, PrivilegedService::class.java.name)).daemon(false).processNameSuffix("priv").version(1), conn)`, then `IPrivileged.run(cmd: Array<String>): Result` implemented with `ProcessBuilder`. From v13 a `Context` constructor is preferred for the service class [C, S17]. API surface from memory of the README; check the demo in S43 before coding [?].
- **Embedded ADB client shape (libadb-android):** subclass `AbsAdbConnectionManager`, `setApi(Build.VERSION.SDK_INT)`, supply private key + certificate + name, `connect("127.0.0.1", 5555)` (or `autoConnect` / `connectTls` for the wireless port), then `openStream("shell:...")` to run a command; pairing via `pair(host, port, code)` [C, S23]. The key must be generated once and stored (Keystore-wrapped or in the app's private files) because the headset authorizes by key [C, S9].

---

## 5. Where Quest games keep saves, and what an archive protects

- **Unity** (most Quest games): `Application.persistentDataPath` on Android "is resolved using `android.content.Context.getExternalFilesDir`", i.e. `/storage/emulated/<userid>/Android/data/<package>/files` [C, S44; the page's formatting dropped path characters, so I am relying on the Javadoc-style wording]. Older forum threads disagree about internal vs external depending on the "Write Permission" setting and timing of permission grants [C that they exist, S45; anecdotal, Unity 5 era].
- **Unreal:** saves go under the app's files directory when "Use ExternalFilesDir for UE4Game files" is enabled, shown by a forum post as `Android/data/<pkg>/files/UE4Game/<project>/Saved/SaveGames/`; otherwise a root folder outside the package dir. All forum-level evidence, from the UE4 era; not official [C that posts exist, S46; ? for UE5/Quest].
- **Native / Java apps:** may use `getFilesDir()`, SharedPreferences, SQLite in `/data/user/0/<pkg>` (internal) [C for the directories as Meta lists them in S47].
- **Meta Cloud Backup** (store apps only as far as documented): backs up internal `getFilesDir()`/databases/shared prefs and `getExternalFilesDir()`, excludes `cache/`, `no_backup/`, `UnityCache/`, "custom folders in the app's root directory are not backed up", 100 MB limit, requires Horizon OS v35+, user can opt out, **the page does not say whether sideloaded apps are covered** [C, S47, S48]. QuestShelf cannot rely on it [I].
- **So:** `-k` keeps both internal and `Android/data` saves. A copy-based approach (section 6) protects only `Android/data/<pkg>` saves. Saves in `Android/data` are probably the majority for Unity games [I]; internal-storage saves exist for others and cannot be seen or measured by shell.
- **Can shell reach internal `/data/data/<pkg>`?** No. "Shell (ADB) cannot access other apps' data files `/data/user/0/<package>`" [C, S8]. `run-as` works only for debuggable packages [I; standard behaviour, not sourced here]. `adb backup` no longer exports app data for apps targeting API 31+ unless debuggable [C, S49].

---

## 6. Alternative or complement: copy saves out, uninstall normally, copy back

**Feasibility:** with shell privilege, `cp -a /sdcard/Android/data/<pkg> <QuestShelf external files dir>/archive/<pkg>/` before a plain uninstall, and copy back after reinstall [I]. QuestShelf can read its own `Android/data/dev.questshelf/files` without privilege, and the shell can write there as well [I].

**Advantages:** works with the normal system uninstall (no `-k`), so no kept ghost package, no signature/downgrade lock-in, no stale kernel state; a downgrade or different-signature reinstall is possible; the backup is a plain folder the user can also export.

**Pitfalls:**
1. **Internal saves not covered** (section 5), and the user would not know which games are affected [C, S8].
2. **Ownership and permissions after restore.** The target dir must be owned by the app's uid and writable by it. FUSE derives ownership from the path, so a copy made by uid 2000 through `/sdcard/...` should appear correctly owned [I]. A copy made through the raw `/data/media` path would be owned by shell and might not be writable by the app [I]. `StorageManagerService.prepareAppDataAfterInstall` repairs ownership only for **`Android/obb`** dirs after install [C, S34]; I found no equivalent for `Android/data` [?]. Test: after restore, run the game and confirm it can write and not just read.
3. **Order:** the app must not be running; restore must happen after the install finishes (the dir is created by the app/installer) and ideally before first launch. Restoring over a fresh `files/` directory needs merge rules.
4. **Timestamps, symlinks, sparse files, huge sizes.** Saves are usually small, but some games put shader caches or downloaded content in `files/`; copy size and time can be large. Offer an exclusion list (cache, `UnityCache`) [I; S47 lists these exclusions for Meta's own backup].
5. **Space:** the backup consumes storage that the user is trying to free; show its size in the Archive UI [I].
6. **Stale data:** a saved copy from an older game version restored into a newer one is the app's problem; same risk as `-k`.
7. **Keystore entries are lost either way** [C, S4].

**Conclusion:** use as a **fallback** when the package cannot be kept (different signing key, user wants to downgrade), or as an export/safety copy. Not as the primary mechanism, because it cannot protect internal saves [I].

---

## Open risks that only a real headset test can settle

1. **Does the privileged connection work on this headset's current Horizon OS?** The Quest evidence is two projects created in the last weeks plus issue threads for Horizon OS v74 to v83 [S9, S10, S11, S22]. Test: `adb tcpip 5555`, connect from an app using libadb-android or dadb to `127.0.0.1:5555`, accept the prompt, run `id` and expect `uid=2000`.
2. **Reboot behaviour end to end.** Does "Allow wireless debugging on this network?" appear every boot, does it require Wi-Fi, and can the key trust be reused without a PC? Does anything time out ("adb authorizations expire")? [C that it is reported, S9, S10]
3. **`pm uninstall -k` really keeps `Android/data/<pkg>` and `Android/obb/<pkg>` on Horizon OS.** My conclusion is from AOSP 14 code only (S4, S5). Meta may have changed it, or `MediaProvider` may delete files on package removal. Test with a game that has saves in both internal and external dirs; check with `ls`, `pm list packages -u`, then reinstall.
4. **Reinstall behaviour:** same-signature restore succeeds; internal saves visible in the game; ownership of `Android/data/<pkg>` still correct; downgrade refusal message; behaviour of `pm uninstall <pkg>` on an already-uninstalled-with-data package (does it wipe or fail?).
5. **Silent install through shell works on Horizon OS**, in particular `pm install` of a multi-split or large APK, and that installing as `com.android.shell` does not trigger a Meta policy or "unknown sources" block.
6. **Does a uid-2000 process see and modify `/sdcard/Android/data/<other pkg>` on Horizon OS** (FUSE bypass), and what is the ownership of files it creates there?
7. **Which saves do your target games actually use** (internal or `Android/data`)? Sample 5 to 10 popular titles with `adb shell ls` / `run-as`-less inspection after playing.
8. **Entitlement / DRM:** games that check Meta store ownership may not start after a shell reinstall; not covered by any source.
9. **Does Horizon OS ship Android 15 soon?** If so `requestArchive` becomes usable but still needs the installer to be the responsible installer and to handle `ACTION_UNARCHIVE_PACKAGE` [C, S1, S13].
10. **Licence compatibility.** libadb-android is GPL-3.0-or-later or Apache-2.0 (LGPL dependency note); dadb is Apache-2.0; Shizuku API is MIT; check the project's own licence plans before shipping.

---

## Where sources conflict or I could not confirm

- Shizuku on Quest: S11 (pairing broken on v83+) vs S22 (works for v74+ with a version trick and "works after restart"). Also S18/S19 say it does not survive a reboot. Unresolved.
- Whether Quest has a Wireless debugging settings page: S9/S10 say no; S22 reaches it via Activity Launcher into Developer Options. Unresolved.
- App/library versions: `dev.rikka.shizuku:api` Maven latest is 13.1.5 (2023) while the Shizuku manager app is 13.6.0 (2025); the GitHub API tag for the API repo is v12.1.0 [C, S14, S15, S17]. Pin the Maven version and test.
- Shizuku-API README claims no licence text of its own; LICENSE file is MIT; Shizuku app is Apache-2.0.
- Not confirmed at all: exact `-k` help text; exact error string for signature mismatch on a kept-data package; `getPackageInfo(MATCH_UNINSTALLED_PACKAGES)` details; anything about the mechanism of VR Android File Manager / AnExplorer; Unreal 5 save paths on Quest.
- Several AOSP source observations came from a summarizing fetch tool rather than a line-by-line read by me, notably `PackageArchiver` (S13); the `DeletePackageHelper`, `RemovePackageHelper`, `InstallPackageHelper`, `MediaProviderWrapper`, `StorageManagerService` and `InstalldNativeService` excerpts I read directly.

---

## Sources

- S1 PackageInstaller reference (requestArchive/requestUnarchive, API 35): https://developer.android.com/reference/android/content/pm/PackageInstaller
- S2 Meta publish manifest guide (Android 14 since HzOS v76; earlier Android 12): https://developers.meta.com/vr/resources/publish-mobile-manifest/
- S3 AOSP PackageArchiver (archive = uninstall with `DELETE_ARCHIVE | DELETE_KEEP_DATA`): https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android15-release/services/core/java/com/android/server/pm/PackageArchiver.java
- S4 AOSP DeletePackageHelper (android14-release): https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/services/core/java/com/android/server/pm/DeletePackageHelper.java (mirror: https://github.com/aosp-mirror/platform_frameworks_base/blob/android14-release/services/core/java/com/android/server/pm/DeletePackageHelper.java)
- S5 AOSP installd `destroyAppData` (deletes Android/data, media, obb): https://android.googlesource.com/platform/frameworks/native/+/refs/heads/android14-release/cmds/installd/InstalldNativeService.cpp
- S6 AOSP InstallPackageHelper (signature check against retained setting; downgrade check on data owner): https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/services/core/java/com/android/server/pm/InstallPackageHelper.java
- S7 AOSP PackageManagerServiceUtils `isDowngradePermitted`/`checkDowngrade`: https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/services/core/java/com/android/server/pm/PackageManagerServiceUtils.java
- S8 Shizuku-API README (shell cannot access `/data/user/0/<package>`; shell permissions per Android version): https://github.com/RikkaApps/Shizuku-API
- S9 Quest Keepalive: https://github.com/leonsilicon/quest-keepalive
- S10 DroidDeck PR 3445: https://github.com/Droid-Deck/DroidDeck/pull/3445
- S11 Shizuku issue 2114 (Quest, HorizonOS v83+): https://github.com/RikkaApps/Shizuku/issues/2114
- S12 Shizuku user guide, setup: https://shizuku.rikka.app/guide/setup/
- S13 PackageArchiver, read via a summarizing tool (see caveat): same URL as S3
- S14 Maven Central metadata for dev.rikka.shizuku:api: https://repo1.maven.org/maven2/dev/rikka/shizuku/api/maven-metadata.xml
- S15 Shizuku repository (releases, commits, Apache-2.0): https://github.com/RikkaApps/Shizuku (API: https://api.github.com/repos/RikkaApps/Shizuku)
- S16 Shizuku README (licence, naming restrictions): https://raw.githubusercontent.com/RikkaApps/Shizuku/master/README.md
- S17 Shizuku-API README and changelog (UserService, provider manifest, permission flow, newProcess removal): https://raw.githubusercontent.com/RikkaApps/Shizuku-API/master/README.md
- S18 Shizuku setup guide (reboot, wireless debugging, Android 11): https://shizuku.rikka.app/guide/setup/
- S19 Shizuku-API README requirements section ("manually restarted with adb every time on boot"): https://github.com/RikkaApps/Shizuku-API
- S20 Shizuku manager strings (pairing, split-screen, "wireless debugging is automatically disabled when network changes"): https://raw.githubusercontent.com/RikkaApps/Shizuku/master/manager/src/main/res/values/strings.xml
- S21 Shizuku issue 1888 (Quest 2 pairing; only seen as a search result): https://github.com/RikkaApps/Shizuku/issues/1888
- S22 Japanese write-up, Shizuku + aShell on Quest v74+: https://note.com/ketowatary/n/nac823d371a62
- S23 libadb-android README: https://github.com/MuntashirAkon/libadb-android
- S24 libadb-android tags/commits (GitHub API): https://api.github.com/repos/MuntashirAkon/libadb-android/tags
- S25 dadb README: https://github.com/mobile-dev-inc/dadb
- S26 dadb on Maven Central: https://repo1.maven.org/maven2/dev/mobile/dadb/maven-metadata.xml
- S27 Meta docs, ADB (`adb tcpip`, "Always allow"): https://developers.meta.com/horizon/documentation/native/android/ts-adb/
- S28 App Manager issue 1975 (no pairing prompt on Quest 3): https://github.com/MuntashirAkon/AppManager/issues/1975
- S29 App Manager commit eebdab9 "Re-add split-screen based pairing", release v4.1.1: https://github.com/MuntashirAkon/AppManager/releases
- S30 UploadVR on VR Android File Manager: https://www.uploadvr.com/vr-android-file-manager-quest-install-apks-without-a-pc/
- S31 AOSP PackageManagerShellCommand (uninstall `-k`, `list packages -u`, install flags, help text): https://github.com/aosp-mirror/platform_frameworks_base/blob/android14-release/services/core/java/com/android/server/pm/PackageManagerShellCommand.java
- S32 Generic `pm uninstall -k` descriptions (secondary): https://nerdschalk.com/how-to-keep-app-data-when-uninstalling-an-app-on-android/
- S33 AOSP DeletePackageHelper `deletePackageX` start (no installed check) and RemovePackageHelper `removePackageDataLIF` (record kept under keep-data): https://github.com/aosp-mirror/platform_frameworks_base/blob/android14-release/services/core/java/com/android/server/pm/RemovePackageHelper.java
- S34 AOSP StorageManagerService (`prepareAppDataAfterInstall`, `getMountModeInternal`): https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/services/core/java/com/android/server/StorageManagerService.java
- S35 Shizuku-API README, "Differences of the privilege between ADB and ROOT": https://github.com/RikkaApps/Shizuku-API
- S36 AOSP MediaProvider JNI wrapper (`shouldBypassMediaProvider` for uid 2000): https://android.googlesource.com/platform/packages/providers/MediaProvider/+/refs/heads/android14-release/jni/MediaProviderWrapper.cpp
- S37 AOSP MediaProvider.java (`isUidAllowedAccessToDataOrObbPathForFuse`): https://android.googlesource.com/platform/packages/providers/MediaProvider/+/refs/heads/android14-release/src/com/android/providers/media/MediaProvider.java
- S38 same as S34 for installer mount mode (`MOUNT_MODE_EXTERNAL_INSTALLER` for `REQUEST_INSTALL_PACKAGES`/`INSTALL_PACKAGES` holders).
- S39 AOSP StorageStatsService (usage-stats app-op check): https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/services/usage/java/com/android/server/usage/StorageStatsService.java
- S40 AOSP DiskStatsFileLogger: https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android14-release/services/core/java/com/android/server/storage/DiskStatsFileLogger.java
- S41 Shizuku-API `Shizuku.java` (`newProcess` private, deprecated, "planned to be removed from Shizuku API 14"): https://github.com/RikkaApps/Shizuku-API/blob/master/api/src/main/java/rikka/shizuku/Shizuku.java
- S42 InstallerX Revived (GPL-3.0, Shizuku silent install): https://wxxsfxyzm.github.io/InstallerX-Revived/guide/intro.html ; Universal Installer: https://f-droid.org/packages/app.pwhs.universalinstaller/
- S43 Shizuku-API demo: https://github.com/RikkaApps/Shizuku-API/tree/master/demo
- S44 Unity `Application.persistentDataPath`: https://docs.unity.com/en-us/engine/current/script-reference/unityengine/application/persistentdatapath
- S45 Unity forum/issue tracker threads on persistentDataPath internal vs external: https://discussions.unity.com/t/application-persistentdatapath-points-to-sdcard-while-write-permission-is-set-to-internal/647286
- S46 Unreal forum, "Use ExternalFilesDir for UE4Game files": https://forums.unrealengine.com/t/android-use-externalfilesdir-for-ue4gamefiles-makes-savegame-files-invisible-to-user/479829
- S47 Meta Cloud Backup (Unity docs): https://developers.meta.com/horizon/documentation/unity/ps-cloud-backup/
- S48 Meta save-game best practices: https://developers.meta.com/horizon/documentation/native/ps-save-game-best-practices/
- S49 Android 12 behaviour changes (adb backup restriction): https://developer.android.com/about/versions/12/behavior-changes-12
