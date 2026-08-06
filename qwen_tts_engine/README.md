# FrostBooks Qwen3-TTS engine

This Android library is the production runtime port of
`/Users/arveenk/Documents/text_to_speech_lm`. It contains no model weights and
does not download them. The globally selected engine is persisted as
`tts_engine`; Pocket-TTS remains the default.

The runtime accepts exactly the production manifest set:

- `talker_int4.tflite` on CPU with 3 threads;
- experimental listen-tested `mtp_int4.tflite` on CPU with 2 threads;
- golden `codec_decoder_fp32_qualcomm_<soc>_npu.tflite` or
  `codec_decoder_fp32_mediatek_<soc>_a15_npu.tflite` for an exact matching SoC,
  falling back to `codec_decoder_fp32.tflite` on CPU with 4 threads;
- the verified FP32 speaker encoder, host tables, and BPE vocabulary listed in
  `frostbooks-qwen-manifest.json`.

Install a locally assembled release after launching FrostBooks once:

```bash
cd /Users/arveenk/Documents/text_to_speech_lm/kotlin_cpu/android
./install_to_frostbooks.sh ../../conversion/out/release
```

The schema-2 release catalog can contain the full Qualcomm/MediaTek fleet. The
installer reads `ro.soc.model`, verifies sizes and SHA-256 values, transfers
only the universal files plus one exact companion, and writes a device-specific
installed manifest before atomically replacing `files/qwen_tts/models` through
`adb` and `run-as`. Schema-1 installs remain usable on CPU but are never used as
NPU bytecode.

The module pins LiteRT 2.1.6 and QAIRT/QNN 2.47.0. Qualcomm dispatch is taken
from the matching LiteRT release bundle. MediaTek dispatch is intentionally not
downloaded from an unverified binary source: build it with
`conversion/build_mediatek_dispatch.sh`, then copy the resulting `.so` into
`src/main/jniLibs/arm64-v8a`. Put its provenance JSON in
`src/main/assets/qwen_tts` so it is verified during the build, packaged for
runtime diagnostics, and not treated as a JNI library. If the dispatch binary is absent or fails the device
compatibility check, MediaTek uses the explicit FP32 CPU fallback.
