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

### Native Code Predictor two-worker mode (native_i8_sdot)

The native INT8 dynamic-A8 SDOT backend partitions its matvec output rows
across the inference thread and one persistent worker thread (j2). The split
covers the fused QKV projections (q on the inference thread, k+v on the
worker), the attention-output projection and FFN down-projection (row
halves), the gate/up pair (one whole matrix per thread), and the head argmax
(row halves with the sequential smallest-index tie rule preserved). Each
region quantizes the activation once on the inference thread and shares the
int8 vector read-only; output rows are disjoint. Nothing about the W8
dynamic-A8 algorithm changes — every row is evaluated by the same
`MatVecA8Range` kernel the sequential path uses, so j2 is bit-identical to
j1 and to the scalar reference (verified per frame on the host gate corpus:
codes, residual stream, and hidden state memcmp-equal, 120/120 frames).

The worker is started once per engine load (one `std::thread` per synthesis
session, never inside the recurrent frame loop) and joined at unload. It
spins ~1.5 ms while idle so it stays hot across the intra-frame gaps between
matvec regions, and parks between frames; blocked join time is reported as
`native_cp_thread_sync_ms`. If the OS refuses the thread, the predictor
silently falls back to the sequential j1 path.

**j1/j2 A/B benchmark:** with the native profile selected, use **Settings >
Read Aloud > Debug Qwen native CP workers** (debug APKs only; release always
uses j2) to pick j1 or j2, then narrate the same text from a cool device and
compare the `QWEN_RTF` log lines:

```bash
adb logcat -c
adb logcat -v time QwenTtsBackend:I TtsNarrationManager:I '*:S'
```

Relevant fields: `native_cp_matvec_ms` (projection dot-product wall time —
the j2 success metric), `native_cp_total_ms`, `native_cp_thread_sync_ms`,
`mtp_ms_per_frame` (overall MTP per frame), `mtp_ms`, `native_cp_threads`
(confirms which mode ran), and `thermal_before`/`thermal_after`. j1 logs
`native_cp_thread_sync_ms=0` and `native_cp_threads=1`.

### Native INT4 Code Predictor (native_i4_sdot, experimental)

`native_i4_sdot` keeps the whole J2 architecture above — persistent worker,
region splits, dynamic activation quantization, profiler — and swaps the
weight storage to the packed OCTAV blockwise INT4 already used by the fused
graph: 4-bit two's-complement nibbles (low nibble = even column) plus fp16
per-row block-32 scales. Weights are the exact quantized values and scales
extracted from the known-good `mtp_frame_greedy_int4.tflite` by
`tools/pack_mtp_weights.py --q4-only` (embedding table 14, absent from the
graph, is quantized locally with the same scheme); the artifact installs as
`mtp_frame_native_i4_v1.bin` (76 MiB vs the W8 file's 135.5 MiB — per frame
the recurrent pass streams ~0.73 GB instead of ~1.29 GB).

The SDOT kernel (`MatVecQ4A8Range` in `mtp_kernels.cpp`) unpacks nibbles
directly into NEON registers — sign-extend with shl/sshr, vzip to restore
column order, SDOT into one int32 accumulator per 32-column block — and
never materializes an int8 shadow matrix. The int32 block dot is exact and
the fp32 accumulation follows the scalar reference's order, so the kernel is
bit-for-bit equal to `MatVecQ4A8Scalar` (host gate `--verify-scalar`:
codes + residual + hidden memcmp-equal, 120/120 frames, j1 and j2).

Greedy token agreement against a TFLite oracle is *expected* to be low for
every dynamic-A8 backend because the recursion follows its own trajectory:
measured on the 120-frame real corpus, `i4sdot` agrees with the INT4 graph
oracle on 27.7% of tokens, while the accepted `i8sdot` backend agrees with
its own INT8-graph oracle on 33.9% (and only 8.6% with the INT4 oracle).
Quality therefore tracks the W4+A8 trajectory itself and needs a listening
test on device — the host gate only certifies kernel-reference identity.

Host gate (Apple Silicon is compute-bound, so W4 is *slower* there —
23.7 vs 16.6 ms/frame j2; the W4 win is DRAM-traffic-bound and only
measurable on the phone):

```bash
cd qwen_tts_engine/tools/mtp_gate
clang++ -O3 -std=c++17 -I../../src/main/cpp/mtp mtp_gate_main.cpp \
  ../../src/main/cpp/mtp/mtp_weights.cpp ../../src/main/cpp/mtp/mtp_kernels.cpp \
  ../../src/main/cpp/mtp/mtp_predictor.cpp -o build/mtp_gate -pthread
./build/mtp_gate /tmp/mtp_native/mtp_frame_native_i4_v1.bin \
  /tmp/mtp_native/mtp_corpus_int4_real.bin --backend i4sdot --threads 2 \
  --verify-scalar --no-token-gate --timing
```

Device A/B against `native_i8_sdot`: push
`/tmp/mtp_native/mtp_frame_native_i4_v1.bin` (MD5 `3f081d59d0a462971edb17349d5b7c0c`)
into the model dir alongside `mtp_frame_native_i8_v1.bin`, select
**Settings > Read Aloud > Debug Qwen MTP profile > Native INT4 · W4+dynamic-A8
SDOT**, keep **native CP workers = j2**, then compare `QWEN_RTF` lines from a
cool device for both profiles (cold), and again after 3+ minutes of narration
(sustained / thermal). Success: sustained `mtp_ms_per_frame` materially below
the W8 J2 number with `native_cp_matvec_ms` roughly halved, equal-or-better
`thermal_after`, and acceptable speech (stop if degraded).

Host verification of the same binary the APK ships:

```bash
cd qwen_tts_engine/tools/mtp_gate
clang++ -O3 -std=c++17 -I../../src/main/cpp/mtp mtp_gate_main.cpp \
  ../../src/main/cpp/mtp/mtp_weights.cpp ../../src/main/cpp/mtp/mtp_kernels.cpp \
  ../../src/main/cpp/mtp/mtp_predictor.cpp -o build/mtp_gate -pthread
./build/mtp_gate <weights.bin> <corpus.bin> --backend i8sdot --threads 2 \
  --verify-scalar --timing
```

`--verify-scalar` runs the scalar W8-A8 reference in lockstep and requires
identical codes plus memcmp-identical residual streams each frame;
`--threads 1` vs `--threads 2` compares the sequential and split kernels.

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
