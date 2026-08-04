# FrostBooks Qwen3-TTS engine

This Android library is the production runtime port of
`/Users/arveenk/Documents/text_to_speech_lm`. It contains no model weights and
does not download them. The globally selected engine is persisted as
`tts_engine`; Pocket-TTS remains the default.

The runtime accepts exactly the production manifest set:

- `talker_int4.tflite` on CPU with 3 threads;
- experimental listen-tested `mtp_int4.tflite` on CPU with 2 threads;
- golden `codec_decoder_fp32_<soc>_npu.tflite` for a matching Qualcomm SoC,
  falling back to `codec_decoder_fp32.tflite` on CPU with 4 threads;
- the verified FP32 speaker encoder, host tables, and BPE vocabulary listed in
  `frostbooks-qwen-manifest.json`.

Install a locally assembled release after launching FrostBooks once:

```bash
cd /Users/arveenk/Documents/text_to_speech_lm/kotlin_cpu/android
./install_to_frostbooks.sh ../../conversion/out/release
```

The installer verifies the manifest, sizes, and SHA-256 values, then atomically
replaces `files/qwen_tts/models` through `adb` and `run-as`. The `.ready` marker
is written only for a complete set. This directory and manifest contract are
also the boundary for the future Hugging Face downloader.
