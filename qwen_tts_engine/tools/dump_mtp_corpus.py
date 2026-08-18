#!/usr/bin/env python3
# Copyright 2026 The Google AI Edge Authors. All Rights Reserved.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#       http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Builds a golden MTP-frame corpus from the TFLite oracle.

The current production `mtp_frame_greedy_int4.tflite` graph is the known-good
oracle. This script captures real MTP-frame inputs (Talker hidden state +
codebook-0 embedding) and the oracle's expected 15 residual codes, so a
candidate native backend can be validated frame-by-frame with a 15/15 token
gate.

Corpus sources:
  * --real: runs the actual host LiteRT pipeline (talker_int8.tflite) on real
    text and records every generated frame (most representative).
  * default: synthetic talker-like hidden states (gaussian, magnitude ~
    talker scale) plus random cb0 with the real codec-embedding rows.

Outputs (prefix):
  * <prefix>.bin — raw binary for the C++ gate harness:
      magic "MTPC" u16 version u32 n_frames u16 hidden
      per frame: hidden f32[1024], cb0_embed f32[1024], codes i32[15]
  * <prefix>.npz — same data for python-side analysis.

Usage (convert env):
    python dump_mtp_corpus.py --int4-model <fused int4 tflite> --frames 200 \
        --out /tmp/mtp_native/mtp_corpus_int4
    python dump_mtp_corpus.py --fp32-model <fused fp32 tflite> --frames 200 \
        --out /tmp/mtp_native/mtp_corpus_fp32
    python dump_mtp_corpus.py --real --release-dir ... --frames 120 --out ...
"""
from __future__ import annotations

import argparse
import os
import struct
import sys

import numpy as np

from ai_edge_litert import interpreter as litert_interpreter

HIDDEN = 1024
CODEC_VOCAB = 3072
CODEC_EOS = 2150
NEG = -1e9
MAGIC = b"MTPC"
VERSION = 1


def load_oracle(model_path: str):
    interp = litert_interpreter.Interpreter(model_path=model_path)
    interp.allocate_tensors()
    inp = interp.get_input_details()
    outp = interp.get_output_details()
    assert len(inp) == 2 and len(outp) == 1
    return interp, inp, outp


def run_oracle(interp, inp, outp, hidden, cb0_embed):
    interp.set_tensor(inp[0]["index"], hidden.reshape(1, 1, HIDDEN))
    interp.set_tensor(inp[1]["index"], cb0_embed.reshape(1, 1, HIDDEN))
    interp.invoke()
    return interp.get_tensor(outp[0]["index"]).astype(np.int32).reshape(15)


def real_frames(pipeline, max_frames: int, speaker_path: str):
    """Greedy talker loop; yields (hidden[1024], cb0) per MTP frame."""
    prefill, trailing, tts_pad = pipeline._build_prompt(
        "The native MTP backend replaces the fused INT4 graph on the "
        "Snapdragon 8 Gen 3 without changing the codec or the talker.",
        np.load(speaker_path), "english")
    kv = {n: np.zeros(pipeline._decode.get_input_details()[n]["shape"],
                      np.float32) for n in pipeline._kv_names}
    kv = pipeline._run_prefill(kv, prefill)
    pos = prefill.shape[1] - 1
    logits, hidden, kv = pipeline._run_decode(kv, prefill[0, -1], pos)
    suppress = np.zeros(CODEC_VOCAB, np.float32)
    suppress[2048:] = NEG
    suppress[CODEC_EOS] = 0.0
    history = set()
    frame_limit = max(0, min(max_frames,
                             pipeline._cache_len - prefill.shape[1]))
    n = 0
    while n < frame_limit:
        scores = logits + suppress
        if n < 2:
            scores[CODEC_EOS] = NEG
        for token in history:
            scores[token] = (scores[token] / 1.05 if scores[token] > 0
                             else scores[token] * 1.05)
        cb0 = int(np.argmax(scores))
        history.add(cb0)
        if cb0 == CODEC_EOS:
            break
        yield np.ascontiguousarray(hidden, np.float32).copy(), cb0
        n += 1
        embed = pipeline._codec_emb[cb0].copy()
        step = n - 1
        embed += trailing[step] if step < len(trailing) else tts_pad
        pos += 1
        logits, hidden, kv = pipeline._run_decode(kv, embed, pos)


def synthetic_frames(codec_emb, n: int, rng: np.random.Generator):
    for _ in range(n):
        scale = float(rng.uniform(0.4, 2.0))
        hidden = rng.normal(0.0, scale, HIDDEN).astype(np.float32)
        cb0 = int(rng.integers(0, 2048))
        yield hidden, cb0


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--int4-model", help="fused INT4 tflite oracle")
    ap.add_argument("--fp32-model", help="fused FP32 tflite oracle")
    ap.add_argument("--frames", type=int, default=100)
    ap.add_argument("--out", required=True)
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--real", action="store_true")
    ap.add_argument("--release-dir", help="conversion/out/release for --real")
    ap.add_argument("--pipeline-dir", default=None,
                    help="python/ dir of the sibling repo (for --real)")
    args = ap.parse_args()
    if not args.int4_model and not args.fp32_model:
        ap.error("need --int4-model and/or --fp32-model")
    if args.real and not args.release_dir:
        ap.error("--real requires --release-dir")

    oracles = {}
    if args.int4_model:
        oracles["int4"] = load_oracle(args.int4_model)
    if args.fp32_model:
        oracles["fp32"] = load_oracle(args.fp32_model)

    codec_emb = None
    if args.real:
        pipeline_dir = args.pipeline_dir or os.path.join(
            os.path.dirname(os.path.abspath(__file__)), "..", "..", "..",
            "..", "text_to_speech_lm", "python")
        sys.path.insert(0, pipeline_dir)
        from qwen3_tts_pipeline import Qwen3TtsPipeline
        pipe = Qwen3TtsPipeline(model_dir=args.release_dir,
                                talker_file="talker_int8.tflite",
                                num_threads=4)
        codec_emb = pipe._codec_emb
        frames = list(real_frames(
            pipe, args.frames,
            os.path.join(args.release_dir, "demo_speaker.npy")))
    else:
        # codec embedding table for cb0 rows (host table from the pipeline).
        for cand in ("/Users/arveenk/Documents/text_to_speech_lm/conversion/"
                     "out/release/tables/codec_embedding_fp32.npy",):
            if os.path.exists(cand):
                codec_emb = np.load(cand)
                break
        if codec_emb is None:
            ap.error("codec_embedding_fp32.npy not found; use --real or set "
                     "the table path")
        rng = np.random.default_rng(args.seed)
        frames = list(synthetic_frames(codec_emb, args.frames, rng))

    print(f"captured {len(frames)} MTP frames")
    if len(frames) < 10:
        ap.error("too few frames captured")
    hidden_ = np.zeros((len(frames), HIDDEN), np.float32)
    emb_ = np.zeros((len(frames), HIDDEN), np.float32)
    cb0_ = np.zeros((len(frames),), np.int32)
    codes_ = {}
    for key in oracles:
        codes_[key] = np.zeros((len(frames), 15), np.int32)
    for i, (hidden, cb0) in enumerate(frames):
        hidden_[i] = hidden
        cb0_[i] = cb0
        emb_[i] = codec_emb[cb0]
        for key, (interp, inp, outp) in oracles.items():
            codes_[key][i] = run_oracle(interp, inp, outp, hidden, emb_[i])

    with open(args.out + ".bin", "wb") as f:
        f.write(struct.pack("<4sHIH", MAGIC, VERSION, len(frames), HIDDEN))
        for i in range(len(frames)):
            f.write(hidden_[i].tobytes())
            f.write(emb_[i].tobytes())
            f.write(codes_["int4" if "int4" in oracles else "fp32"][i]
                    .tobytes())
    np.savez(args.out + ".npz", hidden=hidden_, cb0_embed=emb_, cb0=cb0_,
             **{f"codes_{k}": v for k, v in codes_.items()})
    for key, v in codes_.items():
        print(f"  oracle {key}: first frame codes = {v[0].tolist()}")
    print(f"wrote {args.out}.bin / .npz")


if __name__ == "__main__":
    main()
