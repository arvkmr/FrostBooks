# FrostBooks (KrossBooks) — Code & Architecture Audit

> Status: COMPLETE (v2). Part A = audit findings (§1–13). Part B = remediation: hand-off fix prompts (§14) + architectural implementation plan (§15).
> Severity tags: 🔴 Critical · 🟠 High · 🟡 Medium · 🟢 Low/Nit.
> Pre-release: release-gated items (destructive DB migration, versionCode, R8/minify, manifest hardening) are excluded from Part B by decision and handled before launch.

## Progress Tracker
- [x] File inventory & module layout
- [x] Build configuration review
- [x] Core playback layer (ExoAudioPlayer, AudioBookPlayer, Media3PlayerService, PlayerInstance)
- [x] TTS engine module (PocketTtsManager.kt + JNI boundary of pocket_tts_bridge.cpp)
- [x] Persistence layer (Room DB, DAOs, repository, migrations)
- [x] Library scanning (LibraryBuilderSAF; M4bClassifier/EbookScanner/EpubParser noted)
- [x] UI layer sampling (MainActivity, HomeViewModel; large Fragments/Adapters noted)
- [x] Manifest / platform review
- [x] Concurrency & lifecycle audit (woven through sections 3, 4, 7, 10)
- [x] Testing strategy (section 12)
- [x] Final summary & prioritized recommendations (sections 10–11)
- [ ] Deferred deep-reads (lower risk): casting internals, voice-cloning module, reader/adapter internals — see §13

---

## 1. Project Overview & Inventory

- Package: `com.krossreg.frostbooksplayer`. Two modules:
  - `:app` — Android app, Kotlin, MVVM, ~15,900 lines Kotlin across ~60 files.
  - `:pocket_tts_engine` — JNI/C++ ONNX TTS engine (~2,379 lines C++ bridge, ~1,228 lines Kotlin manager).
- 31 layout XML files.
- **Tests: essentially none.** Only `ExampleInstrumentedTest.kt`, `ExampleUnitTest.kt` (template stubs) and one real test `EbookReaderViewModelTest.kt`. 🔴

### Largest files (complexity hot-spots)
| Lines | File |
|------|------|
| 1098 | ui/reader/EbookReaderFragment.kt |
| 868  | core/LibraryBuilderSAF.kt |
| 842  | ui/AudioRecyclerAdapter.kt |
| 745  | ui/PlayerFragment.kt |
| 694  | ui/SettingsFragment.kt |
| 649  | core/AudioBookPlayer.kt |
| 637  | core/cast/MediaCastServer.kt |
| 599  | MainActivity.kt |
| 586  | core/ExoAudioPlayer.kt |
| 545  | core/Media3PlayerService.kt |
| 2379 | (cpp) pocket_tts_bridge.cpp |
| 1228 | pocket_tts_engine PocketTtsManager.kt |

---

## 2. Build Configuration

### Findings
- 🟠 **Mixed build script formats**: root + `:app` use Groovy `build.gradle`; `:pocket_tts_engine` uses `build.gradle.kts`. Inconsistent; harder to maintain. Version catalog (`libs.*`) is used only partially — `:app` hardcodes most versions inline (room, lifecycle, material, navigation, etc.) while also referencing `libs.media3.*`. Split source of truth for versions.
- 🟠 **`versionCode 1` / `versionName "1.0"`** — never bumped. Will block Play Store updates and complicates release tracking.
- 🟠 **Release build has `minifyEnabled false`** — no R8/ProGuard shrinking or obfuscation in release. Larger APK, no optimization, and a native+ONNX app ships full debug-symbol-friendly bytecode. ProGuard rules file referenced but not applied effectively.
- 🟡 **No signing config** in build file (likely manual). No build flavors (e.g., no separation for e-ink build despite `res-eink` source set being merged unconditionally into `main`).
- 🟡 `res-eink` is merged into `main` srcDirs unconditionally — e-ink-specific resources always included; cannot diverge per-flavor.
- 🟡 **`fetchPocketTtsAssets` is PowerShell-only** (`commandLine("powershell", ...)`). Breaks asset fetching on macOS/Linux dev machines. The repo is being developed on macOS (per environment). 🔴 for cross-platform dev.
- 🟡 ABI filter is `arm64-v8a` only — fine for modern devices, but excludes emulators on x86_64 and older 32-bit devices. Document this.
- 🟢 `kotlin-kapt` still used for Room — KSP is the recommended faster replacement for Room compiler.
- 🟢 Comments left in build file like `// ← did this one get changed too?` indicate uncertainty/unfinished config in the ORT AAR setup.
- 🟢 ONNX Runtime 1.25.0 pulled as full `onnxruntime-android` (QNN AAR) but QNN exclude is commented out — may bloat APK with Qualcomm runtime even if unused.

---

## 3. Core Playback Layer

Files reviewed: `ExoAudioPlayer.kt`, `AudioBookPlayer.kt`, `Media3PlayerService.kt`, `PlayerInstance.kt` (TtsPlayer pending).

### Architecture summary
- `PlayerInstance` (singleton `object`) holds `AudioBookPlayer` + `TtsPlayer` + `MediaCastServer`. Initialized from `MainActivity` / lazily re-initialized in the service.
- `AudioBookPlayer` is the high-level orchestrator: manages active book, chapter list, audio focus, sleep timers, progress persistence, cast switching. Delegates to a `MixingAudioPlayer` interface, concretely `ExoAudioPlayer` or `CastMixingAudioPlayer`.
- `ExoAudioPlayer` wraps `ExoPlayer` on a dedicated `HandlerThread` looper; manages logical chapters mapped onto physical files, doing manual `seekTo(absoluteMs)` instead of `ClippingConfiguration`.
- `Media3PlayerService` runs two `MediaSession`s (audiobook + TTS) and routes the notification to whichever is active.

### Findings

#### Concurrency / threading
- 🔴 **`AudioBookPlayer` is not thread-safe but is mutated from many threads.** Listener lists (`mStateListeners`, `mPlayListeners`) are plain `ArrayList`s iterated on callback threads while `add/remove` happen from UI/service threads → `ConcurrentModificationException` risk. Use `CopyOnWriteArrayList`.
- 🔴 **`state` setter iterates listeners on whatever thread sets state** (player looper, IO, main) with no synchronization. UI listeners may touch views off the main thread. The Exo callbacks post to main via `mCallbackHandler`, but `AudioBookPlayer.state` is also set directly elsewhere.
- 🟠 **Blocking constructor with `CountDownLatch.await(5s)`** in `ExoAudioPlayer.init` — if the player looper is busy, the constructor blocks the calling thread (often main during init) up to 5s; on timeout it proceeds with an uninitialized `lateinit player` → potential `UninitializedPropertyAccessException`/crash.
- 🟠 **`enThread` pattern is fragile**: every public method re-posts itself to the looper if called off-thread and returns. Calls become fire-and-forget async with no ordering guarantees relative to getters (`currentPlayTime` reads cached fields updated on the looper from any thread without volatile/sync → stale/torn reads).
- 🟡 `ioScope = CoroutineScope(Dispatchers.IO)` is never cancelled (`destroyInstance` quits the handler thread but leaks the scope/jobs). Long-lived singleton makes this mostly benign but it's a leak smell.

#### Correctness / robustness
- 🟠 **Progress is persisted on every 500ms tick** (`onProgressUpdate` → `persistProgress` → `ioScope.launch { dao.updateProgress + updateLastActivity }`). That's ~2 DB writes/sec/while playing, each spawning a coroutine. Should debounce/throttle (e.g., write every N seconds or on pause/stop/chapter change).
- 🟠 **Chapter "all finished" check runs on every finish** and iterates the whole file list; fine for small books, but combined with the fuzzy `durationInSecs - 2` tolerance can mis-mark completion.
- 🟡 Duplicated `isValidImageData` + artwork PNG compression logic across `ExoAudioPlayer` and `Media3PlayerService` (and likely elsewhere). Extract a util.
- 🟡 **Two separate "natural transition" detectors**: `onMediaItemTransition` (physical file boundary) AND the 500ms handler's manual `chapterEndMs` check. Both can fire `onPlayItemFinishedPlayback`; guarded by `bFinishHasBeenReported` but the dual-path logic is hard to reason about and a known bug magnet.
- 🟡 `seekTo` while `STATE_BUFFERING` stashes `pendingSeekPosition`, but a `seekToFile` during buffering does not — inconsistent pending-seek handling.
- 🟢 Many `Log.d("MINI"/"PERF"/"PERF")` debug logs left in production code paths (hot 500ms loop logs seek perf). Strip or gate behind BuildConfig.DEBUG.

#### Media3 service
- 🟠 **Defensive re-initialization of `PlayerInstance` is copy-pasted 3×** (`onCreate`, `onStartCommand`, `setupTtsSession`) — each rebuilds the DB and re-initializes. Indicates the init lifecycle/ownership is unclear. Centralize into one `ensureInitialized()`.
- 🟠 `resolveArtwork` re-compresses the bitmap to PNG (quality 90) **on the calling thread** every time metadata changes; PNG encoding of an 800px cover on the main/looper thread is non-trivial. Cache the encoded bytes with the bitmap.
- 🟡 The service holds strong references via `addPlayListener(this)` and removes them in `onDestroy`; OK, but if the service is recreated while the singleton persists, duplicate-add is prevented only by `contains()` identity (new instance each time) — acceptable.

#### Design
- 🟡 `PlayerInstance` is a global mutable singleton holding a `Context` (`@SuppressLint("StaticFieldLeak")`) — uses applicationContext so leak is contained, but global mutable state makes testing the playback layer essentially impossible and couples everything.
- 🟡 `AudioBookPlayer` mixes ~6 responsibilities (focus, persistence, sleep timer, cast switching, artwork decode, chapter math). Candidate for decomposition (e.g., `ProgressRepository`, `AudioFocusManager`, `SleepTimer`).
- 🟢 `setPlayer`/`switchToDefaultPlayer`/`switchToCastPlayer` mutate `mPlayer` reference from multiple threads (cast listener on main, but getters read it from looper) without synchronization.

---

## 4. TTS Engine Module (`:pocket_tts_engine`)

File reviewed: `PocketTtsManager.kt` (1228 lines). C++ bridge pending deeper review.

### Architecture summary
Three-stage pipeline with separate thread pools:
- **Synthesis** (`Dispatchers.Default` + SupervisorJob): chunks text, calls native `synthesizeStreaming`, pushes PCM into a bounded `Channel<AudioSegment>` (depth 10) using `trySendBlocking` for backpressure.
- **Playback** (single-thread executor): drains channel, writes PCM to `AudioTrack` (blocking), tracks `totalBytesWritten`.
- **Tracking** (single-thread executor): polls `audioTrack.playbackHeadPosition` every 30ms to fire `onSentenceStarted` UI highlights at the right moment.
- Generation counter (`AtomicInteger`) invalidates stale work after stop/flush.

This is genuinely sophisticated and the threading rationale is well-documented. But it is also the riskiest, least-testable part of the codebase.

### Findings

#### Correctness / concurrency
- 🔴 **Dual listener mechanism**: both a single `listener` field AND a `listeners` list, notified together. `addListener`/`removeListener` mutate a plain `mutableListOf` while `notify*` iterates it from a main-thread `Handler.post` — `ConcurrentModificationException` risk; not thread-safe. Pick one mechanism; make it concurrent.
- 🔴 **`isInitialized`/`isEngineReady`/`isNarrating` flags coordinate native engine state across 3 thread pools with only partial `@Volatile`/mutex coverage.** E.g. `start()` checks `if (isInitialized) return` then launches async init — two rapid `start()` calls race; `isInitialized` is set true only at the end of a mutex block but the guard isn't inside the mutex. Engine can be double-initialized or used before ready.
- 🟠 **`shouldEnterHighPerformanceMode` does a full `initEngine`+`loadVoice`+synthesize+`releaseEngine` just to benchmark, then `initializeEngine` does it ALL again.** Doubles cold-start time. The benchmark result (`isHighPerformanceMode`) is computed but **never actually used** to change providers — `detectBestProviders()` always returns `arrayOf("xnnpack")` regardless. Dead/misleading code.
- 🟠 **`totalBytesWritten` is a plain `Long` read by the tracking thread and written by the playback thread** without `@Volatile` or atomics. `startFrame`/`endFrame` math can read a torn/stale value → mis-timed highlights. (`sentenceMetadataQueue` is concurrent, but the counter feeding it isn't.)
- 🟠 **`stop()` calls `audioTrack.stop()` then `narrate()` reuses the same AudioTrack** assuming head position resets. Reusing a stopped AudioTrack in STREAM mode is fragile; the `totalBytesWritten=0` reset relies on exact head-position semantics that vary by device/OEM.
- 🟡 `release()` cancels scopes and shuts down executors, but `getInstance` singleton is never nulled — a released manager stays referenced and cannot be restarted cleanly.
- 🟡 `pause()`/`resume()` only pause AudioTrack; synthesis producers keep running and can fill the channel, but the "drain + wait for hardware" completion loop in `startPlaybackJobs` busy-waits with `delay(100)` checking `playbackHeadPosition` — works but is polling-heavy.

#### Text processing (`preprocessText` / `stripUnspokenCharacters`)
- 🟡 Genuinely clever contraction expansion, but it is **pure heuristic with zero tests** — exactly the kind of logic that should be unit-tested (it's deterministic, no Android deps). High ROI test target. (The one existing test is for EbookReaderViewModel, not this.)
- 🟡 `"it's" -> "its"` always (loses "it is" / "it has"); `"ain't" -> "is not"`; these are acknowledged lossy choices but will mis-read common sentences. Document as known limitations.
- 🟢 Regexes are compiled as fields (good). Order dependence between the two passes is subtle and undocumented in terms of failure modes.

#### Packaging / lifecycle
- 🟠 `copyAssetsToInternalStorage` copies model+voice files synchronously on the calling coroutine; only copies if dest doesn't exist, so **no versioning** — updated models in a new APK won't overwrite stale copies in internal storage. Needs a version stamp.
- 🟢 `System.loadLibrary` in `companion init` — fine, but no graceful handling if the .so is missing for an unsupported ABI (only arm64-v8a shipped) → `UnsatisfiedLinkError` crash on x86 emulators.

---

## 5. Persistence Layer (Room)

Files: `AudioDatabase.kt`, `AudioBookEntity.kt`, `AudiobookDao.kt`, `AudioRepository.kt` (+ other DAOs/entities seen by name).

### Findings
- 🔴 **Destructive migration with no migrations defined.** `version = 6`, `exportSchema = false`, `fallbackToDestructiveMigration(false)`, and the only `onOpen` callback is empty ("Handle migrations here if needed"). **Every schema version bump wipes the entire user library** (books, collections, bookmarks, progress). For an app where re-scanning a large SAF library is slow and metadata-heavy, this is a serious data-loss risk for existing users. Need real `Migration` objects + `exportSchema = true`.
- 🟠 **CLAUDE.md says "version 5" but the DB is version 6** — doc drift; and indicates the version was bumped (which, per above, would have wiped data) without migration.
- 🔴 **`audioBookId` is generated with `Math.random()`** (`floor(Math.random()*9e9)+1e9`) in `LibraryBuilderSAF.addBook`. This is a non-unique business key used as the join key across `audiofiles`, `bookmarks`, etc. Collisions are unlikely but possible, and there's a parallel `@PrimaryKey autoGenerate id:Int` that's largely unused → **two competing identity schemes**. Use the autogenerated PK or a UUID.
- 🟠 **No `@Index` on `audiofiles.audioBookId`** (the `@Relation` join column) nor `audiobooks.audioBookId`/`collectionId`. Every `AudioBookAndFiles` query and collection query does a table scan. Add indices.
- 🟠 **`AudioBookEntity.image: ByteArray` stores cover BLOBs in the row**, and `getAudioBooks()` returns `LiveData<List<AudioBookAndFiles>>` — loading *all* books with embedded image blobs + all file rows on the observer thread. The scanner actually writes `image = ByteArray(0)` and uses `imageURL` file paths, so the BLOB column is mostly dead weight — but `CollectionEntity.coverArt` *does* store bytes. Inconsistent artwork strategy (file path vs BLOB). Pick one (prefer file path / disk cache).
- 🟡 `AudioBookEntity` is a non-data `class` with `var` fields and a `ByteArray` (no `equals/hashCode`), while `AudioBookFileEntity` is a `data class` with a mutable `var index:Int?` nullable PK-adjacent field. Inconsistent modeling; nullable `index` complicates ordering logic everywhere.
- 🟡 `AudioRepository` is a thin pass-through with no caching/transaction boundaries; `deleteAllData` isn't a `@Transaction` so a partial failure leaves orphaned rows.
- 🟢 DB singleton is correct (double-checked locking + `@Volatile`).

---

## 6. Library Scanning (`LibraryBuilderSAF`)

### Findings
- 🟠 **Redundant, expensive metadata reads.** Per file the scanner can parse metadata 3+ times: `M4bClassifier.classify` / `looksLikeSeries` (`readAlbumsAndDurations`) during `classifyFolder`, then **again** in `addBook → getMediaInfo`, which itself runs BOTH `MediaMetadataRetriever` AND Media3 `MetadataRetriever` (two full container parses) per file. On large libraries this is very slow and battery-heavy. Cache `MediaInfo` per URI within a scan.
- 🟠 **Scan kicks off in an `init {}` block on a fire-and-forget `ioScope`** with no cancellation, no progress callback, and no completion signal to the UI. A `LibraryBuilderSAF` instance starts scanning the moment it's constructed — surprising side-effecting constructor. Hard to cancel, test, or show progress.
- 🟠 **`removeMissingItems` defaults to `true`** and deletes any book/collection whose `source` URI doesn't currently resolve. If SAF permission is transiently unavailable or a volume is unmounted, this **silently deletes the user's library entries** (and their progress/bookmarks). Should require the tree to be reachable before pruning, or soft-delete.
- 🟡 **Deep recursion** with no depth guard; pathological/looping trees (or symlink-like SAF providers) could blow the stack or loop. Also recurses into subdirs *after* classifying a folder as a BOOK, which can double-add nested content.
- 🟡 `logDatabaseContents()` reads `repository.rootCollections.value` (LiveData) from an IO thread — value may be null/stale; debug-only but fragile. Heavy `Log.d` dumping the whole DB on every scan.
- 🟡 `MediaMetadataRetriever` is created/released per call without `use{}`/try-finally in every path (the `isLongAudio` path releases only on success — leak on exception, though `MMR` isn't `Closeable` pre-API29).
- 🟢 Large block comment with editing instructions ("Delete isLikelyPartFile()… Paste everything below") left in source — leftover refactor scaffolding.

---

## 7. Native Bridge (`pocket_tts_bridge.cpp`, 2379 lines)

Reviewed JNI boundary + resource management (not the full ONNX inference logic).

### Findings
- 🔴 **Native memory leak in `synthesizeAudioChunk`.** It `malloc(bytes)`, `memcpy`s the PCM, and returns `env->NewDirectByteBuffer(buf, bytes)`. `NewDirectByteBuffer` does **not** take ownership — when the Kotlin `ByteBuffer` is GC'd, the `malloc`'d block is **never freed**. Every call leaks. This path is used by `speakBlocking` and by the startup benchmark (`shouldEnterHighPerformanceMode` calls it 3×/launch). The streaming path (`NewByteArray`) is fine. Fix: free after copy, use a pooled buffer, or have Kotlin call a `freeBuffer(buf)` native fn.
- 🟠 **`g_engine` is a global raw pointer**; `releaseEngine()` does `delete g_engine` without holding `engine_mutex_`. If any synthesis call is in flight on another thread, this is a **use-after-free / double-free** risk. Kotlin guards most paths via `synthesisMutex`, but `release()`/`restart()` paths and the benchmark's `releaseEngine()` are not fully serialized against in-flight native calls.
- 🟡 Per-method `engine_mutex_` serializes all native calls — correct for safety, but means synthesis and voice-load can't overlap; acceptable for a single-stream TTS.
- 🟢 JNI string/local-ref handling (`ReleaseStringUTFChars`, `DeleteLocalRef`, `ExceptionCheck/Clear` in the streaming callback) is generally careful and correct.

---

## 8. Manifest / Platform

- 🟠 **`Media3PlayerService` is `android:exported="true"`** with a `MediaBrowserService` intent filter but no permission guard. Exported media services are a known surface; confirm this is intentional (needed for Android Auto/Assistant) and consider restricting.
- 🟠 **`android:usesCleartextTraffic="true"`** app-wide — the local `MediaCastServer` (HTTP for casting) likely needs it, but enabling cleartext globally is broad. Scope it via a network security config to the local cast server only.
- 🟡 **`android:requestLegacyExternalStorage="true"`** is set, yet CLAUDE.md states the app is SAF-only with no `READ_EXTERNAL_STORAGE`. Legacy flag is a no-op on API 30+ and contradicts the stated storage model — remove.
- 🟡 `android:allowBackup="true"` (default) — the Room DB + SAF permissions will be backed up; restored installs may have stale book entries pointing at unauthorized URIs. Consider `fullBackupContent` rules.
- 🟢 `POST_NOTIFICATIONS` declared (good for API 33+); ensure it's requested at runtime.

---

## 9. UI Layer (sampling)

Existing test: `EbookReaderViewModelTest` — tests `splitToSentences` via reflection on a `Proxy` DAO. Good intent (verifies no characters lost in sentence offset mapping), but reaches into a private method by reflection because the logic isn't extracted to a testable pure function.

### MainActivity (599 lines)
- 🟠 **`AudioRepository` is constructed 4+ separate times** inside `MainActivity` (in `onCreate` twice, `checkAndLoadLibrary`, `resultLauncher`). Repository should be a single app-scoped instance (DI / Application class). Same for ad-hoc `AudioDatabase.getDatabase` calls scattered around.
- 🟠 **`onCreate` does a lot of heavy work**: TTS engine start, duplicate removal (full table scan), last-book restoration (multiple `...Sync` DB reads), library scan trigger, theme setup. Several overlapping `lifecycleScope.launch` blocks race each other (e.g. restoration vs. `removeDuplicateBooks` vs. `checkAndLoadLibrary` all hit the DB concurrently with no ordering). Restoration logic should live in a ViewModel.
- 🟠 **No DI framework** (Hilt/Koin). Everything is manual singletons + `new` at call sites. This is the root cause of the repeated-construction and global-state smells throughout.
- 🟡 Mini-player logic, cover loading, bitmap sampling, and nav visibility rules all live in the Activity (god-activity). `loadCover`/`calculateInSampleSize` duplicated from `AudioBookPlayer`.
- 🟡 Listeners (`playerListener`, `stateListener`) added to the global `PlayerInstance` and removed in `onDestroy` — but `runOnUiThread` callbacks can fire after the activity is finishing; mostly guarded by lifecycle but fragile.
- 🟢 Lots of `Log.d("MINI", …)`/`"MainActivity"` debug logging left in.

### HomeViewModel (247 lines)
- 🟠 **Complex hand-rolled `MediatorLiveData` fan-in with `audioDataStale`/`collectionsStale` boolean flags** to avoid emitting half-updated state. This is fragile and order-dependent (comments admit reliance on which LiveData "fires first"). A single `combine` over Flows (or `StateFlow`) would be far more robust and testable.
- 🟠 **`transform()` runs on the LiveData/main thread** for every book on every emission — builds full `AudioBook` graphs (including copying chapter lists) synchronously. With a large library this janks the UI. Map on a background dispatcher.
- 🟡 `authors` are modeled as synthetic `CollectionEntity` with `path = "author://..."` — overloading the collection type as a pseudo-grouping. Works but muddies the model.
- 🟡 `recentlyAdded` uses a magic `2592000000L` (30 days) literal.
- 🟢 Overall MVVM separation here is reasonable; the ViewModels are the cleanest layer.

### General UI observations
- 🟠 View binding via `findViewById` throughout (no ViewBinding/DataBinding) → verbose, error-prone, no null safety on layout changes.
- 🟡 Largest files are Fragments/Adapters (`EbookReaderFragment` 1098, `AudioRecyclerAdapter` 842, `PlayerFragment` 745, `SettingsFragment` 694) — these are doing too much (business logic in views). Candidates for extraction into ViewModels/use-cases.
- 🟡 Heavy reliance on `SharedPreferences` read directly from many classes (`"kross_books"`, `preferences_open_books`) as a de-facto global settings bus, with magic string keys and no central settings abstraction.

---

## 10. Cross-Cutting Themes

1. **No dependency injection** → global singletons (`PlayerInstance`, `PocketTtsManager.instance`, `AudioDatabase`), repositories re-instantiated everywhere, near-zero testability. This is the single biggest architectural lever.
2. **Thread-safety is ad-hoc.** Plain `ArrayList`/`mutableListOf` listener registries mutated across threads; shared counters without volatile; `mPlayer` reference swapped across threads. Works "most of the time," fails under races.
3. **Logging noise.** Pervasive `Log.d("MINI"/"PERF"/"MINI")` including in hot loops — should be gated behind `BuildConfig.DEBUG` or a Timber-style tree stripped in release.
4. **Duplication.** Bitmap decode/sample, `isValidImageData`, artwork handling, repository construction, DB re-init all copy-pasted in 3–4 places.
5. **Data-loss footguns.** Destructive DB migration + aggressive `removeMissingItems` + random business IDs.
6. **Resource lifecycle.** Native malloc leak, uncancelled `CoroutineScope(Dispatchers.IO)` in multiple classes, AudioTrack reuse assumptions.
7. **Comments and editing scaffolding left in source** ("did this one get changed too?", "DROP-IN REPLACEMENTS … Paste below", "REMOVED loadNextAndPlay()") — signals rapid iteration without cleanup passes.

### Feasibility of maintenance
The app is **feature-rich and the hard parts (TTS pipeline, chapter mapping, SAF scanning) actually work and are thoughtfully commented** — that's real value. But maintainability is currently **moderate-to-low** and trending down:
- Several files exceed 600–1100 lines with mixed responsibilities.
- The lack of DI + global mutable state means any change to playback/persistence risks wide, untestable blast radius.
- Effectively zero automated test coverage means every refactor is manual-QA-gated.
- A solo developer can keep moving (the code is internally consistent in its patterns), but onboarding a second developer or shipping confidently to the Play Store would be painful today.

**Verdict:** Maintainable by its author in the short term; needs the structural fixes below before it's safely maintainable by a team or at scale.

---

## 11. Prioritized Recommendations

### P0 — Correctness / data-loss / leaks (do first)
1. Fix the **native `malloc` leak** in `synthesizeAudioChunk` (free after copy or add `freeBuffer`).
2. Add **Room migrations** + `exportSchema = true`; stop relying on destructive fallback. Write a migration for v5→v6 retroactively if any user data exists.
3. Replace `Math.random()` **book IDs** with autogenerated PK or UUID; add `@Index` on join columns.
4. Make `removeMissingItems` **safe** (only prune when the tree root is verifiably reachable; consider soft-delete).
5. Guard `releaseEngine()`/engine teardown against in-flight native calls (mutex around `delete g_engine`).
6. Make listener registries thread-safe (`CopyOnWriteArrayList`); mark cross-thread shared scalars `@Volatile`/atomic (`totalBytesWritten`).

### P1 — Architecture / testability
7. Introduce **DI (Hilt)**; make `AudioRepository`, DB, players injected singletons. Remove repeated construction and the 3× service re-init.
8. Extract `AudioBookPlayer` responsibilities (focus, sleep timer, progress persistence w/ **debounce**, artwork) into focused classes.
9. Pull pure logic into testable units: `preprocessText`/contraction expansion, `chunkText`, `M4bClassifier` scoring, chapter math, `classifyFolder` heuristics.
10. Debounce progress persistence (write on pause/chapter-change/every N s, not every 500 ms).
11. Cache `MediaInfo` per URI during a scan; stop double-parsing with both retrievers.

### P2 — Build / hygiene / polish
12. Enable R8/`minifyEnabled true` + proper keep rules for release; bump versionCode/Name.
13. Consolidate to a single Gradle DSL + full version catalog; migrate kapt→KSP.
14. Make `fetchPocketTtsAssets` cross-platform (Gradle/Kotlin, not PowerShell-only).
15. Gate/strip debug logging in release.
16. Add asset versioning so model/voice updates propagate to internal storage.
17. Adopt ViewBinding; split the 600–1100-line Fragments/Adapters.
18. Tighten manifest: scope cleartext via network-security-config, reconsider exported service, drop `requestLegacyExternalStorage`, backup rules.

---

## 12. Testing Strategy

Current state: **~0 meaningful coverage** (2 template stubs + 1 reflection-based test). The codebase wasn't built for testing (globals, Android deps in core classes), so the strategy is staged: make code testable, then test it.

### Stage 0 — Enable testing
- Add JVM test deps: JUnit5 (or stick with JUnit4), **Robolectric**, **MockK**, **Turbine** (Flow/LiveData), `kotlinx-coroutines-test`, `androidx.arch.core:core-testing` (InstantTaskExecutorRule), Room `testing` artifact.
- Introduce DI so collaborators can be faked. Add `Dispatchers` injection (a `DispatcherProvider`) so coroutine code is testable deterministically.

### Stage 1 — Pure unit tests (highest ROI, no emulator)
Target the deterministic logic that currently has none:
- **Text processing** (`PocketTtsManager.preprocessText`, `stripUnspokenCharacters`, `chunkText`): table-driven tests of contractions ('d/'s disambiguation, possessives, casing), URL/markdown stripping, sentence chunking + the 5-word merge rule, and the "no characters lost" invariant. Extract these to a stateless object/file first.
- **`M4bClassifier`** weighted scoring: feed synthetic filenames/durations/tag combos, assert PART vs BOOK and the `looksLikeSeries` heuristics (album diversity, avg-duration threshold).
- **Chapter math** in `AudioBookPlayer` (`calculateTotalElapsed`, `calculateTotalDuration`, seek-to-global → track/offset, end-of-chapter detection with the `-2s` tolerance).
- **`EbookReaderViewModel.splitToSentences`** (already partially tested) — make the method internal/public and drop the reflection.
- **`EpubParser`** HTML-strip / chapter split against sample EPUB fragments.

### Stage 2 — ViewModel tests
- `HomeViewModel`: feed fake repository LiveData/Flows; assert `started`/`finished`/`recentlyAdded`/`authors` filtering and the `homeSections` fan-in (this is exactly the fragile staleness logic that needs a regression net). Use Turbine + InstantTaskExecutorRule.
- `BookShelfViewModel`, `BookTracksViewModel`, `SettingsViewModel`, `EbookReaderViewModel` (DB-backed bits with a fake DAO).

### Stage 3 — Room / persistence (Robolectric or instrumented)
- In-memory Room DB tests for each DAO: relations (`AudioBookAndFiles`), `excludeBook`, `markAllChaptersComplete`, collection hierarchy / `getAllSubCollectionIds` recursion, `updateProgress`.
- **Migration tests** (`MigrationTestHelper`) once schemas are exported — non-negotiable given the data-loss risk.

### Stage 4 — Concurrency / pipeline (JVM where possible)
- `PocketTtsManager` with a **fake native layer** (inject the `external` calls behind an interface): verify generation-counter invalidation on `stop()`/`flushPending()`, channel backpressure, that `narrate→stop→narrate` doesn't double-notify, sentence-metadata frame tracking, and that no `onSentenceStarted` fires for stale generations. This is where the subtle bugs live; a fake AudioTrack/clock makes it deterministic.
- Stress test listener registries for `ConcurrentModificationException` once made thread-safe.

### Stage 5 — Instrumented / integration (emulator + device)
- **Native smoke test** (arm64 device/emulator): init engine, synthesize a sentence, assert non-empty PCM, then loop N times under a memory watch to **catch the malloc leak regression**.
- **MediaSession/service**: start `Media3PlayerService`, assert notification appears, two-session switching (audiobook ↔ TTS) routes `onGetSession` correctly, media-button (prev/next chapter) commands hit `AudioBookPlayer`.
- **SAF scan**: build a fixture document tree (test ContentProvider or a temp tree), run `LibraryBuilderSAF`, assert book/collection/chapter rows; explicitly test that a transiently-missing tree does **not** wipe the library.
- **Playback E2E** with a short bundled M4B containing chapters: play, seek across chapter boundary, skip/previous, sleep timer end-of-chapter, resume-after-restart position fidelity.

### Stage 6 — UI (Espresso, thin)
- Smoke flows only (they're expensive): first-launch walkthrough, pick library → list populates, open book → mini-player shows, open reader → TTS play/pause. Keep these few; push logic down so most coverage is in faster layers.

### Tooling / CI
- Wire `./gradlew test` + `connectedAndroidTest` into CI; add JaCoCo coverage with a ratchet (start low, forbid regressions).
- Add Android Lint + ktlint/detekt to catch the logging, magic numbers, and large-method smells automatically.
- Add a LeakCanary (debug) integration to surface the Activity/Context/Scope leaks noted above.

### Suggested first sprint (concrete)
1. Extract TTS text-processing + `chunkText` to a pure file; write the table tests (Stage 1).
2. In-memory Room tests for `AudiobookDao` relations + `getAllSubCollectionIds` (Stage 3).
3. `HomeViewModel.homeSections` fan-in test (Stage 2).
4. Native synthesize-loop leak test (Stage 5 smoke).
These four give immediate regression protection over the riskiest deterministic logic while DI is introduced in parallel.

---

## 13. Status — AUDIT COMPLETE
All planned sections reviewed. Remaining files not deep-read (lower risk, similar patterns expected): `CastMixingAudioPlayer`, `MediaCastServer`, `EbookReaderFragment` internals, `AudioRecyclerAdapter`, voice-cloning module, walkthrough screens. Spot-check these if touching casting or the reader; the cross-cutting findings (DI, threading, logging, view binding) apply to them too.

---

# PART B — Remediation Plans

> Scope note: The app is **pre-release**. Release-gated items are intentionally **excluded** from the prompts below and will be handled before launch: destructive DB migration / `exportSchema`, `versionCode`/`versionName`, R8/`minifyEnabled`, signing config, manifest hardening (cleartext config, exported service), backup rules. Everything below is safe-to-do-now correctness, leak, hygiene, and architecture work.
>
> **Sequencing:** Do the architectural plan (§15) *before* building out the full testing strategy (§12). DI + extraction of pure logic are prerequisites for most high-value tests; testing un-refactored global/singleton code would mean throwaway scaffolding. The standalone fixes in §14 are independent and can be done anytime (ideally before/alongside the architecture work, since several are one-file changes).

## 14. Hand-off Prompts for Easily-Fixed Issues

Each prompt below is self-contained: hand exactly one to an agent. They assume the repo at `com.krossreg.frostbooksplayer`, Kotlin 2.2.10, AGP 9.1.1, minSdk 26. Prompts are ordered roughly by severity then ease.

---

### FIX-01 — Native memory leak in `synthesizeAudioChunk` 🔴
**Files:** `pocket_tts_engine/src/main/cpp/pocket_tts_bridge.cpp`, `pocket_tts_engine/src/main/java/com/example/pocket_tts_engine/PocketTtsManager.kt`

> The JNI function `Java_com_example_pocket_1tts_1engine_PocketTtsManager_synthesizeAudioChunk` (around line 2300 in `pocket_tts_bridge.cpp`) allocates a buffer with `malloc(bytes)`, `memcpy`s PCM into it, and returns it via `env->NewDirectByteBuffer(buf, bytes)`. `NewDirectByteBuffer` does NOT take ownership of `buf`, and nothing ever calls `free()` on it — so every call to `synthesizeAudioChunk` leaks `bytes` of native memory. This path is used by `PocketTtsManager.speakBlocking()` and by the startup benchmark `shouldEnterHighPerformanceMode()` (which calls it 3× per launch).
>
> Fix it. Preferred approach: since the Kotlin callers immediately copy the buffer contents into a JVM `ByteArray` (`buffer.get(bytes)`) and then discard the `ByteBuffer`, switch the JNI function to return a `jbyteArray` directly (like the streaming path already does with `NewByteArray`/`SetByteArrayRegion`), eliminating the manual `malloc` entirely. Update the `external fun synthesizeAudioChunk(...)` declaration in `PocketTtsManager.kt` from `ByteBuffer?` to `ByteArray?` and adjust the two call sites (`speakBlocking`, `shouldEnterHighPerformanceMode`) accordingly — they currently do `buffer.remaining()`, `buffer.get(bytes)`, etc.
>
> If you instead keep returning a DirectByteBuffer for any reason, add a companion `external fun freeSynthesisBuffer(buf: ByteBuffer)` JNI function that `free()`s the pointer, and call it in a `finally` after every consumer copies the data. Do NOT leave the malloc unmanaged.
>
> Acceptance: no `malloc` whose result escapes via `NewDirectByteBuffer` without a matching free; `./gradlew assembleDebug` compiles; the streaming path (`synthesizeStreaming`) is unchanged.

---

### FIX-02 — Thread-safe listener registries 🔴
**Files:** `app/src/main/java/com/krossreg/frostbooksplayer/core/AudioBookPlayer.kt`, `pocket_tts_engine/src/main/java/com/example/pocket_tts_engine/PocketTtsManager.kt`

> Several listener collections are plain `ArrayList`/`mutableListOf` that are iterated on callback threads (player looper, playback/tracking threads, main) while `add`/`remove` happen from other threads. This risks `ConcurrentModificationException`.
>
> In `AudioBookPlayer.kt`: change `mStateListeners` and `mPlayListeners` from `ArrayList<...>` to `java.util.concurrent.CopyOnWriteArrayList<...>`. The `state` setter and the `mixingAudioPlayerEventListener` callbacks iterate these — that iteration is now safe; keep behavior identical.
>
> In `PocketTtsManager.kt`: the class has BOTH a single `listener` field and a `listeners: mutableListOf` list, both notified in `notifySentenceStarted`/`notifyNarrationComplete`/`notifyPlaybackStateChanged`. Change `listeners` to `CopyOnWriteArrayList`. (Do not remove the dual mechanism in this prompt — that's a separate refactor; just make the list concurrent.)
>
> Acceptance: no plain mutable list is iterated across threads for listener dispatch; compiles; no behavior change beyond thread-safety.

---

### FIX-03 — `@Volatile` on cross-thread scalar in TTS pipeline 🟠
**File:** `pocket_tts_engine/src/main/java/com/example/pocket_tts_engine/PocketTtsManager.kt`

> `totalBytesWritten: Long` is written by the playback coroutine (single-thread `playbackDispatcher`) inside `startPlaybackJobs`'s consumer loop, and read concurrently by the tracking coroutine (`trackingDispatcher`) and the "drain + wait for hardware" loop to compute `startFrame`/`endFrame`. It has no memory-visibility guarantee, so the tracking thread can read a stale/torn value and mis-time `onSentenceStarted` highlights.
>
> Mark `totalBytesWritten` as `@Volatile`. (It's only ever incremented from the single playback thread, so volatile is sufficient — no atomic needed. The reset to 0 in `stop()` happens after jobs are cancelled.) Verify all reads/writes still compile.
>
> Acceptance: `@Volatile private var totalBytesWritten = 0L`; no other logic change.

---

### FIX-03b — Guard native engine teardown against in-flight calls 🟠
**File:** `pocket_tts_engine/src/main/cpp/pocket_tts_bridge.cpp`

> `g_engine` is a global raw pointer. `releaseEngine()` (JNI fn near line 2376) does `delete g_engine; g_engine = nullptr;` WITHOUT holding the engine's `engine_mutex_`. The per-method `std::lock_guard<std::mutex> lock(engine_mutex_)` inside synthesize/loadVoice/etc. protects individual calls, but a concurrent `delete` during an in-flight synthesis is a use-after-free / double-free.
>
> Add a global `std::mutex` (e.g. `g_engine_mutex`) that guards the lifecycle pointer itself. Lock it in `releaseEngine` around the `delete`, and in `initEngine` around the `new PocketTtsEngine()` / null-check. The simplest correct fix: every JNI entry point that dereferences `g_engine` should take `g_engine_mutex` to read the pointer into a local before use, OR (lighter) ensure `releaseEngine` cannot run concurrently with any synthesize call. Given the Kotlin layer already serializes most calls via `synthesisMutex`, the minimal robust fix is: wrap the body of `releaseEngine` and `initEngine` in `std::lock_guard<std::mutex>(g_engine_mutex)`, and have `synthesizeAudioChunk`/`synthesizeStreaming` also acquire it briefly to validate `g_engine != nullptr` before calling into it. Keep `engine_mutex_` as-is for intra-engine serialization.
>
> Acceptance: no path can `delete g_engine` while another thread holds a pointer to it; compiles for arm64-v8a.

---

### FIX-04 — Add Room indices on join columns 🟠
**Files:** `app/src/main/java/com/krossreg/frostbooksplayer/core/db/AudioBookEntity.kt` (and `CollectionEntity`/`EbookEntity` definitions — find them in `core/db/`)

> The `@Relation` between `audiobooks` and `audiofiles` joins on `audioBookId`, and collection queries filter on `collectionId`/`parentCollectionId`, but there are no `@Index` annotations, so these are full table scans (Room even emits a warning for un-indexed `@Relation` columns).
>
> Add indices:
> - `audiofiles.audioBookId` → `@Entity(tableName="audiofiles", indices=[Index("audioBookId")])` on `AudioBookFileEntity`.
> - `audiobooks.audioBookId` and `audiobooks.collectionId` → indices on `AudioBookEntity`.
> - `collections.parentCollectionId` and any `ebooks.collectionId` → indices on those entities.
>
> NOTE: This changes the DB schema. Per project decision, destructive migration handling is deferred (pre-release), so a schema bump that wipes data is acceptable for now — but **bump the `version` in `AudioDatabase.kt`** so Room doesn't crash on an existing dev install. Add a code comment that real migrations are a pre-release task. Do not add migration objects in this prompt.
>
> Acceptance: indices present; `./gradlew assembleDebug` compiles; app launches and scans a library without Room schema-hash crash.

---

### FIX-05 — Replace `Math.random()` book IDs with a stable unique ID 🔴
**File:** `app/src/main/java/com/krossreg/frostbooksplayer/core/LibraryBuilderSAF.kt` (`addBook`)

> `addBook` generates `audioBookId` via `floor(Math.random()*9_000_000_000L)+1_000_000_000L`. This Long is the cross-table join key (used by `audiofiles.audioBookId`, bookmarks, progress). `Math.random()` can collide and is semantically wrong for an identity.
>
> Replace it with a deterministic, collision-free ID. Preferred: derive a stable ID from the book's `source` URI string (which is already unique per book and used for dedup via `getAudioBookBySourceSync`), e.g. a 63-bit positive hash: `source.hashCode()` is too weak — use a stable 64-bit hash (e.g. `java.util.UUID.nameUUIDFromBytes(source.toByteArray()).mostSignificantBits and Long.MAX_VALUE`). This makes re-scans idempotent (same source → same id) which also helps the existing "skip if exists" logic.
>
> Be careful: `audioBookId` is assigned BEFORE the existing-book check returns; ensure the id is computed from `source` so a re-added book keeps its id. Verify nothing else relies on ids being random. Since this is pre-release, no data migration is needed.
>
> Acceptance: ids are deterministic from `source`; re-scanning the same library does not create duplicate books with different ids; compiles.

---

### FIX-06 — Make `removeMissingItems` safe against transient SAF loss 🔴
**File:** `app/src/main/java/com/krossreg/frostbooksplayer/core/LibraryBuilderSAF.kt`

> `removeMissingItems` (called after a scan when the `remove_missing` pref is true, default true) deletes every book/collection whose `source`/`path` URI fails `documentExists()`. If the SAF tree is transiently unreachable (permission revoked, volume unmounted, provider hiccup), this **silently deletes the user's entire library** plus their progress and bookmarks.
>
> Add a guard: before pruning, verify the scan's root tree is actually reachable (e.g. confirm the root `uri` passed to the constructor resolves via `documentExists`, and that at least some documents were enumerated during the scan). If the root is not reachable, skip pruning entirely and log a warning — do NOT delete anything. Also consider: only prune items whose source is a descendant of the currently-scanned root (don't prune books from a different, currently-unmounted library root).
>
> Acceptance: when the root tree is unreachable, zero deletions occur; when the root is reachable and a specific child is genuinely gone, that child is still pruned as before.

---

### FIX-07 — Debounce progress persistence 🟠
**File:** `app/src/main/java/com/krossreg/frostbooksplayer/core/AudioBookPlayer.kt`

> `onProgressUpdate` fires every ~500ms during playback and calls `persistProgress`, which launches a coroutine doing `dao.updateProgress(...)` + `audiobookDao.updateLastActivity(...)` — ~2 DB writes/sec, each a new coroutine, for the entire listening session.
>
> Debounce DB persistence: keep updating the in-memory `play.elapsedSeconds` and notifying UI listeners every tick (don't change UI responsiveness), but only WRITE to the DB at most once every N seconds (e.g. 5s) OR immediately on important transitions: `pause()`, `stop()`, chapter change (`onPlayItemBeganPlayback`/`onPlayItemFinishedPlayback`), and `destroyInstance()`. Implement with a "last persisted at" timestamp/elapsed check inside `persistProgress`, plus a forced flush from the transition points. Make sure the final position is always flushed on pause/stop so resume is accurate.
>
> Acceptance: during continuous playback, DB progress writes occur ~1/5s not ~2/s; pausing or changing chapter writes the exact current position immediately; resume-after-kill still restores the correct position.

---

### FIX-08 — Cache `MediaInfo` per URI during a scan 🟠
**File:** `app/src/main/java/com/krossreg/frostbooksplayer/core/LibraryBuilderSAF.kt` (and check `M4bClassifier.kt`)

> During a single scan, the same audio file's metadata is parsed multiple times: `classifyFolder` → `M4bClassifier.classify` / `looksLikeSeries` (`readAlbumsAndDurations`) reads tags/duration, then `addBook` → `getMediaInfo` reads everything AGAIN, and `getMediaInfo` itself runs BOTH `MediaMetadataRetriever` AND Media3 `MetadataRetriever` (two full container parses) per file. On large libraries this is very slow and battery-heavy.
>
> Add a per-scan cache keyed by document URI string (a `mutableMapOf<String, MediaInfo>` field on `LibraryBuilderSAF`, cleared at scan start) so `getMediaInfo` is computed at most once per file per scan. If feasible, also have the classification phase reuse cached duration/album data instead of re-reading. Do not change the metadata extraction logic itself — just memoize it. Be mindful of memory: `MediaInfo` holds `artwork: ByteArray?`; if the cache grows large, cache everything EXCEPT artwork, or evict after `addBook` consumes it.
>
> Acceptance: scanning a folder parses each file's metadata once; book/chapter output is identical to before; measurable reduction in scan time on a multi-file library.

---

### FIX-09 — Gate debug logging behind `BuildConfig.DEBUG` 🟢
**Files:** project-wide; hot spots: `ExoAudioPlayer.kt`, `AudioBookPlayer.kt`, `LibraryBuilderSAF.kt`, `MainActivity.kt`, `Media3PlayerService.kt`

> There is pervasive `android.util.Log.d(...)` with tags like `"MINI"`, `"PERF"`, `"KROSS_SCAN"`, including inside hot loops (the 500ms `ExoAudioPlayer` update handler logs seek perf; `LibraryBuilderSAF` dumps the whole DB every scan). These run in release builds and add overhead + log noise.
>
> Introduce a thin logging wrapper in a new file `app/src/main/java/com/krossreg/frostbooksplayer/utils/Log.kt` (or reuse an existing utils package) — e.g. `object KLog { fun d(tag,msg){ if (BuildConfig.DEBUG) Log.d(tag,msg) } ... }` — and replace `Log.d`/`Log.v` calls in the hot paths and scanner with it. Keep `Log.e`/`Log.w` for genuine errors. Do NOT remove error logging. Ensure `app/build.gradle` has `buildFeatures { buildConfig true }` if `BuildConfig` isn't generated. Start with the listed hot-spot files; a full sweep can follow.
>
> Acceptance: debug-level logs in the hot paths are compiled out / no-op in release; errors still log; compiles.

---

### FIX-10 — Remove dead/misleading TTS perf-mode code 🟡
**File:** `pocket_tts_engine/src/main/java/com/example/pocket_tts_engine/PocketTtsManager.kt`

> `start()` runs `shouldEnterHighPerformanceMode(language)` which does a full `initEngine`+`loadVoice`+synthesize+`releaseEngine` benchmark and sets `isHighPerformanceMode`. Then `initializeEngine` does init AGAIN — doubling cold-start cost. Critically, `isHighPerformanceMode` is **never read** anywhere, and `detectBestProviders()` unconditionally returns `arrayOf("xnnpack")` regardless of the benchmark. So the benchmark is pure wasted startup work.
>
> Either (a) remove `shouldEnterHighPerformanceMode`, the `isHighPerformanceMode` field, and the call in `start()` entirely (recommended, since the result is unused); or (b) if the perf-mode behavior is actually wanted, wire `isHighPerformanceMode` into `detectBestProviders()` so it changes the provider list, and avoid the double-init by reusing the benchmark's engine instance. Pick (a) unless there's a clear product reason for (b). Confirm with a code comment which was chosen and why.
>
> Acceptance: no benchmark-then-discard double-initialization on startup; `start()` initializes the engine once; compiles.

---

### FIX-11 — Extract duplicated bitmap/image utilities 🟡
**Files:** `app/src/main/java/com/krossreg/frostbooksplayer/core/ExoAudioPlayer.kt`, `core/Media3PlayerService.kt`, `core/AudioBookPlayer.kt`, `MainActivity.kt`

> `isValidImageData(ByteArray?)` is duplicated verbatim in `ExoAudioPlayer` and `Media3PlayerService`. `calculateInSampleSize(...)` is duplicated in `AudioBookPlayer` and `MainActivity`. Bitmap decode-with-sampling logic is repeated.
>
> Create `app/src/main/java/com/krossreg/frostbooksplayer/utils/ImageUtils.kt` with: `fun isValidImageData(data: ByteArray?): Boolean`, `fun calculateInSampleSize(options, reqW, reqH): Int`, and a `fun decodeSampledBitmapFromFile(path, reqW, reqH): Bitmap?`. Replace the duplicated copies with calls to these. Keep behavior identical. Don't change threading (callers already do their own dispatching).
>
> Acceptance: single source of truth for these helpers; all four files use it; compiles; no behavior change.

---

### FIX-12 — Make `fetchPocketTtsAssets` cross-platform 🟡
**File:** `pocket_tts_engine/build.gradle.kts`

> The `fetchPocketTtsAssets` task is hardcoded to PowerShell: `commandLine("powershell", "-ExecutionPolicy", "Bypass", "-File", "fetch_assets.ps1")`. This breaks asset fetching on macOS/Linux (the repo is being developed on macOS). 
>
> Make it OS-aware: detect the OS (`org.gradle.internal.os.OperatingSystem.current()` or check `System.getProperty("os.name")`) and run PowerShell on Windows, otherwise run an equivalent shell script (`fetch_assets.sh`) via `bash`. If `fetch_assets.sh` doesn't exist, create it as a faithful POSIX translation of `fetch_assets.ps1` (read that file first to mirror its download/extract logic). Prefer rewriting the whole thing as a pure-Gradle/Kotlin download+unzip task if the script is simple enough (use `uri(...).toURL()` + `copy { from(zipTree(...)) }`), which avoids needing any shell at all.
>
> Acceptance: `./gradlew :pocket_tts_engine:fetchPocketTtsAssets` works on macOS/Linux and Windows; fetches the same assets the PowerShell script did.

---

### FIX-13 — Remove leftover refactor scaffolding & stale comments 🟢
**Files:** `core/LibraryBuilderSAF.kt`, `core/ExoAudioPlayer.kt`, `pocket_tts_engine/build.gradle.kts`

> Several places have leftover editing instructions / uncertainty comments that don't belong in committed source:
> - `LibraryBuilderSAF.kt` ~line 191: a block comment "DROP-IN REPLACEMENTS for LibraryBuilderSAF … Delete isLikelyPartFile() … Paste everything below in their place." — remove it.
> - `ExoAudioPlayer.kt`: comments like `// REMOVED loadNextAndPlay() call` and `// ... builder stuff ...` and `// Notice: NO CLIPPING CONFIGURATION!` — keep the genuinely-explanatory one about no clipping (it's intentional design per CLAUDE.md) but reword as a real explanation; remove the "REMOVED"/placeholder ones.
> - `pocket_tts_engine/build.gradle.kts` line ~107: `// ← did this one get changed too?` — resolve or remove.
>
> Only delete comments, not code. Don't change behavior. Read each comment in context before removing to be sure it isn't load-bearing documentation.
>
> Acceptance: no "paste below / drop-in / did this get changed" scaffolding comments remain; intentional design notes are preserved/clarified; compiles.

---

### FIX-14 — Remove contradictory `requestLegacyExternalStorage` 🟢
**File:** `app/src/main/AndroidManifest.xml`

> The manifest sets `android:requestLegacyExternalStorage="true"`, but the app is SAF-only (per CLAUDE.md — no `READ_EXTERNAL_STORAGE`, persisted URI permissions only). The legacy flag is a no-op on API 30+ and contradicts the storage model. Remove the attribute. Verify the app still scans and plays a library via SAF afterward (it should — nothing reads legacy storage).
>
> Acceptance: attribute removed; SAF library selection + scan + playback still work.

---

## 15. Architectural Implementation Plan

> **Audience:** a long-running agent making structural changes across multiple sessions. Do the phases **in order** — each builds on the previous. Commit at the end of each phase (on a feature branch, not `master`) so progress is checkpointed and reviewable. After each phase, run `./gradlew assembleDebug` and a manual smoke (launch → library loads → play a book → open reader → TTS plays) before proceeding.
>
> **Goal:** Make the playback/persistence/TTS layers injectable and the business logic extractable, so the testing strategy in §12 becomes achievable, and reduce the global-mutable-state blast radius. Do NOT change user-facing behavior in this plan — it is a refactor.

### Project knowledge the agent needs
- **Package:** `com.krossreg.frostbooksplayer` (`:app`); TTS engine is module `:pocket_tts_engine`, package `com.example.pocket_tts_engine`.
- **Stack:** Kotlin 2.2.10, AGP 9.1.1, Java 21, compileSdk 36, minSdk 26. `:app` uses Groovy `build.gradle`; engine uses `build.gradle.kts`. Room 2.8.4 via **kapt**. MVVM with AndroidX `ViewModel` + `LiveData` (+ some Flow). Navigation component (single Activity, `nav_host_fragment`, bottom nav).
- **Current global singletons (the targets):**
  - `PlayerInstance` (object) — holds `AudioBookPlayer?`, `TtsPlayer?`, `MediaCastServer?`, and an app `Context`. Initialized in `MainActivity.onCreate` and lazily re-initialized inside `Media3PlayerService` (3 copy-pasted blocks).
  - `PocketTtsManager` — `getInstance(context)` double-checked singleton in the engine module; loads native libs in `companion init`.
  - `AudioDatabase` — standard Room double-checked singleton.
  - `AudioRepository` — NOT a singleton; constructed ad-hoc ~4× in `MainActivity` and again in the service / activity result.
- **Key data flow:** SAF tree URI → `LibraryBuilderSAF` (scans in an `init{}` block on a fire-and-forget `CoroutineScope(Dispatchers.IO)`) → Room. UI observes `AudioRepository` LiveData. Playback: `AudioBookPlayer` → `MixingAudioPlayer` interface (`ExoAudioPlayer` on a dedicated `HandlerThread`, or `CastMixingAudioPlayer`). `Media3PlayerService` runs two `MediaSession`s (audiobook + TTS) and routes the notification.
- **Constraints from CLAUDE.md:** `PlayerInstance.initialize()` must run in `MainActivity.onCreate()`; `Media3Service` must call `addSession()` in `onCreate()`; SAF-only storage; M4B chapters tracked via `startTimeMs`/`durationInSecs`. Preserve all of these.

---

### Phase 0 — Safety net & tooling (prereq)
**Why first:** you're about to move code; you need the build green and a way to verify.
1. Create branch `refactor/architecture`.
2. Add JVM test deps to `:app` (`testImplementation`): `org.jetbrains.kotlinx:kotlinx-coroutines-test`, `io.mockk:mockk`, `androidx.arch.core:core-testing`, `app.cash.turbine:turbine`, `org.robolectric:robolectric`, Room `androidx.room:room-testing`. (These enable later phases; adding them now costs nothing.)
3. Ensure `buildFeatures { buildConfig true }` in `app/build.gradle` (needed for FIX-09 and DI conditionals).
4. Confirm `./gradlew assembleDebug` and `./gradlew test` run.

### Phase 1 — Introduce a `DispatcherProvider`
**Why:** Decouples coroutine code from hard-coded `Dispatchers.IO/Main/Default`, a prerequisite for deterministic tests and a small, low-risk first move.
1. Create `core/concurrency/DispatcherProvider.kt`:
   ```kotlin
   interface DispatcherProvider { val main: CoroutineDispatcher; val io: CoroutineDispatcher; val default: CoroutineDispatcher }
   class DefaultDispatcherProvider : DispatcherProvider { override val main = Dispatchers.Main; override val io = Dispatchers.IO; override val default = Dispatchers.Default }
   ```
2. Do NOT yet rewrite every call site. Just create it; it'll be injected in Phase 2+. (Optional: convert `AudioBookPlayer`'s `ioScope` to accept an injected dispatcher.)

### Phase 2 — Add Hilt and an app-scoped graph
**Why:** This is the keystone fix. It removes the repeated `AudioRepository` construction, the 3× service re-init, and makes everything testable. Do it carefully and incrementally.
1. Add Hilt: classpath `com.google.dagger:hilt-android-gradle-plugin`, `apply plugin: 'dagger.hilt.android.plugin'`, `implementation 'com.google.dagger:hilt-android:<ver>'`, `kapt 'com.google.dagger:hilt-compiler:<ver>'`. (Match a version compatible with AGP 9 / Kotlin 2.2; verify it builds before proceeding.)
2. Create `KrossBooksApplication : Application()` annotated `@HiltAndroidApp`; register it in the manifest `android:name`. Move the one-time init currently in `MainActivity.onCreate` (TTS `start`, last-book restore, duplicate cleanup, library load) OUT of the Activity in a later phase — for now just create the Application class.
3. Create `di/AppModule.kt` (`@Module @InstallIn(SingletonComponent::class)`) providing: `AudioDatabase` (from existing `getDatabase`), each DAO (`db.getXxxDao()`), `AudioRepository` (single `@Singleton`), `DispatcherProvider`.
4. Annotate `MainActivity` with `@AndroidEntryPoint`; replace its ad-hoc `AudioRepository(...)` / `AudioDatabase.getDatabase(...)` constructions with an `@Inject lateinit var repository: AudioRepository` (and DB if needed). Remove the 4 duplicate repository instantiations.
5. Convert existing ViewModels to `@HiltViewModel` with `@Inject constructor(...)` and delete their manual `ViewModelFactory` classes (e.g. `EbookReaderViewModelFactory`) where Hilt can supply deps. Update Fragments to `@AndroidEntryPoint` + `by viewModels()`.
6. **Players:** Provide `AudioBookPlayer` and `TtsPlayer` as `@Singleton` from a Hilt module. Keep `PlayerInstance` as a thin shim **temporarily** (have it delegate to the Hilt-provided instances) so `Media3PlayerService` and other callers don't all change at once. The service can use `@AndroidEntryPoint` + `@Inject` to get the players and the DB, deleting its 3 copy-pasted re-init blocks (`ensureInitialized` becomes "just inject").
7. Once all call sites are migrated, delete `PlayerInstance` (or reduce it to nothing). Verify `MainActivity.onCreate` still initializes the player eagerly if required for the mini-player (Hilt `@Singleton` is lazy — if eager init matters for the CLAUDE.md constraint, inject and touch it in `onCreate`).
8. Smoke test thoroughly: notification, mini-player, TTS, cast all still wire up.

### Phase 3 — Extract pure logic into testable units
**Why:** These are the highest-ROI test targets (§12 Stage 1) and they currently can't be tested because they're private methods buried in Android-coupled classes. Pure extraction, no behavior change.
1. **TTS text processing:** Move `preprocessText`, `stripUnspokenCharacters`, `chunkText`, and their regex/lookup tables out of `PocketTtsManager` into a stateless `object TtsTextProcessor` (engine module, no Android deps). `PocketTtsManager` calls into it. This makes the contraction logic unit-testable without the engine.
2. **M4B classification:** `M4bClassifier` is mostly static scoring already — ensure its scoring entry points are callable with plain inputs (filename, duration, tag counts) separate from the `Context`/URI I/O, so the scoring can be tested with synthetic data. Split "read metadata" (I/O) from "score" (pure).
3. **Chapter math:** Extract `calculateTotalElapsed`, `calculateTotalDuration`, the seek-to-global→(track,offset) mapping, and end-of-chapter detection from `AudioBookPlayer` into a pure `object/class ChapterMath` operating on a list of chapter durations/offsets. `AudioBookPlayer` delegates.
4. **Folder classification:** Separate `classifyFolder`/`looksLikeSeries` decision logic (pure, given names + metadata) from the SAF traversal in `LibraryBuilderSAF`.
5. After each extraction, add the corresponding §12 Stage-1 unit test immediately (this is the payoff and confirms no behavior changed).

### Phase 4 — Decompose `AudioBookPlayer`
**Why:** It's a 649-line god-class with ~6 responsibilities; hard to test and to change safely. Now that DI exists, split it.
1. Extract `AudioFocusManager` (wraps `AudioManager`/`AudioFocusRequest`/the duck logic). Inject into `AudioBookPlayer`.
2. Extract `SleepTimer` (the `mSleepTimerJob` + end-of-chapter flag). Inject.
3. Extract `ProgressStore` — owns `persistProgress`/`persistBookIndex`/`markPreviousChaptersComplete` AND the **debounce** from FIX-07 (if FIX-07 not already done, do it here). Inject DAOs via Hilt.
4. Extract `ArtworkLoader` — the `activeBook` artwork decode + the shared `ImageUtils` from FIX-11. Inject.
5. `AudioBookPlayer` becomes an orchestrator delegating to these. Keep its public API stable so the service/UI don't change. Add `@Singleton` provision via Hilt.
6. Make `mPlayer` reference swaps (`switchToCastPlayer`/`switchToDefaultPlayer`) safe — confine them to a single thread (the player `HandlerThread`) or guard with synchronization, since getters read it from the looper.

### Phase 5 — Replace fragile `HomeViewModel` fan-in with Flow
**Why:** The `audioDataStale`/`collectionsStale` boolean + `MediatorLiveData` machinery is order-dependent and brittle; it's also a prime §12 Stage-2 test target.
1. Convert the repository's relevant LiveData to `Flow` (Room supports `Flow` return types directly in DAOs — add `Flow` query variants).
2. In `HomeViewModel`, build `homeSections` with `combine(audioBooksFlow, ebooksFlow, collectionsFlow) { ... }` mapped on `dispatchers.default`, exposed as `StateFlow`/`asLiveData()`. This eliminates the staleness flags and the "which fires first" reliance.
3. Move the per-book `transform()` work off the main thread (into the `combine` on `default`).
4. Add the §12 Stage-2 test for `homeSections` with a fake repository.

### Phase 6 — Tame `MainActivity` startup
**Why:** Overlapping `lifecycleScope.launch` blocks race on the DB; restoration logic belongs in a ViewModel.
1. Create a `MainViewModel` (`@HiltViewModel`) that owns: last-book restoration, duplicate cleanup, and library-load triggering — sequenced (not racing) via a single coroutine with explicit ordering.
2. `MainActivity` observes `MainViewModel` for mini-player state and restoration results; keeps only view wiring (find views/ViewBinding, nav, click handlers).
3. Move `LibraryBuilderSAF` off the side-effecting `init{}` pattern: give it an explicit `suspend fun scan(): ScanResult` (no work in the constructor), inject its `AudioRepository`, accept an injected scope/dispatcher, and have `MainViewModel` call it. This makes scanning cancellable, observable (progress), and testable.

### Phase 7 — ViewBinding & large-file splits (incremental, lower priority)
**Why:** Reduces `findViewById` fragility and shrinks the 600–1100-line Fragments. Do opportunistically; not blocking for tests.
1. Enable `buildFeatures { viewBinding true }`. Migrate Fragments/Activity to generated bindings file-by-file.
2. Split the largest Fragments (`EbookReaderFragment` 1098, `PlayerFragment` 745, `SettingsFragment` 694, `AudioRecyclerAdapter` 842) by pushing business logic into their ViewModels / use-cases. One file per PR to keep reviews sane.

### Definition of done for Part B architecture
- No `AudioRepository`/DB constructed with `new` outside the Hilt graph.
- `PlayerInstance` global is gone (or an empty shim).
- TTS text processing, chapter math, and M4B/folder classification exist as Android-free, unit-tested functions.
- `AudioBookPlayer` is an orchestrator under ~300 lines delegating to focus/sleep/progress/artwork collaborators.
- `HomeViewModel` has no staleness boolean flags; built on `combine`.
- `MainActivity` startup is sequenced through a `MainViewModel`; `LibraryBuilderSAF` no longer scans from its constructor.
- App behavior is unchanged for the user; `./gradlew assembleDebug test` is green; manual smoke passes.
- **Then** proceed to build out the §12 testing strategy on the now-testable surface.

