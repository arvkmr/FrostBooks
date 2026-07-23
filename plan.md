# NeuTTS-2E Android Developer Preview

## Summary

Add NeuTTS-2E as an isolated, CPU-only developer preview accessible from Debug Settings. PocketTTS remains the only production narration engine; reader, Media3, Cast, voice cloning, and normal user settings remain unchanged.

Correct pipeline:

`English text + fixed speaker reference + manual emotion → llama.cpp GGUF → <|speech_N|> codec indices → NeuCodec INT8 ONNX → streaming 24 kHz PCM`

This replaces several incorrect assumptions in the earlier architecture:

- No emotion-classifier LLM in v1; use neutral plus the seven manual emotion choices.
- NeuTTS-2E supports four fixed speakers—Emily, Paul, Sophie, and Steven—not arbitrary speaker vectors or voice cloning.
- Generated llama token IDs are not NeuCodec indices. Decode each vocabulary piece as `<|speech_N|>` and extract `N`.
- The official NeuCodec INT8 decoder is about 312 MB, not 20 MB. Together with the 301 MB GGUF, permanent downloads total 612,986,022 bytes.
- Reproduce the official prompt construction and streaming window from the [pinned NeuTTS source](https://github.com/neuphonic/neutts/blob/ac69851f28fc63a487917e7c2e27f0d75c759cba/neutts/neutts.py).

## Implementation Changes

### Engine module and native runtime

- Create `:neutts_engine` and add it to the app using `debugImplementation`, ensuring release APK/AAB files contain neither NeuTTS JNI libraries nor preview code.
- Build one arm64 `libneutts_engine.so` for min SDK 26:
  - Pin llama.cpp to commit `1425386fd996511e1f3295e7366c38289a92a271`.
  - Disable server, examples, tests, OpenMP, llamafile, GPU, Vulkan, and NNAPI paths.
  - Use runtime ARM CPU-feature selection following the [llama.cpp Android guidance](https://github.com/ggml-org/llama.cpp/blob/master/docs/android.md).
  - Reuse ONNX Runtime Android `1.25.0` and CPU execution only.
- Configure llama.cpp with context 2048, batch/ubatch 512, memory mapping enabled, memory locking disabled, and selectable 1/2/4 generation threads with four as the preview default.
- Normalize input and reference transcripts with NFKC and straight-quote conversion. Construct prompts exactly as upstream:
  - Neutral: reference transcript, one space, then input text.
  - Emotion: reference transcript, `<|EMOTION|>`, then input text.
  - Wrap with `<|TEXT_PROMPT_START|>`, `<|TEXT_PROMPT_END|>`, and `<|SPEECH_GENERATION_START|>`, followed by the selected speaker’s reference speech tokens.
- Stop on `<|SPEECH_GENERATION_END|>`. Reject malformed/non-speech output rather than forwarding raw llama IDs.
- Port upstream streaming constants exactly: 480-sample hop, 25 new frames, five lookahead, 50 lookback, one overlap frame, 12,000-sample stride, and linear overlap-add. Clamp ONNX float output to PCM16 little-endian without resampling.
- Make cancellation cooperative between generated tokens and codec windows. `unload()` must release llama context/model and ONNX sessions while leaving the Kotlin manager restartable.

### Fixed speaker assets and downloads

- Convert the four upstream `.pt` reference-code files once on a development machine into checked-in little-endian int32 assets plus a manifest containing speaker, transcript, code count, source commit, and checksum. Android must not include Python or PyTorch.
- Download model weights into app-private `filesDir/neutts_2e/`; do not bundle them in the APK:
  - `neutts-2e-Q4_0.gguf`: 300,693,920 bytes, SHA-256 `ccc2a33941aa3787d232c608e9a60f6cd74a2d2af0e1e35afce0aedccef38b1d`, pinned revision `3e605c769425697fd30c5b520bf3f04421d3b080`.
  - `model.onnx`: 312,292,102 bytes, SHA-256 `3ddd9e56396e6029e0e948ac0255c89c803f981f23dcf4c154f50820bd74a6b3`, pinned revision `706f4bd5fcc39b039c333d5407f58b0075dcee07`.
- Implement a unique foreground WorkManager download using `NetworkType.CONNECTED`, HTTP Range resume, `.part` files, byte progress, exact size and SHA-256 verification, and atomic rename.
- Require the missing download size plus a 256 MiB storage reserve. Preserve partial files on cancellation; restart from zero if the server ignores or invalidates the range.
- Download UI must show the 613 MB size, English-only/fixed-speaker/early-alpha limitations, model and codec links, license link, and a one-time acknowledgement before downloading.
- Deletion cancels active work, unloads the engine, and then removes only the NeuTTS directory.

### Debug preview and interfaces

Expose these reusable module interfaces:

- `NeuTtsSpeaker`: `EMILY`, `PAUL`, `SOPHIE`, `STEVEN`.
- `NeuTtsEmotion`: `ANGRY`, `DISGUSTED`, `FEARFUL`, `HAPPY`, `NEUTRAL`, `SAD`, `SURPRISED`.
- `NeuTtsRequest(text, speaker, emotion, temperature=1f, topK=50, seed=null, threads=4)`.
- `NeuTtsManager` with `StateFlow<NeuTtsState>`, suspendable `load()`, `synthesize(request, sink)`, `unload()`, plus immediate `cancel()`.
- `NeuTtsPcmSink.onChunk(ByteArray): Boolean`, receiving mono 24 kHz PCM16.
- `NeuTtsResult` containing acoustic-token count, model-load time, first-audio latency, total synthesis time, audio duration, tokens/second, and real-time factor.
- Typed failures for missing/corrupt assets, insufficient storage, invalid context/input, busy state, load failure, out-of-memory, inference failure, and cancellation.

Add a Debug Settings entry that opens a debug-only preview screen containing:

- Download, resume/cancel, verify, and delete controls.
- Asset, engine, synthesis, and error state.
- Speaker and emotion selectors, defaulting to Emily/neutral.
- A text field capped at 500 characters, with actual context-capacity validation before generation.
- Temperature range 0.1–2.0, top-K range 1–100, optional seed, and 1/2/4 thread selection.
- Load, synthesize/play, stop, and unload controls.
- A separate 24 kHz streaming `AudioTrack` consumer with a bounded four-chunk queue.
- Runtime metrics and a benchmark action.

The benchmark uses Emily/neutral, temperature 1.0, top-K 50, seed 42, three fixed short/medium/long texts, one warm-up pass, and five measured passes for both two- and four-thread profiles. Export CSV under `externalFilesDir/benchmarks/neutts/`, matching the existing PocketTTS metric conventions and adding model-load time, token rate, Java/native/PSS memory, energy/current when available, and temperature delta. No real-time-factor threshold gates this preview.

## Test and Acceptance Plan

- Unit-test text normalization, neutral/emotional prompt construction, reference-code loading, speech-piece parsing, context validation, PCM conversion, overlap-add boundaries, state transitions, and error mapping.
- Test downloader behavior for clean download, cancellation/resume, ignored Range requests, truncated files, checksum mismatch, insufficient storage, duplicate requests, and delete-during-download.
- Add JNI/instrumentation tests that skip clearly when model assets are absent and otherwise verify non-empty finite 24 kHz output, valid speech-index ranges, deterministic repeated generation with seed 42, cancellation, and five load/unload cycles.
- Manually synthesize one phrase for every speaker/emotion combination and confirm the preview remains responsive through rotation, background/foreground transitions, stopping, and retrying after errors.
- Run the fixed benchmark on at least one physical arm64 Android device. Record results without imposing an RTF pass/fail target.
- Smoke-test existing PocketTTS reader narration and Cast before and after using the preview.
- Verify debug builds contain the NeuTTS engine, while release APK/AAB contents contain no `libneutts_engine.so`, model files, WorkManager worker, or preview activity.

Acceptance requires successful verified downloads, audible streaming output from all four speakers and seven emotion selections, clean cancellation/reload behavior without crashes or unbounded memory growth, benchmark CSV generation, and no PocketTTS regression.

## Assumptions and Deferred Work

- This milestone is feasibility-only. It does not add a production engine selector, reader highlighting, background Media3 playback, Cast synthesis, automatic emotion classification, voice cloning, multilingual support, Room changes, premium gating, or per-book preferences.
- When product integration is planned, engine selection will be global. That phase must introduce an engine-neutral narration/coordinator interface and make PocketTTS unloading restartable before touching reader or Media3 paths.
- Perth watermarking is intentionally omitted and is not a future release gate per the selected policy. Preview UI and documentation must identify output as unwatermarked and note the divergence from NeuPhonic’s default behavior.
- License compliance remains separate from watermark policy. Preserve upstream attribution and notices, and review the [NeuTTS Open License](https://huggingface.co/neuphonic/neutts-2e-q4-gguf/blob/main/LICENSE)—including its commercial-use revenue condition—before any normal user release. NeuCodec is Apache-2.0 and llama.cpp is MIT.
- Save this finalized plan verbatim as `/Users/arveenk/Documents/GitHub/KrossBooks/plan.md` as the first repository mutation when execution begins.
