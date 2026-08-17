# FrostBooks Qwen3-TTS engine

This Android library is the production runtime port of
`/Users/arveenk/Documents/text_to_speech_lm`. It contains no model weights and
does not download them. The globally selected engine is persisted as
`tts_engine`; Pocket-TTS remains the default.

The runtime accepts exactly the production manifest set. The default is now
the explicitly speed-first profile:

- an INT8 Talker graph on CPU with 3 threads. `auto` prefers
  `talker_int8.tflite`, while the verified FP32 graph remains installed as an
  automatic/manual fallback. The INT8 trace currently measures 0.927 codec
  correlation, 0.924 hidden correlation, and 79.17% top-1 agreement, so this
  choice intentionally favors throughput over parity. Talker KV-cache selection is
  controlled at build time with `-PqwenTalkerCache=auto|256|512`; `auto` first
  chooses `talker_int8.tflite` (then cache-named INT8 variants), followed by
  the verified FP32 256 graph, legacy INT4 compatibility names, and finally
  FP32 512. Explicit `256` or `512` deliberately selects the corresponding
  verified FP32 profile. The graph shape is checked at load time. These are
  Talker cache slots, not MTP cache slots;
- the one-call five-layer `mtp_frame_greedy_int4.tflite` on CPU with 2
  threads, producing all 15 residual codes inside one graph. Debug builds can
  switch at runtime between it, an 8.5%-faster skip-MLP-3 experiment, a
  17.8%-faster four-layer experiment that missed EOS in its first S24 test,
  and the slower verified 15/15 `mtp_int8.tflite` step graph. Release builds
  always ignore the debug preference and use the five-layer fused graph;
- per-row INT8 external MTP heads for the step fallback (15/15 head-only gate,
  minimum logit correlation 0.99953), replacing the 120 MiB FP32 table;
- a preprojected fp16 text embedding table. This removes the scalar Kotlin
  2048->2048->1024 projection from every input token and shrinks the host text
  tables from roughly 618 MiB to 297 MiB;
- golden `codec_decoder_fp32_<soc>_npu.tflite` in the default Snapdragon fast
  profile, or `codec_decoder_fp32_qualcomm_<soc>_npu.tflite` in the universal
  profile, or
  `codec_decoder_fp32_mediatek_<soc>_a15_npu.tflite` for an exact matching SoC,
  falling back to `codec_decoder_fp32.tflite` on CPU with 4 threads;
- the verified FP32 speaker encoder, host tables, and BPE vocabulary listed in
  `frostbooks-qwen-manifest.json`.

The codec worker persists for the engine lifetime and the speed profile uses
1 frame of left context by default (`-PqwenCodecContext=1..25`; use 25 for
the former seam-conservative setting). A `PerformanceHintManager` session
reports each acoustic-frame cycle against a 70 ms target on Android 12+.

The fused MTP is also authored for Qualcomm AOT. On QAIRT 2.44, the INT4 graph
offloads 6443/7042 operations but leaves all 570 INT4 fully-connected ops on
CPU in 585 partitions, so that artifact is correctly rejected rather than
packaged. FrostBooks uses the fused CPU graph until a fully offloaded companion
passes the compiler and device gates.

Install a locally assembled release after launching FrostBooks once:

```bash
cd /Users/arveenk/Documents/text_to_speech_lm/kotlin_cpu/android
./install_to_frostbooks.sh ../../conversion/out/release
```

## Debug MTP comparison

Debug APKs show **Settings > Read Aloud > Debug Qwen MTP profile**. The four
choices are the five-layer fused default, skip-MLP-3 experimental graph,
four-layer maximum-speed graph, and sequential verified INT8 fallback.
Selecting a profile stops and unloads Qwen; start narration again to load it.
Release APKs hide this control and always use the five-layer fused default.

For comparable runs, use the same text and voice, begin with a cool unplugged
phone, and generate at least three minutes per profile. Capture only the useful
diagnostics with:

```bash
adb logcat -c
adb logcat -v time QwenTtsBackend:I TtsNarrationManager:I '*:S' \
  | tee qwen-profile.log
```

Compare `rolling_rtf`, `thermal_before/after`, `mtp_ms`, `talker_ms`, and
`hit_frame_limit`. A usable profile must keep `hit_frame_limit=false` and end
every sentence naturally; an RTF win is not sufficient by itself. Do not use
Gradle's `connectedDebugAndroidTest` for these manual comparisons because its
install/uninstall lifecycle can remove the multi-gigabyte private model set.

The schema-2 release catalog can contain the full Qualcomm/MediaTek fleet. The
installer reads `ro.soc.model`, verifies sizes and SHA-256 values, transfers
only the universal files plus one exact companion, and writes a device-specific
installed manifest before atomically replacing `files/qwen_tts/models` through
`adb` and `run-as`. Schema-1 installs remain usable on CPU but are never used as
NPU bytecode.

The default `qualcomm_fast` runtime profile pins the measured-fast LiteRT 2.1.5
and QAIRT/QNN 2.44.0 stack. It is selected automatically for normal builds and
uses the matching 2.1.5 Qualcomm AOT codec. LiteRT 2.1.6 regresses the INT4 MTP
CPU graph from roughly 8 seconds to 19 seconds for 200 frames on the S24 Ultra,
so the newer runtime is not used for the default Snapdragon build.

Build the retained Qualcomm/MediaTek 2.1.6 stack explicitly with:

```bash
./gradlew -PqwenRuntimeProfile=universal :app:assembleDebug
```

To force the verified FP32 Talker with a 256-slot cache, use:

```bash
./gradlew -PqwenTalkerCache=256 :app:assembleDebug
```

An explicit 256/512 selection fails with a clear missing/mismatched-artifact
error, and selection is restricted to files listed in the installed manifest.
`auto` falls back to the canonical artifact and derives its actual Talker cache
from the graph. The 512 artifact is produced by the sibling
`text_to_speech_lm` conversion pipeline (`CACHE=512`); this repository does
not fabricate or package model weights.

The universal profile pins LiteRT 2.1.6 and QAIRT/QNN 2.47.0. Qualcomm dispatch
is taken from the matching LiteRT release bundle. MediaTek dispatch is
intentionally not downloaded from an unverified binary source: build it with
`conversion/build_mediatek_dispatch.sh`, then copy the resulting `.so` into
`src/main/jniLibs/arm64-v8a`. Put its provenance JSON in
`src/main/assets/qwen_tts` so it is verified during the build, packaged for
runtime diagnostics, and not treated as a JNI library. If the dispatch binary is absent or fails the device
compatibility check, MediaTek uses the explicit FP32 CPU fallback. MediaTek NPU
is deliberately disabled in the default 2.1.5 profile.
