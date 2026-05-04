# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

KrossBooks (package `com.krossreg.frostbooksplayer`, app name "FrostBooks") is an Android audiobook player with an on-device TTS engine. It consists of two Gradle modules:

- **`:app`** — the Android application
- **`:pocket_tts_engine`** — an Android library wrapping a C++ ONNX-based TTS engine via JNI

## Build Commands

```bash
# Build debug APK
./gradlew assembleDebug

# Install on connected device
./gradlew installDebug

# Run unit tests
./gradlew test

# Run instrumented tests
./gradlew connectedAndroidTest

# Clean build
./gradlew clean

# Extract ONNX Runtime native libs (required before first build of pocket_tts_engine)
./gradlew :pocket_tts_engine:extractOrt

# Fetch TTS model/voice assets
./gradlew :pocket_tts_engine:fetchPocketTtsAssets
```

Build tools: Android Gradle Plugin 9.1.1, Kotlin 2.2.10, compileSdk 36, minSdk 26, Java 21.

## Architecture

### App Module (`app/`)

**Entry point:** `MainActivity` initializes the Room database, `PlayerInstance` singleton, and `PocketTtsManager`. It hosts a `BottomNavigationView` with four top-level destinations: Home, Bookshelf, Bookmarks, Settings, plus a Player and EbookReader destination.

**Playback stack (layered):**

```
AudioBookPlayer          ← high-level audiobook logic (chapters, seek, sleep timer, audio focus)
    └── MixingAudioPlayer (interface)
            └── ExoAudioPlayer   ← wraps a single Media3 ExoPlayer instance
```

- `PlayerInstance` — app-wide singleton that owns the `AudioBookPlayer` and starts `Media3PlayerService` when playback begins.
- `Media3PlayerService extends MediaSessionService` — foreground service providing lock-screen/notification controls. It wires ExoPlayer into a `MediaSession` with custom prev/next chapter buttons (`CMD_PREV_CHAPTER`, `CMD_NEXT_CHAPTER`). Must always call `startForeground` — see the `onUpdateNotification` override that forces `startInForeground = true`.
- `ExoAudioPlayer` — queues `AudioFile` objects, uses `MediaItem.ClippingConfiguration` to play chapters embedded in a single file (e.g., .m4b with internal chapters), and applies a pending-seek pattern for seeks requested before the player reaches `STATE_READY`.

**Library scanning:** `LibraryBuilderSAF` scans a user-selected SAF tree URI. It classifies each folder as `BOOK`, `COLLECTION`, or `EMPTY` using `M4bClassifier` (for .m4b files) and heuristics (duration, part-name patterns, album-tag diversity). Books are inserted into Room; chapters inside a single audio file are split into individual `AudioBookFileEntity` rows using `startTimeMs` offsets.

**Database (Room):** `AudioDatabase` (version 4, `fallbackToDestructiveMigration`) contains:
- `AudioBookEntity` / `AudiobookDao`
- `AudioBookFileEntity` / `AudioFileDao`
- `BookmarkEntity` / `BookmarkDao`
- `CollectionEntity` / `CollectionDao`
- `EbookEntity` / `EbookDao`

**E-book support:** `EpubParser` + `EbookScanner` for .epub files; `EbookReaderFragment` + `EbookReaderViewModel` drive reading. `PocketTtsManager` can narrate e-book text.

**UI pattern:** MVVM — each Fragment has a corresponding ViewModel. Shared preferences key is `R.string.preferences_open_books`. The mini-player in `MainActivity` is global across all fragments except Player and EbookReader.

### pocket_tts_engine Module

A C++/JNI library that runs a Kokoro-style TTS model (ONNX) on-device.

- **JNI bridge:** `pocket_tts_bridge.cpp` (CMake target). ONNX Runtime 1.25.0 is extracted from its AAR via the `extractOrt` Gradle task into `src/main/cpp/ort/`.
- **Kotlin API:** `PocketTtsManager` (singleton). Call `start(voiceName, quality)` to initialize; `narrate(text)` to speak; `stop()` to cancel.
- **Models:** stored in `assets/pocket_tts/models/` and copied to internal storage on first run. `quality = "medium"` uses int8 models; `quality = "high"` uses fp32 models.
- **Voices:** `.safetensors` files in `assets/pocket_tts/voices/`. New voices can be cloned from a `.wav` via `cloneVoice()`.
- **Execution providers:** XNNPACK by default; QNN (Snapdragon NPU) is wired but currently set to XNNPACK-only (`detectBestProviders()`). High-performance mode falls back to plain CPU when RTF ≥ 1.0 at startup.
- **Concurrency:** synthesis runs on `Dispatchers.Default`; playback on a pinned single-thread executor (prevents AudioTrack starvation); sentence tracking on a separate executor.

## Key Constraints

- `MediaItem` for a chapter inside an .m4b uses a `ClippingConfiguration` with `startPositionMs` and `endPositionMs`. The `mediaId` is `"${file.path}_${file.startTimeMs}"` to make ExoPlayer treat each chapter as a distinct item.
- `Media3PlayerService` must call `addSession()` in `onCreate()` to trigger Media3's notification machinery; without it the foreground service times out after 5 s.
- `AudioDatabase` uses `fallbackToDestructiveMigration` — schema changes wipe the database on upgrade.
- The app uses SAF (Storage Access Framework) for file access; no `READ_EXTERNAL_STORAGE` permission is requested. The selected tree URI and persisted permission must both exist before `LibraryBuilderSAF` is called.
- `PlayerInstance` is initialized in `MainActivity.onCreate()` before any fragment is shown; accessing `PlayerInstance.getInstance()` before that throws.
