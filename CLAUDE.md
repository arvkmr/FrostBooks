# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

FrostBooks (package `com.krossreg.frostbooksplayer`) is a sophisticated Android audiobook player and ebook reader with a custom on-device TTS engine.

- **`:app`** — The Android application (Kotlin, MVVM, Hilt DI).
- **`:pocket_tts_engine`** — JNI library wrapping a C++ Kokoro-style ONNX TTS engine.
- **`:sonos-controller`** — Vendored Sonos/SSDP control library (Java), built as a local module.

The codebase is mid-refactor (`refactor/architecture` branch). The thrust is to extract **pure, Android-free logic** (no `Context`/`Uri`/file I/O) into testable units, and to decompose god-objects into focused collaborators. Several `object`s — `ChapterMath`, `FolderClassifier`, `M4bClassifier` (its `score`/`ScoreInput` core), and `TtsTextProcessor` — are pure and unit-tested under `src/test/`.

## Build Commands

```bash
# Build & Install
./gradlew assembleDebug
./gradlew installDebug

# Testing
./gradlew test
./gradlew connectedAndroidTest

# TTS Engine Setup (required)
./gradlew :pocket_tts_engine:extractOrt           # Extracts ONNX Runtime native libs
./gradlew :pocket_tts_engine:fetchPocketTtsAssets  # Fetches models/voice assets (Windows/PowerShell)
```

**Environment:** AGP 9.2.1, Kotlin 2.2.10, Java 21, compileSdk 36, minSdk 26.
ABIs: `armeabi-v7a`, `arm64-v8a`, `x86_64` (32-bit x86 is not shipped).

## Architecture & Logic

### Dependency Injection (`di/AppModule.kt`)

- **Hilt** is the DI framework. `KrossBooksApplication` is annotated `@HiltAndroidApp`; activities use `@AndroidEntryPoint` and ViewModels use `@HiltViewModel` + `@Inject constructor`.
- **`AppModule`** (a `SingletonComponent` module) provides the Room database, DAOs, `AudioRepository`, the shared `SharedPreferences`, the `DispatcherProvider`, and the singleton `AudioBookPlayer`/`TtsPlayer`.
- **`AudioBookPlayer`/`TtsPlayer`** are still backed by the `PlayerInstance` singleton — `AppModule` lazily calls `PlayerInstance.initialize()` on first provision and returns the shared instance, so injected and globally-accessed instances are the same object.
- **`DispatcherProvider`** (`core/concurrency/`) abstracts `Main`/`IO`/`Default` dispatchers behind an interface (`DefaultDispatcherProvider` is the production impl) so coroutine code can be unit-tested with test dispatchers.

### Playback & Service (`:app`)

- **Dual MediaSessions**: `Media3PlayerService` manages two `MediaSession` instances: one for the `ExoPlayer`-based audiobook player and one for the `TtsPlayer`-based ebook narrator. It intelligently switches between them based on which is active or was last playing.
- **AudioBookPlayer**: High-level orchestrator for playback. It has been decomposed into focused collaborators (under `core/audio/`):
  - **`ProgressStore`** — throttled persistence of per-file elapsed time, book `currentIndex`, last-activity, and finished status to the DAOs.
  - **`SleepTimer`** — fixed-duration and end-of-chapter sleep timers.
  - **`AudioFocusManager`** — `AudioFocusRequest` handling, transient ducking, and resume-on-gain.
  - **`ArtworkLoader`** — off-main-thread decode of embedded/file album art.
  - **`ChapterMath`** (pure `object`) — total duration, book-global elapsed, and global-seek → `(trackIndex, offset)` mapping. `AudioBookPlayer` delegates all chapter arithmetic here.
- **ExoAudioPlayer**: Wraps `ExoPlayer`. Unlike standard implementations, it **does not use ClippingConfiguration**. Instead, it manages logical chapters and physical files manually, using `seekTo` with absolute offsets (`startTimeMs`) to ensure smooth playback of large M4B/MP3 files without stalls.
- **TtsPlayer**: Implements `SimpleBasePlayer` (Media3) to wrap `PocketTtsManager` for ebook narration, providing lock-screen and notification controls for AI speech.

### E-book Reader

- **EbookReaderFragment**: Features infinite scroll (loads/renders chapters dynamically) and a deep integration with the TTS engine.
- **Seamless Voice Switching**: Allows hot-swapping TTS voices during active narration by flushing the synthesis queue while preserving the hardware playback buffer, then re-enqueuing future sentences with the new voice.
- **E-ink Optimization**: Detects E-ink devices (Boox, Onyx, etc.) to use discrete `scrollTo` instead of animations for high-latency displays.

### UI & ViewModels

- **MainViewModel**: Owns the sequenced app startup (`performStartup`) in a single coroutine — de-dupe books, restore the last audiobook/ebook, then SAF-scan the library if empty — exposing a single `StartupState`. This replaced racing `launch` blocks formerly in `MainActivity`.
- **HomeViewModel**: Builds the home screen's sections via a `Flow` `combine` of the repository's books / ebooks / root-collections flows (mapped into `HomeSections`). This replaced the older `MediatorLiveData` fan-in with manual staleness flags.

### Library & Scanner

- **LibraryBuilderSAF**: Exclusive use of Storage Access Framework (SAF). Recursively scans trees to create hierarchical `Collection` and `AudioBook` entries. The classification decision logic is delegated to the pure `FolderClassifier`.
- **FolderClassifier** (pure `object`): Android-free logic that decides whether a folder is a single multi-file `BOOK`, a `COLLECTION` of independent books, or `EMPTY` — from plain inputs (file names, M4B votes, series/long-file heuristics). Includes `looksLikeSeries`.
- **M4bClassifier** (pure scoring core): Weighted scoring system (filename patterns, duration, disc/track tags, chapter count) to distinguish standalone books from multi-file parts. Score > `PART_THRESHOLD` ⇒ part. The scoring takes a pure `ScoreInput` data class (no Android deps) so it is unit-testable; a thin Android layer extracts metadata to build the input.
- **Chapter Extraction**: Extracts internal metadata from M4B/MP4 files using both `MetadataRetriever` and a manual fallback that parses the `tx3g` text track.

### TTS Engine (`:pocket_tts_engine`)

- **Pipeline**: Decoupled synthesis (Dispatchers.Default), playback (pinned single-thread), and tracking (dedicated thread).
- **Flow Control**: Uses a `Channel` with `trySendBlocking` for backpressure between the C++ synthesizer and the `AudioTrack` consumer.
- **Sentence Tracking**: Synchronizes UI highlights with hardware playback by monitoring `audioTrack.playbackHeadPosition`.
- **Text Processing**: Extracted into the pure, Android-free `TtsTextProcessor` object (URL/Markdown stripping, contraction expansion such as `'d` → `would`/`had`, and sentence chunking), unit-tested under `pocket_tts_engine/src/test/`.

## Key Constraints

- **Database**: Room `AudioDatabase` (**version 7**). Schema changes require an explicit migration and an exported schema. Entities include audiobooks/files, bookmarks, collections, ebooks, sync state, and activity events.
- **SAF**: No `READ_EXTERNAL_STORAGE`. Persisted URI permissions are mandatory.
- **Player Initialization**: The singleton `PlayerInstance` is initialized lazily by Hilt's `AppModule` on first provision of `AudioBookPlayer`/`TtsPlayer` (no longer requires a manual `initialize()` call in `MainActivity.onCreate()`).
- **Media3 Service**: `addSession()` is required in `onCreate()` for the notification to appear.
- **M4B Chapters**: Tracked via `startTimeMs` and `durationInSecs` in `AudioBookFileEntity`.

## Testing

- Pure-logic units are unit-tested with JUnit under `src/test/` (no Android instrumentation): `ChapterMathTest`, `FolderClassifierTest`, `M4bClassifierTest`, `EbookReaderViewModelTest` (app), and `TtsTextProcessorTest` (`:pocket_tts_engine`).
- Run with `./gradlew test`. When adding logic, prefer extracting it into a pure function/`object` (taking plain data, not `Context`/`Uri`) so it can be covered here rather than via `connectedAndroidTest`.
