# Emotion classifier developer baseline

This Android library evaluates the pinned INT8 ONNX conversion of
`j-hartmann/emotion-english-distilroberta-base` for context-aware English ebook narration.
It is attached to all app variants so the experimental reader path can be tested in release
builds. Model and tokenizer weights remain verified runtime downloads and are not bundled.

## Included

- CPU-only ONNX Runtime 1.25 session with sequential execution and one intra/inter-op thread.
- Kotlin RoBERTa byte-level BPE with dynamic padding, batches up to eight, 128-token
  head/tail target truncation, and balanced nearest-context truncation.
- Verified resumable WorkManager downloads for the model, vocabulary, and BPE merges.
- Stable-offset paragraph/dialogue segmentation. Complete quotations remain intact while
  apostrophes are not treated as dialogue delimiters.
- Conservative probability blending, neutral fallback, cooperative ONNX cancellation,
  and bounded in-memory prediction/context caches.
- A debug paragraph inspector and benchmark reachable from the NeuTTS preview.
- A balanced 140-target literary fixture with 28 context-contrast targets and a reproducible
  development-machine evaluator in `tools/evaluate_emotion_baseline.py`.

No ebook text is logged or exported. The device diagnostic logs only counts, labels,
confidence values, and timing metrics.

## Baseline quality result and listening-trial override

Evaluation on the checked-in fixture produced:

- macro-F1: `0.4916`
- neutral precision: `0.2407`
- context-contrast accuracy: `0.1429`
- eligible calibration configurations: `0`

The supplied Scorio example resolved to `NEUTRAL` for both the quotation and narration.
On the physical SM-S928B diagnostic, classifier RTF was only `0.0045`, but the segmented
NeuTTS workload produced compute RTF `1.0654`, for combined RTF `1.0699`.

These results fail both the original literary-quality gate and the combined-RTF gate. At the
user's explicit request, those gates are now advisory for a listening trial: the reader can
select NeuTTS in debug and release builds, automatic classification is restricted to complete
dialogue targets, and all prose narration is forcibly neutral. PocketTTS remains available and
Cast still uses PocketTTS. The custom literary MiniLM remains the likely follow-up if listening
quality is inadequate.

The upstream classifier still has no declared license. Enabling it in a release variant makes
local release-mode testing possible; it does not resolve redistribution or commercial-use
rights. Do not distribute a build containing this integration until that issue is resolved.

## Reproduce calibration

With `numpy`, `onnxruntime`, and `tokenizers` installed in a development environment:

```shell
python tools/evaluate_emotion_baseline.py \
  --model /path/to/model_int8.onnx \
  --vocab /path/to/vocab.json \
  --merges /path/to/merges.txt \
  --fixture emotion_classifier/src/main/assets/literary_calibration_fixture.tsv
```

The evaluator uses the same label order, truncation, batch size, CPU threading, probability
blend, grid search, acceptance constraints, and tie-break rules as the Android implementation.
