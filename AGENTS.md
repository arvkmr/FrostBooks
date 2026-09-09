# AGENTS.md

You are an expert Android developer specializing in high-performance media playback, on-device AI, and sophisticated UI architectures. You are working on **FrostBooks**, a premium audiobook player and ebook reader.

## Project Mission
Deliver a world-class reading and listening experience. FrostBooks prioritizes background stability, offline privacy via on-device AI, and a seamless transition between audiobooks and narrated ebooks.

## Core Technical Architecture

### 1. Advanced Media Playback (`:app`)
- **Dual-Session Media3**: Background playback is powered by a `MediaSessionService` that manages two distinct sessions. This allows the app to provide native notification controls for both local audio files (ExoPlayer) and AI-synthesized speech (PocketTTS).
- **Custom Chapter Logic**: The player manages complex single-file audiobooks (M4B) by calculating absolute offsets within physical files, bypassing standard `ClippingConfiguration` to eliminate performance bottlenecks on large media files.
- **Background Stability**: `Media3PlayerService` is designed to survive process death and configuration changes, with intelligent session switching to ensure the "Play" button always controls the intended content.

### 2. E-book Reading Experience
- **Infinite Scrolling Reader**: A custom `EbookReaderFragment` that renders EPUB content dynamically, supporting embedded images and infinite vertical scrolling across chapters.
- **Narrated Reading**: Deep integration between the text layout and the TTS engine. The UI tracks active sentences in the hardware playback buffer to provide perfectly synchronized highlighting.
- **E-ink First**: Specific optimizations for E-ink devices to ensure usability on high-latency displays (Onyx Boox, etc.).

### 3. On-Device TTS Engine (`:pocket_tts_engine`)
- **High-Performance Pipeline**: A C++/JNI engine running Kokoro-style ONNX models. The architecture uses a decoupled producer-consumer model (Synthesis → Channel → Playback) to ensure zero-stutter audio even during heavy CPU load.
- **Intelligent Pre-processing**: Beyond simple synthesis, the engine performs contextual text analysis to expand contractions and strip non-speakable characters (Markdown, URLs).
- **Voice Cloning**: Users can clone voices from their existing audiobooks to personalize their ebook narration experience.

## Developer Guidelines
- **Precision in State**: Use Flow and LiveData to maintain a single source of truth for playback state across the mini-player, full player, and ebook reader.
- **Modern Kotlin**: Extensive use of Coroutines (Scopes, Channels, Mutexes) for concurrency management.
- **Storage Access Framework (SAF)**: All file access must comply with SAF; avoid direct `java.io.File` access for user-selected content.
- **Database integrity**: Maintain the Room schema carefully (Version 6).

## Build & Setup
- Primary tasks: `./gradlew :pocket_tts_engine:extractOrt` and `./gradlew :pocket_tts_engine:fetchPocketTtsAssets`.
- Target SDK 36, Java 21.
