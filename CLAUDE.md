# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

FrostBooks (package `com.krossreg.frostbooksplayer`) is a sophisticated Android audiobook player and ebook reader with a custom on-device TTS engine.

- **`:app`** — The Android application (Kotlin, MVVM).
- **`:pocket_tts_engine`** — JNI library wrapping a C++ Kokoro-style ONNX TTS engine.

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

**Environment:** AGP 9.1.1, Kotlin 2.2.10, Java 21, compileSdk 36, minSdk 26.

## Architecture & Logic

### Playback & Service (`:app`)

- **Dual MediaSessions**: `Media3PlayerService` manages two `MediaSession` instances: one for the `ExoPlayer`-based audiobook player and one for the `TtsPlayer`-based ebook narrator. It intelligently switches between them based on which is active or was last playing.
- **AudioBookPlayer**: High-level manager for chapters, bookmarks, and sleep timers (fixed or end-of-chapter).
- **ExoAudioPlayer**: Wraps `ExoPlayer`. Unlike standard implementations, it **does not use ClippingConfiguration**. Instead, it manages logical chapters and physical files manually, using `seekTo` with absolute offsets (`startTimeMs`) to ensure smooth playback of large M4B/MP3 files without stalls.
- **TtsPlayer**: Implements `SimpleBasePlayer` (Media3) to wrap `PocketTtsManager` for ebook narration, providing lock-screen and notification controls for AI speech.

### E-book Reader

- **EbookReaderFragment**: Features infinite scroll (loads/renders chapters dynamically) and a deep integration with the TTS engine.
- **Seamless Voice Switching**: Allows hot-swapping TTS voices during active narration by flushing the synthesis queue while preserving the hardware playback buffer, then re-enqueuing future sentences with the new voice.
- **E-ink Optimization**: Detects E-ink devices (Boox, Onyx, etc.) to use discrete `scrollTo` instead of animations for high-latency displays.

### Library & Scanner

- **LibraryBuilderSAF**: Exclusive use of Storage Access Framework (SAF). Recursively scans trees to create hierarchical `Collection` and `AudioBook` entries.
- **M4bClassifier**: Weighted scoring system (filename patterns, duration, disc/track tags, chapter count) to distinguish between standalone books and multi-file parts.
- **Chapter Extraction**: Extracts internal metadata from M4B/MP4 files using both `MetadataRetriever` and a manual fallback that parses the `tx3g` text track.

### TTS Engine (`:pocket_tts_engine`)

- **Pipeline**: Decoupled synthesis (Dispatchers.Default), playback (pinned single-thread), and tracking (dedicated thread).
- **Flow Control**: Uses a `Channel` with `trySendBlocking` for backpressure between the C++ synthesizer and the `AudioTrack` consumer.
- **Sentence Tracking**: Synchronizes UI highlights with hardware playback by monitoring `audioTrack.playbackHeadPosition`.
- **Text Processing**: Sophisticated `preprocessText` that handles URL/Markdown stripping and contextual expansion of ambiguous contractions (e.g., `'d` → `would`/`had`).

## Key Constraints

- **Database**: Room `AudioDatabase` (version 5). Uses `fallbackToDestructiveMigration(false)`.
- **SAF**: No `READ_EXTERNAL_STORAGE`. Persisted URI permissions are mandatory.
- **Player Initialization**: `PlayerInstance.initialize()` must be called in `MainActivity.onCreate()`.
- **Media3 Service**: `addSession()` is required in `onCreate()` for the notification to appear.
- **M4B Chapters**: Tracked via `startTimeMs` and `durationInSecs` in `AudioBookFileEntity`.
