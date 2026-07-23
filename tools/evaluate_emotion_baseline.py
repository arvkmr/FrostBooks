#!/usr/bin/env python3
"""Evaluate the pinned DistilRoBERTa ONNX baseline against the literary fixture.

Development-only dependencies: numpy, onnxruntime, tokenizers.
The Android app does not include Python or this evaluator.
"""

import argparse
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort
from tokenizers import ByteLevelBPETokenizer
from tokenizers.processors import RobertaProcessing

LABELS = ["ANGRY", "DISGUSTED", "FEARFUL", "HAPPY", "NEUTRAL", "SAD", "SURPRISED"]


def parse_fixture(path: Path):
    cases = []
    with path.open(encoding="utf-8") as source:
        for line_number, line in enumerate(source, 1):
            if not line.strip() or line.startswith("#"):
                continue
            fields = line.rstrip("\n").split("|", 4)
            if len(fields) != 5:
                raise ValueError(f"Malformed fixture line {line_number}")
            label, contrast, before, target, after = fields
            cases.append({"label": LABELS.index(label), "contrast": contrast == "true", "before": before, "target": target, "after": after})
    return cases


def build_tokenizer(vocab: str, merges: str):
    tokenizer = ByteLevelBPETokenizer(vocab, merges)
    tokenizer._tokenizer.post_processor = RobertaProcessing(("</s>", 2), ("<s>", 0))
    return tokenizer


def target_ids(tokenizer, text):
    ids = tokenizer.encode(text).ids
    if len(ids) <= 128:
        return ids
    content = ids[1:-1]
    return [0] + content[:63] + content[-63:] + [2]


def context_ids(tokenizer, before, after):
    before_ids = tokenizer.encode(before).ids[1:-1]
    after_ids = tokenizer.encode(after).ids[1:-1]
    before_budget, after_budget = 63, 63
    unused_before = max(0, before_budget - len(before_ids))
    unused_after = max(0, after_budget - len(after_ids))
    before_budget += unused_after
    after_budget += unused_before
    return [0] + before_ids[-before_budget:] + after_ids[:after_budget] + [2]


def infer(session, sequences):
    outputs = []
    elapsed = 0.0
    for start in range(0, len(sequences), 8):
        batch = sequences[start:start + 8]
        width = max(map(len, batch))
        ids = np.ones((len(batch), width), dtype=np.int64)
        mask = np.zeros_like(ids)
        for row, sequence in enumerate(batch):
            ids[row, :len(sequence)] = sequence
            mask[row, :len(sequence)] = 1
        began = time.perf_counter()
        logits = session.run(None, {"input_ids": ids, "attention_mask": mask})[0]
        elapsed += time.perf_counter() - began
        shifted = logits - logits.max(axis=1, keepdims=True)
        probabilities = np.exp(shifted)
        probabilities /= probabilities.sum(axis=1, keepdims=True)
        outputs.extend(probabilities)
    return np.asarray(outputs), elapsed * 1000


def predict(targets, contexts, weight, confidence, margin):
    blended = targets * (1.0 - weight) + contexts * weight
    order = np.argsort(-blended, axis=1)
    winners = order[:, 0]
    top = blended[np.arange(len(blended)), order[:, 0]]
    gaps = top - blended[np.arange(len(blended)), order[:, 1]]
    accepted = (winners == 4) | ((top >= confidence) & (gaps >= margin))
    return np.where(accepted, winners, 4)


def metrics(expected, predicted, contrast):
    f1 = []
    for label in range(7):
        tp = np.sum((expected == label) & (predicted == label))
        fp = np.sum((expected != label) & (predicted == label))
        fn = np.sum((expected == label) & (predicted != label))
        f1.append(0.0 if tp == 0 else 2 * tp / (2 * tp + fp + fn))
    neutral_predictions = predicted == 4
    neutral_precision = 1.0 if not neutral_predictions.any() else np.mean(expected[neutral_predictions] == 4)
    contrast_accuracy = np.mean(expected[contrast] == predicted[contrast])
    return float(np.mean(f1)), float(neutral_precision), float(contrast_accuracy)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", required=True)
    parser.add_argument("--vocab", required=True)
    parser.add_argument("--merges", required=True)
    parser.add_argument("--fixture", required=True)
    arguments = parser.parse_args()

    cases = parse_fixture(Path(arguments.fixture))
    tokenizer = build_tokenizer(arguments.vocab, arguments.merges)
    options = ort.SessionOptions()
    options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
    options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    options.intra_op_num_threads = 1
    options.inter_op_num_threads = 1
    session = ort.InferenceSession(arguments.model, options, providers=["CPUExecutionProvider"])

    targets, target_ms = infer(session, [target_ids(tokenizer, case["target"]) for case in cases])
    contexts, context_ms = infer(session, [context_ids(tokenizer, case["before"], case["after"]) for case in cases])
    expected = np.asarray([case["label"] for case in cases])
    contrast = np.asarray([case["contrast"] for case in cases], dtype=bool)

    candidates = []
    all_results = []
    for weight in np.arange(0.0, 0.301, 0.05):
        for confidence in np.arange(0.40, 0.851, 0.05):
            for margin in np.arange(0.0, 0.301, 0.05):
                predicted = predict(targets, contexts, weight, confidence, margin)
                result = (*metrics(expected, predicted, contrast), float(weight), float(confidence), float(margin), predicted)
                all_results.append(result)
                if result[1] >= 0.85 and result[2] >= 0.70:
                    candidates.append(result)
    all_results.sort(key=lambda row: (-row[0], row[3], -row[4], -row[5]))
    candidates.sort(key=lambda row: (-row[0], row[3], -row[4], -row[5]))
    best = candidates[0] if candidates else None
    unconstrained = all_results[0]
    print(f"fixture={len(cases)} contrast={int(contrast.sum())} target_inference_ms={target_ms:.2f} context_inference_ms={context_ms:.2f}")
    print(f"best_unconstrained macro_f1={unconstrained[0]:.4f} neutral_precision={unconstrained[1]:.4f} contrast_accuracy={unconstrained[2]:.4f} weight={unconstrained[3]:.2f} confidence={unconstrained[4]:.2f} margin={unconstrained[5]:.2f}")
    if best is None:
        print("QUALITY_GATE=FAIL no configuration satisfies neutral_precision>=0.85 and context_accuracy>=0.70")
    else:
        print(f"best_eligible macro_f1={best[0]:.4f} neutral_precision={best[1]:.4f} contrast_accuracy={best[2]:.4f} weight={best[3]:.2f} confidence={best[4]:.2f} margin={best[5]:.2f}")
        print("QUALITY_GATE=" + ("PASS" if best[0] >= 0.65 else "FAIL macro_f1<0.65"))

    example_targets = [
        "And apologies in advance. We’ve no idea what it is. Or where we are.",
        "Scorio rose to his feet, turning to face the huge amber slash full on.",
    ]
    example_context = [example_targets[1], example_targets[0]]
    example_target_scores, _ = infer(session, [target_ids(tokenizer, text) for text in example_targets])
    example_context_scores, _ = infer(session, [target_ids(tokenizer, text) for text in example_context])
    example_predictions = predict(example_target_scores, example_context_scores, 0.20, 0.55, 0.15)
    print("supplied_example_quote=" + LABELS[int(example_predictions[0])])
    print("supplied_example_narration=" + LABELS[int(example_predictions[1])])


if __name__ == "__main__":
    main()
