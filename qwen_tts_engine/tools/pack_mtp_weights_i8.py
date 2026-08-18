#!/usr/bin/env python3
# Pack INT8 (per-channel) Code Predictor weights for the native backend.
import argparse, os, struct
import numpy as np, torch
from safetensors import safe_open
from ai_edge_litert import interpreter as litert_interpreter

LAYERS, HEADS, KV_HEADS, HEAD_DIM = 5, 16, 8, 128
HIDDEN, INTER, VOCAB, CACHE = 1024, 3072, 2048, 16
N_CODEBOOKS = 15
EPS, THETA = 1e-6, 1e6
MAGIC = b'MTPN'
VERSION = 1
FLAG_I8 = 4

PROJECTIONS = [
    ('self_attn.q_proj.weight', 2048, 1024),
    ('self_attn.k_proj.weight', 1024, 1024),
    ('self_attn.v_proj.weight', 1024, 1024),
    ('self_attn.o_proj.weight', 1024, 2048),
    ('mlp.gate_proj.weight', 3072, 1024),
    ('mlp.up_proj.weight', 3072, 1024),
    ('mlp.down_proj.weight', 1024, 3072),
]
NORMS_PER_LAYER = [
    ('input_layernorm.weight', 1024),
    ('self_attn.q_norm.weight', 128),
    ('self_attn.k_norm.weight', 128),
    ('post_attention_layernorm.weight', 1024),
]
CP_PREFIX = 'talker.code_predictor.model.'
HEADS_PREFIX = 'talker.code_predictor.lm_head.'
EMBS_PREFIX = 'talker.code_predictor.model.codec_embedding.'

def load_checkpoint(checkpoint_dir):
    st = None
    for cand in ('model.safetensors', 'model-00001-of-00002.safetensors'):
        p = os.path.join(checkpoint_dir, cand)
        if os.path.exists(p):
            st = safe_open(p, framework='pt')
            break
    if st is None:
        raise SystemExit('no safetensors found under ' + checkpoint_dir)
    out = {}
    def get(key):
        return st.get_tensor(key).to(torch.float32).numpy()
    for layer in range(LAYERS):
        for suffix, rows, cols in PROJECTIONS:
            out['layer%d.%s' % (layer, suffix)] = get(CP_PREFIX + 'layers.%d.%s' % (layer, suffix)).reshape(rows, cols)
        for suffix, dim in NORMS_PER_LAYER:
            out['layer%d.%s' % (layer, suffix)] = get(CP_PREFIX + 'layers.%d.%s' % (layer, suffix)).reshape(dim)
    out['final_norm.weight'] = get(CP_PREFIX + 'norm.weight').reshape(HIDDEN)
    for g in range(N_CODEBOOKS):
        out['head%d' % g] = get(HEADS_PREFIX + '%d.weight' % g).reshape(VOCAB, HIDDEN)
        out['emb%d' % g] = get(EMBS_PREFIX + '%d.weight' % g).reshape(VOCAB, HIDDEN)
    return out

def load_int8_tensors(model_path):
    interp = litert_interpreter.Interpreter(model_path=model_path)
    interp.allocate_tensors()
    tensors = {}
    for d in interp.get_tensor_details():
        name = d['name'] or ''
        shape = [int(x) for x in d['shape']] if d['shape'] is not None else []
        if len(shape) != 2 or 'int8' not in str(d['dtype']):
            continue
        qp = d.get('quantization_parameters') or {}
        scales = qp.get('scales')
        zps = qp.get('zero_points')
        if scales is None or len(np.asarray(scales).shape) != 1:
            continue
        if np.asarray(scales).shape != (shape[0],):
            continue
        if zps is not None and np.any(np.asarray(zps) != 0):
            raise SystemExit('non-zero zero-point for ' + name)
        q = interp.get_tensor(d['index'])
        tensors[name] = (np.ascontiguousarray(q, dtype=np.int8),
                         np.ascontiguousarray(scales, dtype=np.float32))
    return tensors

def dequant(q, scales):
    return (q.astype(np.float32) * scales[:, None]).astype(np.float32)

def match_i8(checkpoint, i8):
    pools = {}
    for name, (q, scales) in i8.items():
        pools.setdefault(q.shape, []).append((name, q, scales))
    matched = {}
    for key, w in checkpoint.items():
        if w.ndim != 2:
            continue
        if key.startswith('emb') and int(key[3:]) >= 14:
            continue
        cands = pools.get(w.shape)
        if not cands:
            raise SystemExit('no i8 candidate for ' + key)
        scored = []
        for name, q, scales in cands:
            dq = dequant(q, scales)
            c = float(np.corrcoef(w.ravel(), dq.ravel())[0, 1])
            scored.append((c, name, q, scales))
        scored.sort(reverse=True)
        best = scored[0]
        runner = scored[1][0] if len(scored) > 1 else -1.0
        if best[0] < 0.999 or best[0] - runner < 0.01:
            raise SystemExit('ambiguous i8 match for %s: %.6f' % (key, best[0]))
        matched[key] = (best[2], best[3])
    return matched

def fnv1a64(data):
    h = 0xCBF29CE484222325
    for b in data:
        h ^= b
        h = (h * 0x100000001B3) & 0xFFFFFFFFFFFFFFFF
    return h

def emit_sections(checkpoint, i8_matched):
    payload = bytearray()
    def add(arr):
        payload.extend(np.ascontiguousarray(arr, np.float32).tobytes())
    for layer in range(LAYERS):
        for suffix, _ in NORMS_PER_LAYER:
            add(checkpoint['layer%d.%s' % (layer, suffix)])
    add(checkpoint['final_norm.weight'])
    def add_i8(key):
        q, scales = i8_matched[key]
        payload.extend(q.tobytes())
        payload.extend(scales.tobytes())
    def add_i8_local(key):
        w = checkpoint[key]
        rows = w.shape[0]
        scales = (np.abs(w).max(axis=1, keepdims=True) / 127.0).astype(np.float32)
        scales[scales == 0] = 1.0
        q = np.clip(np.round(w / scales), -127, 127).astype(np.int8)
        payload.extend(q.tobytes())
        payload.extend(scales.reshape(rows).tobytes())
    for layer in range(LAYERS):
        for suffix, _, _ in PROJECTIONS:
            add_i8('layer%d.%s' % (layer, suffix))
    for g in range(N_CODEBOOKS):
        add_i8('head%d' % g)
    for g in range(N_CODEBOOKS):
        if g in i8_matched:
            add_i8('emb%d' % g)
        else:
            add_i8_local('emb%d' % g)
    return bytes(payload)

def write_binary(path, payload, flags):
    header = struct.pack(
        '<4sHHHHHHHHHHHHHffIIIIQQ58x',
        MAGIC, VERSION, flags,
        HIDDEN, LAYERS, HEADS, KV_HEADS, HEAD_DIM, INTER, VOCAB,
        N_CODEBOOKS, CACHE, 32, 7,
        EPS, THETA, 0, 0, 0, 0,
        len(payload), fnv1a64(payload),
    )
    assert len(header) == 128
    with open(path, 'wb') as f:
        f.write(header)
        f.write(payload)
    print('wrote %s: %d payload bytes, flags=%d' % (path, len(payload), flags))

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--checkpoint', required=True)
    ap.add_argument('--int8-model', required=True)
    ap.add_argument('--out', required=True)
    args = ap.parse_args()
    checkpoint = load_checkpoint(args.checkpoint)
    i8 = load_int8_tensors(args.int8_model)
    print('checkpoint tensors: %d, i8 tensors: %d' % (len(checkpoint), len(i8)))
    matched = match_i8(checkpoint, i8)
    worst = 0.0
    for key, (q, scales) in matched.items():
        dq = dequant(q, scales)
        worst = max(worst, float(np.abs(dq - checkpoint[key]).max()))
    print('worst |dq - fp32|: %.5f' % worst)
    payload = emit_sections(checkpoint, matched)
    write_binary(args.out, payload, FLAG_I8)

if __name__ == '__main__':
    main()
