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
"""Packs Code Predictor (MTP frame) weights into the native backend binary.

The native ARM64 MTP predictor (qwen_tts_engine/src/main/cpp/mtp/) does not
parse TFLite flatbuffers. This tool produces the versioned, checksummed binary
that the C++ loader maps at startup:

  * FP32 section: exact checkpoint weights (Qwen3-TTS-12Hz-0.6B-Base,
    talker.code_predictor.*) for the numerically-safe reference backend.
  * Q4 section: the exact blockwise-INT4 values and per-block fp16 scales the
    production `mtp_frame_greedy_int4.tflite` graph uses (OCTAV
    dynamic_wi4_afp32, BLOCKWISE_32, symmetric, q in [-7,7], no zero point).
    Tensors are matched against the checkpoint by shape + dequantized
    correlation, so the mapping is robust to graph-internal reordering.

Weight contract (matches conversion/export_mtp_frame.py):
  * 5 transformer layers; per layer: q_proj [2048,1024], k_proj [1024,1024],
    v_proj [1024,1024], o_proj [1024,2048], gate_proj [3072,1024],
    up_proj [3072,1024], down_proj [1024,3072] (out, in), row-major.
  * Per-layer norms input_layernorm [1024], q_norm [128], k_norm [128],
    post_attention_layernorm [1024]; final model norm [1024] (fp32).
  * 15 lm_heads [2048,1024]; 15 codec embeddings [2048,1024] (the fused graph
    consumes tables 0..13 for positions 2..15; codebook-0 embedding is fed
    per-frame from the host, as in the Android path).

Binary layout (little-endian), see mtp_weights.cpp for the reader:
  header (128 B) | payload
  header: magic "MTPN", u16 version, u16 flags (1=fp32,2=q4), u16 dims
  (hidden, layers, n_heads, n_kv_heads, head_dim, intermediate, vocab,
  n_codebooks, cache, block_size, quant_max), f32 eps, f32 rope_theta,
  u64 payload_bytes, u64 fnv1a-64 checksum of payload.
  payload: [norms fp32] [fp32 transformer+heads+embeddings] [q4 transformer+
  heads+embeddings]; each q4 matrix is int8 nibble-packed (low nibble = even
  col, high = odd col, sign-extended on unpack) followed by fp16 scales
  [rows, cols/32].

Usage (convert env):
    python pack_mtp_weights.py --checkpoint <dir-with-model.safetensors> \
        --int4-model conversion/out/mtp_frame/mtp_frame_greedy_int4.tflite \
        --out mtp_frame_native_v1.bin
"""
from __future__ import annotations

import argparse
import os
import struct
import sys

import numpy as np
import torch
from safetensors import safe_open

from ai_edge_litert import interpreter as litert_interpreter

# --- model contract (mirrors conversion/export_mtp.py) ---
LAYERS, HEADS, KV_HEADS, HEAD_DIM = 5, 16, 8, 128
HIDDEN, INTER, VOCAB, CACHE = 1024, 3072, 2048, 16
N_CODEBOOKS = 15
BLOCK = 32
QUANT_MAX = 7  # symmetric int4 magnitude; OCTAV clips to [-7, 7]
EPS, THETA = 1e-6, 1e6

MAGIC = b"MTPN"
VERSION = 1
FLAG_FP32 = 1
FLAG_Q4 = 2

# (key_suffix, rows, cols) in torch module order per layer.
PROJECTIONS = [
    ("self_attn.q_proj.weight", 2048, 1024),
    ("self_attn.k_proj.weight", 1024, 1024),
    ("self_attn.v_proj.weight", 1024, 1024),
    ("self_attn.o_proj.weight", 1024, 2048),
    ("mlp.gate_proj.weight", 3072, 1024),
    ("mlp.up_proj.weight", 3072, 1024),
    ("mlp.down_proj.weight", 1024, 3072),
]
NORMS_PER_LAYER = [
    ("input_layernorm.weight", 1024),
    ("self_attn.q_norm.weight", 128),
    ("self_attn.k_norm.weight", 128),
    ("post_attention_layernorm.weight", 1024),
]
CP_PREFIX = "talker.code_predictor.model."
HEADS_PREFIX = "talker.code_predictor.lm_head."
EMBS_PREFIX = "talker.code_predictor.model.codec_embedding."


def load_checkpoint(checkpoint_dir: str) -> dict[str, np.ndarray]:
    """Loads the fp32 code-predictor tensors from the HF safetensors."""
    st = None
    for candidate in ("model.safetensors", "model-00001-of-00002.safetensors"):
        path = os.path.join(checkpoint_dir, candidate)
        if os.path.exists(path):
            st = safe_open(path, framework="pt")
            break
    if st is None:
        raise SystemExit(f"no safetensors found under {checkpoint_dir}")
    out: dict[str, np.ndarray] = {}

    def get(key: str) -> np.ndarray:
        return st.get_tensor(key).to(torch.float32).numpy()

    for layer in range(LAYERS):
        for suffix, rows, cols in PROJECTIONS:
            out[f"layer{layer}.{suffix}"] = get(
                f"{CP_PREFIX}layers.{layer}.{suffix}").reshape(rows, cols)
        for suffix, dim in NORMS_PER_LAYER:
            out[f"layer{layer}.{suffix}"] = get(
                f"{CP_PREFIX}layers.{layer}.{suffix}").reshape(dim)
    out["final_norm.weight"] = get(f"{CP_PREFIX}norm.weight").reshape(HIDDEN)
    for g in range(N_CODEBOOKS):
        out[f"head{g}"] = get(f"{HEADS_PREFIX}{g}.weight").reshape(VOCAB, HIDDEN)
        out[f"emb{g}"] = get(f"{EMBS_PREFIX}{g}.weight").reshape(VOCAB, HIDDEN)
    return out


def load_int4_tensors(model_path: str):
    """Returns dict name -> (q int8 [rows,cols], scales fp16 [rows, cols/32])
    for every blockwise-quantized 2-D constant in the fused INT4 graph."""
    interp = litert_interpreter.Interpreter(model_path=model_path)
    interp.allocate_tensors()
    details = interp.get_tensor_details()
    by_name = {d["name"]: d for d in details}
    tensors = {}
    for d in details:
        name = d["name"] or ""
        shape = [int(x) for x in d["shape"]] if d["shape"] is not None else []
        if len(shape) != 2 or str(d["dtype"]) not in (
                "<class 'numpy.int8'>", "<class 'numpy.uint8'>"):
            continue
        scale_name = name + "_scales"
        sdetail = by_name.get(scale_name)
        if sdetail is None:
            continue
        q = interp.get_tensor(d["index"])
        s = interp.get_tensor(sdetail["index"])
        if s.dtype != np.float16:
            raise SystemExit(f"unexpected scales dtype {s.dtype} for {name}")
        if s.shape != (shape[0], shape[1] // BLOCK):
            raise SystemExit(
                f"scale shape mismatch for {name}: {s.shape} vs "
                f"{(shape[0], shape[1] // BLOCK)}")
        tensors[name] = (np.ascontiguousarray(q, dtype=np.int8), s)
    return tensors


def match_q4(checkpoint: dict[str, np.ndarray],
             q4: dict[str, tuple[np.ndarray, np.ndarray]],
             ) -> dict[str, tuple[np.ndarray, np.ndarray]]:
    """Maps checkpoint tensors to their INT4 twins by shape + correlation."""
    pools: dict[tuple[int, int], list[tuple[str, np.ndarray, np.ndarray]]] = {}
    for name, (q, scales) in q4.items():
        pools.setdefault(q.shape, []).append((name, q, scales))
    matched: dict[str, tuple[np.ndarray, np.ndarray]] = {}
    for key, w in checkpoint.items():
        if w.ndim != 2:
            continue
        if key.startswith("emb") and int(key[3:]) >= 14:
            continue  # fused graph consumes only tables 0..13
        candidates = pools.get(w.shape)
        if not candidates:
            raise SystemExit(f"no q4 candidate with shape {w.shape} for {key}")
        scored = []
        for name, q, scales in candidates:
            dq = dequant(q, scales)
            c = float(np.corrcoef(w.ravel(), dq.ravel())[0, 1])
            scored.append((c, name, q, scales))
        scored.sort(reverse=True)
        best_score, best_name, best_q, best_scales = scored[0]
        runner_up = scored[1][0] if len(scored) > 1 else -1.0
        if best_score < 0.98 or best_score - runner_up < 0.01:
            raise SystemExit(
                f"ambiguous q4 match for {key}: top={best_score:.6f} "
                f"({best_name}) runner_up={runner_up:.6f}")
        matched[key] = (best_q, best_scales)
    return matched


def dequant(q: np.ndarray, scales: np.ndarray) -> np.ndarray:
    """w[row, col] = q[row, col] * scale_fp16[row, col // 32]."""
    rows, cols = q.shape
    blocks = cols // BLOCK
    return (q.astype(np.float32).reshape(rows, blocks, BLOCK)
            * scales.astype(np.float32)[:, :, None]).reshape(rows, cols)


def pack_nibbles(q: np.ndarray) -> bytes:
    """Packs int8 [-7,7] values into nibbles (low nibble = even index)."""
    flat = q.astype(np.int64).ravel()
    n = flat.size
    if n % 2:
        flat = np.append(flat, 0)
    packed = (flat[0::2] & 0x0F) | ((flat[1::2] & 0x0F) << 4)
    return packed.astype(np.uint8).tobytes()


def fnv1a64(data: bytes) -> int:
    h = 0xCBF29CE484222325
    for b in data:
        h ^= b
        h = (h * 0x100000001B3) & 0xFFFFFFFFFFFFFFFF
    return h


def emit_sections(checkpoint, q4_matched, want_fp32, want_q4):
    payload = bytearray()

    def add(arr: np.ndarray):
        payload.extend(np.ascontiguousarray(arr, np.float32).tobytes())

    # Norms (shared; identical in both graphs).
    for layer in range(LAYERS):
        for suffix, _ in NORMS_PER_LAYER:
            add(checkpoint[f"layer{layer}.{suffix}"])
    add(checkpoint["final_norm.weight"])

    if want_fp32:
        for layer in range(LAYERS):
            for suffix, _, _ in PROJECTIONS:
                add(checkpoint[f"layer{layer}.{suffix}"])
        # Order must match the Q4 section and mtp_weights.cpp: all heads,
        # then all embeddings.
        for g in range(N_CODEBOOKS):
            add(checkpoint[f"head{g}"])
        for g in range(N_CODEBOOKS):
            add(checkpoint[f"emb{g}"])

    if want_q4:
        def add_q4(key: str):
            q, scales = q4_matched[key]
            payload.extend(pack_nibbles(q))
            payload.extend(np.ascontiguousarray(scales, np.float16).tobytes())

        def add_q4_local(key: str):
            # emb14 is unused by the fused graph; quantize it here with the
            # same blockwise-symmetric scheme so the section stays symmetric.
            w = checkpoint[key]
            rows, cols = w.shape
            blocks = cols // BLOCK
            wb = w.reshape(rows, blocks, BLOCK)
            scales = (np.abs(wb).max(axis=2, keepdims=True) / QUANT_MAX)
            q = np.clip(np.round(wb / scales), -QUANT_MAX, QUANT_MAX)
            payload.extend(pack_nibbles(q.astype(np.int8)))
            payload.extend(np.ascontiguousarray(
                scales.reshape(rows, blocks), np.float16).tobytes())

        for layer in range(LAYERS):
            for suffix, _, _ in PROJECTIONS:
                add_q4(f"layer{layer}.{suffix}")
        for g in range(N_CODEBOOKS):
            add_q4(f"head{g}")
        for g in range(N_CODEBOOKS):
            if g in q4_matched:
                add_q4(f"emb{g}")
            else:
                add_q4_local(f"emb{g}")
    return bytes(payload)


def write_binary(path: str, payload: bytes, flags: int) -> None:
    header = struct.pack(
        "<4sHHHHHHHHHHHHHffIIIIQQ58x",
        MAGIC, VERSION, flags,
        HIDDEN, LAYERS, HEADS, KV_HEADS, HEAD_DIM, INTER, VOCAB,
        N_CODEBOOKS, CACHE, BLOCK, QUANT_MAX,
        EPS, THETA, 0, 0, 0, 0,
        len(payload), fnv1a64(payload),
    )
    assert len(header) == 128, f"header is {len(header)} bytes"
    with open(path, "wb") as f:
        f.write(header)
        f.write(payload)
    print(f"wrote {path}: {len(payload)} payload bytes, flags={flags}")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--checkpoint", required=True,
                    help="directory with Qwen3-TTS-12Hz-0.6B-Base safetensors")
    ap.add_argument("--int4-model", required=True,
                    help="fused INT4 tflite (mtp_frame_greedy_int4.tflite)")
    ap.add_argument("--out", required=True)
    ap.add_argument("--fp32-only", action="store_true",
                    help="emit only the FP32 section (host reference backend)")
    ap.add_argument("--q4-only", action="store_true",
                    help="emit only the Q4 section (device backend)")
    args = ap.parse_args()
    if args.fp32_only and args.q4_only:
        ap.error("--fp32-only and --q4-only are mutually exclusive")

    checkpoint = load_checkpoint(args.checkpoint)
    q4 = load_int4_tensors(args.int4_model)
    print(f"checkpoint tensors: {len(checkpoint)}, q4 tensors: {len(q4)}")
    q4_matched = match_q4(checkpoint, q4)

    # Sanity: dequantized q4 must approximate the fp32 checkpoint.
    worst = 0.0
    for key in list(q4_matched)[:50]:
        q, scales = q4_matched[key]
        dq = dequant(q, scales)
        worst = max(worst, float(np.abs(dq - checkpoint[key]).max()))
    print(f"worst |dq - fp32| over sampled tensors: {worst:.5f}")

    flags = 0
    if not args.q4_only:
        flags |= FLAG_FP32
    if not args.fp32_only:
        flags |= FLAG_Q4
    payload = emit_sections(checkpoint, q4_matched,
                            bool(flags & FLAG_FP32), bool(flags & FLAG_Q4))
    write_binary(args.out, payload, flags)


if __name__ == "__main__":
    main()
