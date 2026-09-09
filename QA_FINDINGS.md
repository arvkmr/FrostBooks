# FrostBooks QA Findings — `audiobookshelf` branch

- **Date:** 2026-09-07
- **Branch:** `audiobookshelf` (includes uncommitted working-tree changes)
- **Device:** Bigme HiBreak e-ink phone, serial `B7CPR0L2GB4B007000071`
- **Audiobookshelf test server:** http://raspberrypi.tail4670f9.ts.net:13378/audiobookshelf (Tailscale; fallback LAN http://192.168.1.152:13378), user `testme`
- **Method:** Sub-agent #1 = hands-on on-device testing (all modes, screenshots). Sub-agent #2 = production-readiness code review of full diff vs `master`.

> **Fix status (2026-09-07, post-audit):** All 17 code-review findings verified in code and fixed; all
> must-fix items ①–⑨ implemented plus the on-device findings except where noted below. 297 unit tests
> pass (3 new: `AudiobookshelfDtoWireNameTest` pins the Gson wire names), debug + R8 release builds
> succeed, and the R8 mapping confirms DTO fields survive minification. See "Fix Log" at the end of
> this file for per-finding notes. Remaining device-verification items: signed release smoke test on
> hardware, ebooks-source-filter retest (logic verified correct in code; likely an artifact of the
> interrupted sync loop, now fixed), and the intermittent MediaSession-STOPPED report (did not
> reproduce in session 2; no code change made).


## Summary

**TL;DR: Feature-complete and stable in debug on real hardware (e-ink), but NOT release-ready: the release build is broken for all Audiobookshelf features (R8/Gson), and there is one high-probability ANR path on the primary happy path.**

- **Totals:** 15 on-device findings (0 Blocker / 2 High / 5 Medium / 8 Low) + 17 code-review findings (1 Blocker / 3 High / 9 Medium / 4 Low). Full test coverage: all 9 planned sections ✅, 74 screenshots in `qa_screenshots/`.
- **Blocker (code):** `minifyEnabled` release builds silently break every ABS flow — DTOs lack `@SerializedName`/R8 keep rules, so Gson parses nothing and sends obfuscated keys. Debug-only testing masked it. Fix before any release.
- **Top on-device risks:** MediaSession reported STOPPED during local playback in session 1 (High) — did **not** reproduce on retest in session 2, so treat as intermittent but verify; first-run TTS model prep freezes the main thread ~3.3 s (Medium); ABS download silently retry-loops when no download folder is configured (High/UX).
- **What works well:** end-to-end ABS against the live server (login on Tailscale URL with path prefix, 607-item catalog, streaming, 458 MB download, offline playback, progress sync verified server-side), local SAF import/playback, process-death restore, settings persistence, EPUB reader + TTS narration with tracking highlights, zero crashes/ANRs in logcat across the whole session.
- **Must-fix before release (ordered):** ① Gson/R8 rules (+ release smoke test) → ② move SAF probes off main thread (`AudiobookshelfPlaybackCoordinator.load`) → ③ AuthActivity `savedInstanceState` guard → ④ stop full catalog crawl on every foreground/`onDestroy` (use `updatedAt` deltas) → ⑤ throttle 500 ms progress writes → ⑥ cap SyncWorker retries / fail terminal auth errors → ⑦ surface human-readable ABS auth errors → ⑧ fix dead "Default speed" setting + TTS main-thread freeze → ⑨ fast-follows: second-server connect, cleartext default-off, unguarded `setForeground`, ebook ABS filter.

---

## Device Testing (on-device)

<!-- DEVICE-TESTING-START -->

## Test coverage

- ✅ **1. Fresh install & first launch** — App builds/installs/launches; notification permission dialog shown; onboarding then strands user on "PERMISSIONS GRANTED!" (no auto-advance, only Skip works). 2 UX findings.
- ✅ **2. Local audiobook mode (SAF)** — Import of 1 small m4a took ~2s, no ANR/jank for a single file; playback, pause, rewind-15, progress persistence (100% / "1 Completed") all work. Found: MediaSession never reports PLAYING (stays STOPPED, speed 0.0 during playback); post-completion UI shows pause icon + stale position; device ROM blocks picking /sdcard/Download in SAF picker; raw "primary:Download/FrostTest" path shown in Settings. 3 findings.
- ✅ **3. Audiobookshelf mode** — Used Tailscale server `http://raspberrypi.tail4670f9.ts.net:13378/audiobookshelf` (Tailscale VPN active on device; base URL with path component works). Login OK; 607-item catalog sync ~7.5 min (N+1 crawl observed live, and it restarts from scratch when app re-foregrounds); shelf/series/collection browse + covers OK; streaming 60s+ OK (session PLAYING, buffer ~130s); download 458MB in ~1 min (after 4 silent failed retries — see finding); offline playback with Wi-Fi off works; progress sync to server verified via server API (position 1107.7s uploaded). 3 findings.
- ✅ **4. Error UX (bad password / bad URL)** — Both failures show ONLY a red "!" icon on the Server URL field with zero explanatory text; wrong password and unreachable server are visually identical; GPM save-password sheet can kill the dialog losing all input. 2 findings.
- ✅ **5. Ebook mode (EPUB + TTS)** — Ebooks shelf lists the 3 downloaded EPUBs; reader opens with position restored, scrolling + controls bar (TOC, prev/next chapter, "Chapter 1 of 289" + progress) work; reader settings sheet (font size, line spacing, Light/Sepia/Dark theme, volume-key page turn) — Dark applies. TTS: first-run "Download AI narration files?" prompt → "Preparing AI Narration" (~1 min) → narration speaks (24 kHz speech track, session PLAYING), sentence highlighting tracks with auto-scroll, pause/resume verified via dumpsys. 3 findings (ebooks filter, TTS prep jank, no in-app TTS control outside reader). No crashes/hangs; no embedded images in tested chapter (text-only).
- ✅ **6. Player controls & media session** — HOME keeps audio playing; media notification shows artwork/title/pause/seek and its pause button works (verified via session dumpsys PAUSED at tapped position); mini↔full player switch OK; playback speed dialog OK (1x↔1.5x); sleep timer dialog opens (30 min + End-of-chapter). No new findings beyond session/local issues above.
- ✅ **7. Process death recovery** — `am kill`, `kill -9` (shell) and `am crash` all fail to kill the app on this ROM while the foreground media service runs (process survives; only the leftover `am crash` "Application Error" dialog floated afterwards — tester artifact, not an app bug). Used `am force-stop` (stronger than LMK death): (a) local book killed mid-play at ~33% → reopened at 58% (last persisted tick) ✅; (b) ABS stream killed at 0:33 → restored at 0:36 ✅ (but see Low finding: chapter tap doesn't auto-start streaming after restore, negative remaining time); (c) TTS: reader scroll position + dark theme persist, narration does not auto-resume (reasonable). Hero card restores last-played item.
- ✅ **8. Settings** — Sections: LIBRARY / PLAYBACK / READ ALOUD (TTS) / APPEARANCE / READING SYNC / PREMIUM PRODUCTS / DATA. Persistence verified after force-stop+relaunch: app theme Dark (whole UI), PLAYBACK "Skip silence" ON, TTS voice Anna→Cosette all persist ✅. PLAYBACK "Default speed" control is dead (finding). ABS section is complete: "Connected to testme · 2.36.0", Sync now, Choose libraries, Choose download folder, Metered network: Ask, Disconnect, Remove missing books, Automatic 30-minute chapters.
- ✅ **9. Logcat sweep** — No app exceptions, ANRs, or StrictMode violations across fresh launch and all tested flows (dropbox shows only the tester's own `am crash`). Recurring SELinux `avc denied { search } name="ppm"` (~700+/session, /proc/ppm probes) — MediaTek ROM noise, harmless. Main-thread jank during TTS model prep (46 "Skipped N frames" events, worst 201 ≈ 3.3 s — see finding). Re-test note: prior session's "MediaSession STOPPED while playing" did NOT reproduce — local session reported PLAYING(3) with advancing position; TTS session also PLAYING while narrating.

## Findings

### [Medium][Bug] Ebooks tab: ABS ebooks invisible until downloaded; "Audiobookshelf" source filter always empty
- **Steps:** Ebooks tab → source filter → cycle All / On device / Audiobookshelf. Server holds many ABS ebooks; only 3 were downloaded (into the local ebooks folder `primary:Download/Epub`).
- **Observed:** All 3 shelf entries are the downloaded ABS EPUBs; "On device" and "All" show them, "Audiobookshelf" shows "No books in this library." Undownloaded ABS ebooks never appear under any filter, so there is no way to browse/download ABS ebooks from the Ebooks tab. (Same filter works correctly on the Audiobooks tab.)
- **Expected:** ABS ebooks should be listed (with a download affordance) and the "Audiobookshelf" filter should show them.
- **Screenshot:** qa_screenshots/67_ebooks_on_device_filter.png

### [Medium][Bug] First-run TTS model preparation freezes the UI (up to ~3.3 s main-thread stalls)
- **Steps:** Reader → play (TTS) → "Download AI narration files?" → DOWNLOAD; watch logcat during "Preparing AI Narration".
- **Observed:** 46 "Skipped N frames" Choreographer events in ~40 s, worst 201 frames (~3.3 s) — the model download/extraction blocks the main thread repeatedly; on e-ink the screen visibly freezes. Prep took ~1 min total.
- **Expected:** Model prep should run off the main thread (indeterminate progress + responsive UI).
- **Screenshot:** qa_screenshots/70_tts_narration.png (after prep completes)

### [Medium][Bug] Settings → PLAYBACK "Default speed" control does nothing
- **Steps:** Settings → PLAYBACK → tap "Default speed" row and its "1.0x" value (3 attempts, both targets).
- **Observed:** No chooser/dialog opens; value stays 1.0x. (Speed changes do work from the player's own speed button.)
- **Expected:** A speed picker (0.5x–3x) should open and persist.
- **Screenshot:** none (dead control).

### [Low][Bug] Resuming a streamed ABS book after process death needs an extra manual tap; remaining time shows negative
- **Steps:** Stream an ABS book → `am force-stop` → relaunch → open book from hero → tap chapter row.
- **Observed:** Chapter tap opens the player but playback does not start (no media session, no audio); center button shows a malformed glyph, track/chapter end labels show negative remaining time (e.g. `-3:17:52`). Tapping the center button starts streaming normally at 0:00. Position restore itself works (killed at 0:33 → resumed at 0:36 on a later attempt).
- **Expected:** Chapter tap should start streaming immediately with correct remaining-time labels.
- **Screenshot:** qa_screenshots/73_app_crash_dialog.png (player state before the manual tap; the error dialog in shot is the tester's own `am crash` artifact).

### [Low][UX] Leaving the reader while narrating keeps TTS playing with no in-app control
- **Steps:** Start narration → BACK out of the reader to any tab.
- **Observed:** Narration keeps playing (speech track active, session PLAYING) and a media notification is posted (single action), but no mini-player or stop control appears anywhere in-app; the only way to pause/stop is the notification or re-opening the same book.
- **Expected:** Show a TTS mini-player (or at least a stop affordance) when narration continues outside the reader.
- **Screenshot:** qa_screenshots/71_tts_resumed_highlight.png

### [High][Bug] MediaSession stays in STOPPED/speed 0.0 while audio is actually playing
- **Steps:** Play any local book → immediately run `adb shell dumpsys media_session` while the UI shows the pause (playing) icon and the position advancing.
- **Observed:** The main session `androidx.media3.session.id.` publishes `state=STOPPED(1), speed=0.0` and does not republish any state during playback (identical `updated=` timestamp across samples 2s apart). Only after completion was a final STOPPED@9247ms published. External controllers (Bluetooth, assistant, Wear, lock screen) cannot know playback is active; skip/pause from them will misbehave. Note: the system *notification* was not yet verified at this point (see section 6).
- **Expected:** Session should publish `PLAYING(3)` with speed 1.0 and advancing position.
- **Screenshot:** qa_screenshots/18_playing_check.png (UI playing) vs dumpsys output in QA notes.
- **Re-test (session 2):** Did not reproduce — local playback session reported `PLAYING(3)` with advancing position, and the PocketTTS session also reported `PLAYING` during narration. Possibly fixed or intermittent.

### [Medium][Bug] Post-completion player UI shows "playing" state with stale position
- **Steps:** Play a short track to the end → observe button/position; also happens transiently after track end during interaction.
- **Observed:** After playback completed (progress bar full, position 0:09 / -0:00, session STOPPED), the central button still showed the PAUSE icon and the time label froze at a pre-end value (0:08) across multiple screenshots for over a minute, while rewind/seek taps produced no visible change. Tapping pause/play restored responsiveness.
- **Expected:** On completion the button should switch to the play icon (replay semantics) and position should show the end-of-track value.
- **Screenshot:** qa_screenshots/23_playing_t4.png (pause icon + full bar + 0:09/-0:00).

### [Low][UX] Library folder shown as raw SAF string "primary:Download/FrostTest"
- **Steps:** Settings → LIBRARY after picking a folder.
- **Observed:** Folder value shows the internal SAF ID-style string `primary:Download/FrostTest` instead of a user-friendly `/Download/FrostTest`.
- **Expected:** Display a friendly path or the folder's display name.
- **Screenshot:** qa_screenshots/13_after_import.png

### [High][UX] ABS download silently fails in a retry loop when no download folder is configured
- **Steps:** Connect ABS server → open a book → "..." menu → "Download audio" WITHOUT having set Settings → LIBRARY → AUDIOBOOKSHELF → "Choose download folder".
- **Observed:** The download worker fails immediately and silently retries 4+ times with escalating backoff (30s → 60s → 2min → 4min, logcat `WM-WorkerWrapper: Worker result RETRY`, no exception surfaced). No notification, toast, or dialog tells the user anything is wrong; the book just never downloads. After I manually set a download folder, the next scheduled retry succeeded (458 MB in ~1 min).
- **Expected:** Tapping "Download audio" with no folder configured should immediately prompt for the folder (or show a persistent error state on the book row).
- **Screenshot:** qa_screenshots/50_book_menu.png; logcat evidence in QA notes (4x RETRY between 03:39:03 and 03:42:36, SUCCESS at 03:47:16 only after folder grant).

### [Medium][UX] Full library re-crawl restarts from scratch whenever the app comes to foreground
- **Steps:** Start "Sync now" (607-item server library), leave/return to the app (or open it from the launcher) mid-sync.
- **Observed:** The running sync was discarded and a brand-new full crawl started from scratch ("Published 400/607" at 04:02:21 → "Fetching series and collections before catalog items" at 04:03:28). With the observed N+1 expansion this costs ~7 minutes and thousands of HTTP round-trips per app open.
- **Expected:** In-flight sync should continue / be resumed, and only changed items re-fetched.
- **Screenshot:** none (logcat evidence).

### [Low][UX] Local LIBRARY "Books" counter includes ABS books
- **Steps:** Settings → LIBRARY after connecting ABS (607 server books) with 1 local book.
- **Observed:** "Folder primary:Download/FrostTest / Books: 608" — the count mixes the 1 local file with 607 Audiobookshelf items under the local-folder section header.
- **Expected:** Show local books only under the local folder row (or label the count "total").
- **Screenshot:** qa_screenshots/55_settings_sync.png

### [Medium][UX] ABS auth failure gives no message — wrong password and unreachable server are indistinguishable
- **Steps:** Settings → LIBRARY → AUDIOBOOKSHELF → Sign in. (a) Enter valid URL + user + WRONG password → CONNECT. (b) Enter unreachable URL (http://192.168.1.199:13378) + valid user/password → CONNECT, wait 20s.
- **Observed:** In both cases the only feedback is a small red "!" icon at the right edge of the Server URL field. No toast, no inline text, no dialog. The user cannot tell whether the URL, username, or password is wrong, or whether the server is unreachable (case (b) also sits silently for ~20s with no progress indicator). App logs no diagnostics either.
- **Expected:** A human-readable error ("Invalid username or password" / "Could not reach server") near the relevant field, plus a busy indicator while connecting.
- **Screenshot:** qa_screenshots/32_wrong_password_error.png, qa_screenshots/38_wrong_url_error.png

### [Medium][UX] Google Password Manager sheet can close the Connect dialog and discard all input
- **Steps:** Sign in → fill username/password → dismiss keyboard / fail a login attempt. GPM shows "Save password to Google Password Manager?" → tap Not now/Never.
- **Observed:** When the GPM sheet appears (it did on both the wrong-password attempt and after re-typing credentials), dismissing it also closed the Connect dialog entirely — the entered server URL, username and password were lost and the flow had to be restarted from scratch. ("Allow insecure HTTP" checkbox is also pre-checked by default, matching code-review finding 10.)
- **Expected:** The Connect dialog should retain state under transient overlays; ideally prefill from the last attempt.
- **Screenshot:** qa_screenshots/33_wrong_url_filled.png, qa_screenshots/34_after_gpm_dismiss.png

### [Low][UX] Onboarding strands user after granting permissions
- **Steps:** Fresh install → launch → "Permissions & setup" walkthrough → tap GRANT PERMISSIONS → Allow notifications.
- **Observed:** Button becomes disabled and reads "PERMISSIONS GRANTED!", but the walkthrough never advances to a next page or the library. Horizontal swipe does nothing. The only way forward is the "Skip" button in the top-right corner, which reads as abandoning setup rather than continuing.
- **Expected:** After all permissions are granted, the button should turn into "Continue"/"Next" or auto-advance.
- **Screenshot:** qa_screenshots/04_after_grant.png, qa_screenshots/05_walkthrough_swipe.png

### [Low][UX] Walkthrough promises a storage permission that is never requested
- **Steps:** Same as above; read the walkthrough copy.
- **Observed:** Text says "we need permission to access your audiobooks and send you notifications", but only the notification dialog appears (storage access is SAF-based, no runtime permission requested).
- **Expected:** Copy should mention picking a folder instead of claiming a storage permission, to avoid confusing users who never see the second dialog.
- **Screenshot:** qa_screenshots/01_fresh_launch.png

<!-- DEVICE-TESTING-END -->

---

## Code Review (production readiness)

<!-- CODE-REVIEW-START -->

**Scope:** full effective diff vs `master` — 99 files, ~13.8k added lines (working tree clean at review time; earlier modified files are committed in merge `74ef36f`).

### 1. [Blocker] Release build is non-functional for all ABS features — no Gson/R8 keep rules
`app/proguard-rules.pro`, `app/build.gradle:74-77`, `AudiobookshelfDtos.kt`
Release uses `minifyEnabled true` + `proguard-android-optimize.txt`. `AudiobookshelfDtos.kt` has zero `@SerializedName` annotations (unused Gson import at line 4 — clearly intended) and no `-keep` rules exist for `com.krossreg.frostbooksplayer.audiobookshelf.**`. R8 renames DTO fields → `gson.fromJson` (AudiobookshelfApi.kt:246) binds nothing (all-null parses), outbound JSON sends obfuscated keys the server rejects, and `AudiobookshelfProgressSynchronizer.drainPending` reads hardcoded keys (`json["currentTime"]`) from payloads written with obfuscated names → offline progress replay silently becomes empty updates. Debug works; release fails everywhere ABS is used.
**Fix:** annotate every wire-facing DTO field with `@SerializedName`, or add `-keepclassmembernames class com.krossreg.frostbooksplayer.audiobookshelf.api.** { <fields>; }` (+ rules for `auth.AbsOpenIdRequest` and progress payloads); add a release-build smoke test.

### 2. [High] Main-thread SAF/disk I/O on every play/restore of a downloaded ABS book (ANR risk)
`AudiobookshelfPlaybackCoordinator.kt:152-160, 294-308`
`load()` does blocking I/O inline: `contentResolver.openFileDescriptor` per track (:159) and `DocumentFile.fromTreeUri` + repeated `findFile` per track (:294-307) — binder IPCs each. All callers launch on Main: `PlayerFragment.kt:223`, `BookTracksViewModel.playBook`, MainActivity mini-player click + `onCreate`/`onResume` restore, external-output change listener. A 30-track book = 30+ sequential SAF round-trips on the UI thread.
**Fix:** wrap local-file probing and `recoverDownloadedTrackUris` in `withContext(Dispatchers.IO)` inside `loadUnlocked`.

### 3. [High] N+1 serial network crawl per sync, triggered from too many places
`AudiobookshelfCatalogRepository.kt:118-152`, `AudiobookshelfSyncWorker.kt:38-44`, `Media3PlayerService.kt:570`
Each sync runs `api.expandedItem(...)` per item serially (+ cover fetch per item) — a 2,000-item library ≈ 4,000+ sequential HTTP round-trips. This full crawl runs every 6h, on every app open where data is >15 min stale, on every pull-to-refresh, **unconditionally on every service `onDestroy`**, after every upload, and after OpenID connect.
**Fix:** only expand items changed since last sync (minified page already returns `updatedAt`); drop/debounce the `onDestroy` sync.

### 4. [High] Per-tick DB write storm during ABS playback
`AudiobookshelfPlaybackCoordinator.kt:496-514`
Progress ticks fire every 500 ms; each tick launches 2-3 Room writes (`updateProgress`, `upsertProgress`, + `upsertSession` when streaming) = 4-6 transactions/sec continuously, with Room invalidation churn on every `audiobooks` observer.
**Fix:** throttle persistence (write every 5-10 s or on pause/seek/chapter change); in-memory `ActiveSession` is already the tick-level source of truth.

### 5. [Medium] AuthActivity re-fires on config change
`AudiobookshelfAuthActivity.kt:22-31` — `onCreate` calls `handle(intent)` with no `if (savedInstanceState == null)` guard. Rotation during the flow re-runs `begin()` (new PKCE verifier overwrites the pending one, browser intent re-fired → state mismatch) or `complete()` (spurious "No OpenID sign-in is pending" toast). **Prior-audit issue confirmed still present.**
**Fix:** guard with `savedInstanceState == null`; persist completion state for `onNewIntent`.

### 6. [Medium] Clock-skew-prone progress arbitration
`AudiobookshelfPlaybackCoordinator.kt:382`, `AudiobookshelfCatalogRepository.kt:338`, `AudiobookshelfProgressSynchronizer.kt:80`
Server wall clock (`lastUpdate`) compared to device wall clock (`localDirtyAt`); skew makes local edits silently win/lose against other devices. `serverLastUpdate = System.currentTimeMillis()` records a local timestamp under a "server" name. **Fix:** compare `localDirtyAt` against locally-captured time of the server value, or use a monotonic sequence.

### 7. [Medium] Connecting a second server fails with a raw SQLite error
`AudiobookshelfConnectionRepository.kt:90/155`, `AudiobookshelfEntities.kt` (`Index(value=["active"], unique=true)`)
`abs_profiles` UNIQUE index on `active` means only one profile row can exist; connecting a second server without disconnecting first violates the index → raw "UNIQUE constraint failed" toast on the password path; OpenID path fails *after* tokens were saved (orphaned credentials + pending state). **Fix:** proactively `disconnect()` before connecting a new profile; wrap token-save + upsert in one transaction.

### 8. [Medium] SyncWorker retries permanently-broken connections forever
`AudiobookshelfSyncWorker.kt:44` — `catch (_: Exception) { Result.retry() }` with no attempt cap/backoff override; terminal errors ("sign-in has expired", deactivated server) retry ~every 5h indefinitely, each time paying finding #3's full crawl. **Fix:** fail terminal auth errors and surface "reconnect needed"; explicit backoff + attempt cap.

### 9. [Medium] Sticky playback-error toast
`BookTracksViewModel.kt` — `_playbackError` LiveData never cleared; re-shows the last error on every rotation/return. Same pattern as prior-audit "sticky toast" item. **Fix:** SingleLiveEvent/consumer-based event or clear after delivery.

### 10. [Medium] Cleartext HTTP opt-in is pre-checked; manifest grants global cleartext
`SettingsFragment.kt:601` (`isChecked = true`) + `AndroidManifest.xml:21` (`usesCleartextTraffic="true"`, pre-existing on master). Token storage itself is solid (Keystore AES-GCM; bearer header scoped to ABS origin via `ResolvingDataSource`; `followRedirects(false)`). But users send bearer/refresh tokens over cleartext by default. **Fix:** default checkbox to unchecked; scope via network security config.

### 11. [Medium] Download worker unguarded `setForeground`
`AudiobookshelfDownloadCoordinator.kt:122` — `setForeground(...)` sits **outside** the try; on Android 12+ in background it can throw `ForegroundServiceStartNotAllowedException` and fail the download instead of falling back to non-foreground. `dataSync` FGS is also subject to Android 14's 6-hour cap (resume logic softens this). **Fix:** wrap in `runCatching`; promote to foreground only for large payloads.

### 12. [Medium] 500-ms tick also drives server sync on state flaps
`AudiobookshelfPlaybackCoordinator.kt:526-536` — any non-PLAYING state (incl. `STALLED`, `READY_TO_PLAY`) triggers `syncNow`: network calls in response to network trouble, churn on HLS chapter boundaries. **Fix:** sync only on PAUSED/STOPPED + debounce.

### 13. [Low] Gson + Kotlin non-null DTO fields can hold null from malformed data
`AudiobookshelfDtos.kt` — Gson bypasses constructors, so missing keys yield JVM null in non-null fields (Kotlin defaults never applied); first access NPEs with a misleading stack. Hardening item. **Fix:** kotlinx.serialization with `coerceInputValues`, or nullable wire fields.

### 14. [Low] Dead DAO surface
`EbookDao.kt:35-40` — `deleteRemoteOnlyEbooks`/`detachDownloadedRemoteEbooks` declared but never called (logic duplicated inline in `disconnect()`). **Fix:** wire in or remove.

### 15. [Low] Sync failure path can orphan downloaded files
`AudiobookshelfCatalogRepository.kt:~602` (`reconcileDeletion`) — a partially-downloaded `ON_DEVICE` book hits `deleteBookAndFiles` while SAF files remain, leaving orphaned documents + a "COMPLETE" `abs_download_parts` row. **Fix:** delete parts/documents in that branch or keep the book UNAVAILABLE.

### 16. [Low] Failed re-auth can wipe working credentials
`AudiobookshelfConnectionRepository.completeOpenId` — `credentials.clear(profileId)` runs before re-auth completes; abandoning the flow leaves the previously-working connection tokenless. **Fix:** clear only when replacing the profile.

### 17. [Low] Notification id collision risk
`AudiobookshelfUploadCoordinator.foregroundInfo` uses `id.hashCode()` vs fixed 4412 for downloads; a hash collision makes them fight. **Fix:** distinct fixed ids.

### Verified good
Hand-written migration 3→4 complete + schema exported + migration tests; no `fallbackToDestructiveMigration`. 200 MB cover cache in `cacheDir` with atomic renames. Resumable downloads (Range + Content-Range verify, `fd.sync()`, size validation). Bearer header confined to ABS origin; Cast/Sonos refuse header-carrying assets. Header sanitization at input/store/request. Privacy policy matches actual behavior; password never stored. No stray debug logs/TODOs/hardcoded credentials in the new package. `versionCode 6 / 1.0.6`. OpenID uses PKCE + state validation + requires HTTPS.

### Verdict
**Not production-ready yet.** The architecture is unusually careful, and debug builds work well — but release is broken end-to-end for ABS (finding 1), and main-thread SAF probing is a realistic ANR on the primary happy path (finding 2).

**Must-fix order:** (1) Gson/R8 rules → (2) move SAF probes off main thread → (3) AuthActivity guard → (4) kill per-item crawl + `onDestroy` sync → (5) throttle 500 ms persistence → (6) stop infinite retry of terminal auth errors → (7) fast-follows: findings 6, 7, 10, 11.

<!-- CODE-REVIEW-END -->

---

## Fix Log (2026-09-07)

All findings below were re-verified in code before fixing.

### Code review findings

1. **Gson/R8 (Blocker)** — Every wire-facing DTO field now carries `@SerializedName`
   (`AudiobookshelfDtos.kt`), `AbsOpenIdRequest` (persisted as JSON while an OpenID flow is
   pending) is annotated, and `proguard-rules.pro` gained `-keepclassmembernames`-style rules for
   the api package + `AbsOpenIdRequest`. New `AudiobookshelfDtoWireNameTest` pins outbound keys and
   inbound binding. R8 release build succeeds; mapping.txt confirms retained fields.
2. **Main-thread SAF I/O** — `loadUnlocked` wraps `recoverDownloadedTrackUris` and the per-track
   `openFileDescriptor` probes in `withContext(Dispatchers.IO)`.
3. **N+1 crawl / trigger storm** — Items whose `updatedAt` is unchanged and whose track rows are
   intact now skip the per-item `expandedItem` round-trip (progress is applied from the minified
   page, stored series memberships are carried over, missing covers are backfilled). The service
   `onDestroy` sync trigger was removed; the ebooks pull-to-rescan no longer REPLACEs an in-flight
   sync.
4. **Per-tick DB write storm** — Progress persistence is throttled to one checkpoint per 10 s
   (plus immediate writes on seek/completion); the in-memory `ActiveSession` remains the
   tick-level source of truth.
5. **AuthActivity re-fire** — `onCreate` only handles the intent when `savedInstanceState == null`.
6. **Clock-skew arbitration** — All progress comparisons now live on the device clock:
   `serverLastUpdate` records the local capture time of the server value (never the server's own
   `lastUpdate`), and the server value wins only while no unsynced local edits are pending
   (`localDirtyAt == 0`).
7. **Second server raw SQLite error** — `replaceActiveProfile()` disconnects a *different* active
   profile before credentials/profile are written; re-auth to the same server keeps its data.
8. **Infinite SyncWorker retries** — Terminal auth failures (401 after refresh, expired sign-in,
   missing credentials) fail immediately; other errors cap at 5 attempts with 5-min exponential
   backoff.
9. **Sticky playback-error toast** — `BookTracksFragment` clears the error after showing it
   (`clearPlaybackError()`).
10. **Cleartext defaults** — The "Allow insecure HTTP" checkbox defaults to unchecked; the
    manifest flag was replaced with an explicit `network_security_config.xml`.
11. **Unguarded `setForeground`** — Wrapped in `runCatching` in the download and upload workers
    (foreground is best-effort; downloads proceed without it).
12. **State-flap syncs** — `onStateChanged` syncs only on `PAUSED`/`COMPLETED`, debounced 2 s;
    `STALLED`/`READY_TO_PLAY` no longer trigger network calls.
13. **Gson null-in-non-null** — Wire-facing DTO fields are nullable (or explicitly defaulted with
    `orEmpty()` accessors); Gson bypassing constructors can no longer smuggle null into non-null
    Kotlin fields.
14. **Dead DAO surface** — `deleteRemoteOnlyEbooks`/`detachDownloadedRemoteEbooks` are now wired
    into `disconnect()` (replacing the duplicated inline loop).
15. **Orphaned downloads** — `reconcileDeletion` deletes SAF documents + download-part rows when a
    partially-downloaded book cannot be detached as a local book.
16. **Re-auth credential wipe** — `connectWithPassword`/`completeOpenId` no longer clear the
    profile's working credentials when a *new* token exchange fails before being stored.
17. **Notification id collision** — Upload notifications use fixed id 4413 (downloads: 4412).

### Post-audit crash fix (2026-09-07, user-reported)

A `SocketTimeoutException` against the server escaped as an uncaught exception on a
`Dispatchers.Main.immediate` coroutine that was already cancelling, killing the process
(the `CrashedByAdbException` in the same log was the tester's own `am crash`, not an app
bug). Fixes, in depth order:

- `AudiobookshelfPlaybackCoordinator.loadUnlocked` now honors the Boolean contract of
  `play()`/`restore()`: the whole streaming tail (`refreshExpandedItem`, `startPlayback`,
  session bookkeeping) runs inside `runCatching` and failures degrade to a human-readable
  notice + `false` (cancellation still propagates). Session-registry cleanup happens on
  failure.
- The coordinator's internal scope gained a `CoroutineExceptionHandler` so its own
  listener-launched jobs (external-output reload) can never surface unhandled exceptions.
- The four bare call sites (PlayerFragment restore/play, MainActivity mini-player
  restore/play) wrap the coordinator calls in `runCatching` with the same fallbacks.
- `deviceInfo()`'s ANDROID_ID lookup is null-safe.
- Regression test `streamTimeoutIsReportedAsFalseAndNoticeInsteadOfAThrownException`
  pins the behavior (298 tests total).

### On-device findings

- **ABS auth errors** — Wrong password maps to "Invalid username or password" (login 400/401);
  unreachable/timeout/DNS errors already had messages and now also toast next to the field error;
  the Connect button shows "Connecting…" while in flight, and the dialog prefills the last
  server/username so a dismissed retry is one tap away (GPM-sheet mitigation).
- **Silent download retry loop without folder** — "Download audio" now checks for a configured
  folder and prompts an in-place folder pick, enqueueing immediately after the grant; the worker
  treats a missing folder as terminal failure (no retry loop) with an actionable message.
- **First-run TTS main-thread freeze** — The reader's `PocketTtsManager.restart()` (which may
  synchronously copy bundled models) now runs on `Dispatchers.Default`, matching Settings.
- **Dead "Default speed"** — Tapping the row or the value opens a 0.5x–3.0x picker (slider kept).
- **Post-completion player UI** — `ExoAudioPlayer` now transitions to `State.COMPLETED` on
  `STATE_ENDED` (previously only the item-finished event fired), so the button flips to play and
  remaining-time labels clamp to 0 instead of rendering negative/garbage values.
- **Negative remaining time after restore** — `formatTime` and the progress labels clamp negatives.
- **Onboarding stranding** — After permissions are granted the button becomes "Continue" and
  advances the walkthrough; the copy no longer claims a storage permission that is never requested.
- **Raw SAF path** — Settings renders "primary:Download/FrostTest" as "/Download/FrostTest".
- **Books counter** — The LIBRARY row counts local-origin books only.
- **Foreground re-crawl** — See finding 3 (delta sync + no REPLACE on rescan + no onDestroy sync).
- **Not changed (needs device retest):** ebooks "Audiobookshelf" source filter (code verified
  correct; `LibrarySourceFilter` matches `origin == AUDIOBOOKSHELF`; most plausibly a symptom of
  the previously-interrupted catalog sync), MediaSession STOPPED (did not reproduce; session 2
  showed PLAYING), TTS mini-player outside the reader (UX gap, not in the must-fix list),
  chapter-tap auto-start after force-stop of a streamed book (position restore works; the manual
  tap path was not reproducible statically).


---

## Known issues from prior audit (to verify on device)

1. Main-thread SAF file-descriptor probe (potential ANR/jank when adding a local library).
2. `AuthActivity` re-fires on rotation / configuration change.
3. Sticky error toast that does not dismiss.

---

## Reading-sync identifier matching (2026-09-08, unit-tested only)

Goodreads/StoryGraph sync now resolves the exact edition from the ISBN/ASIN the
Audiobookshelf server attaches to a library item (610/619 items on the test server carry
an ASIN, 378 an ISBN; the server exposes no ISRC on book payloads) instead of ranking a
title search. Goodreads trusts only an identifier search that lands directly on the
edition page; StoryGraph verifies candidates against the ISBN/ASIN listed on their book
page. Both fall back to the previous title/author matching when no identifier resolves.
Room v6 (`abs_items.isbn/asin`, migration 5→6 + instrumented migration test). Cached
items gain identifiers on the next catalog sync. Device verification pending: upgrade
install over a v5 database, then play an ABS book with Goodreads/StoryGraph connected and
confirm the sync log shows the identifier-resolved book id.
