
## Architectural Implementation Plan

> **Audience:** a long-running agent making structural changes across multiple sessions. Do the phases **in order** — each builds on the previous. Commit at the end of each phase (on a feature branch, not `master`) so progress is checkpointed and reviewable. After each phase, run `./gradlew assembleDebug`.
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

