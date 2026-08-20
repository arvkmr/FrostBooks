/*
 * mtp_kernels.h - Code Predictor compute kernels.
 *
 * Portable FP32 kernels first (numerical reference); ARM64 NEON variants are
 * selected via MTP_USE_NEON and live in the same translation unit so the host
 * gate harness and the Android build share one source of truth.
 */
#ifndef MTP_KERNELS_H
#define MTP_KERNELS_H

#include <stdint.h>
#include <stddef.h>

#include "mtp_weights.h"

namespace mtp {

// Per-frame phase accumulator the kernels update (thread-local). Set by the
// predictor around PredictFrame; nullptr disables the (negligible) timing.
struct MtpPhaseTiming {
  int64_t quantize_ns = 0;
  int64_t matvec_ns = 0;     // projection SDOT dot products
  int64_t argmax_ns = 0;     // head SDOT dot products
  int64_t attention_ns = 0;
  int64_t norm_ffn_ns = 0;   // RMSNorm + per-head norm + RoPE + SwiGLU
};
void MtpSetPhaseTiming(MtpPhaseTiming* t);

// Per-thread kernel dispatch counters (split-regression diagnostics only;
// one integer add per kernel call, no effect on results). A split region is
// healthy when the worker's delta shows sdot_rows > 0, scalar_rows == 0,
// and quantize_calls == 0 (the caller quantizes once and shares qx).
struct MtpKernelCounters {
  int64_t quantize_calls = 0;  // QuantizeActA8 invocations on this thread
  int64_t sdot_rows = 0;       // rows through the dotprod range kernels
  int64_t scalar_rows = 0;     // rows through scalar reference/fallbacks
};
MtpKernelCounters MtpThreadKernelCounters();

// RAII wall-clock accumulator for a caller-orchestrated kernel region (the
// two-thread split path times regions the plain kernels do not cover).
class MtpPhaseScope {
 public:
  explicit MtpPhaseScope(int64_t MtpPhaseTiming::*field);
  ~MtpPhaseScope();
  MtpPhaseScope(const MtpPhaseScope&) = delete;
  MtpPhaseScope& operator=(const MtpPhaseScope&) = delete;
 private:
  MtpPhaseTiming* t_;
  int64_t MtpPhaseTiming::*field_;
  int64_t t0_;
};

// y = x * rsqrt(mean(x^2) + eps) * w, elementwise over n.
void RmsNorm(float* y, const float* x, const float* w, int n, float eps);

// Per-head RMSNorm in place: x is n_heads * head_dim, norm over head_dim.
void RmsNormPerHead(float* x, const float* w, int n_heads, int head_dim,
                    float eps);

// NeoX RoPE in place: cos/sin hold `half` entries for the current position.
void RoPENeoX(float* x, int n_heads, int head_dim, const float* cos,
              const float* sin);

// Causal GQA attention with an FP32 KV cache.
//   q: [n_heads * head_dim]; k_cache/v_cache: [n_kv_heads * cache * head_dim]
//   (stride kHeadDim between slots); out: [n_heads * head_dim].
// Attends over slots [0, pos] inclusive; scale applied before softmax.
void CausalAttention(float* out, const float* q,
                     const float* k_cache, const float* v_cache,
                     int n_heads, int n_kv_heads, int head_dim, int cache,
                     int pos, float scale);

// y[rows] = W[rows, cols] @ x[cols] (FP32 weights, row-major).
void MatVecF32(float* y, const float* W, const float* x, int rows, int cols);

// y[rows] = dequant(W) @ x with OCTAV blockwise INT4:
//   w[row][col] = q4[row][col] * fp16_scale[row][col / 32].
// q4 is nibble-packed (low nibble = even col), scales fp16 row-major.
void MatVecQ4(float* y, const uint8_t* q4, const uint16_t* scales,
              const float* x, int rows, int cols);

// y[rows] = dequant(W) @ x with per-channel INT8:
//   w[row][col] = q8[row][col] * fp32_scale[row].
// q8 is int8 row-major, scales fp32 per-row.
void MatVecI8(float* y, const int8_t* q8, const float* scales,
              const float* x, int rows, int cols);

// Dynamic A8 (activation) quantization: per-vector absmax -> int8.
// qx[i] = clamp(round(x[i] * 127/amax), -128, 127); returns sx = amax/127.
// Shared by the scalar reference and the SDOT kernel so their activation
// quantization is bit-identical.
float QuantizeActA8(int8_t* qx, const float* x, int n);

// Dynamic-A8 + W8 matvec: y[r] = sx * scale[r] * sum_c q8[r,c] * qx[c].
// Uses ARM SDOT when compiled for dot-product, else the scalar reference.
void MatVecA8(float* y, const int8_t* q8, const float* scales,
              const float* x, int rows, int cols);
int ArgMaxMatVecA8(const int8_t* q8, const float* scales,
                   const float* x, int rows, int cols);

// Scalar reference for the above (identical math, no SDOT). The int32 dot
// accumulation is exact/order-independent, so these MUST match MatVecA8
// bit-for-bit; kept for the correctness self-test.
void MatVecA8Scalar(float* y, const int8_t* q8, const float* scales,
                    const float* x, int rows, int cols);
int ArgMaxMatVecA8Scalar(const int8_t* q8, const float* scales,
                         const float* x, int rows, int cols);

// Row-range kernels backing the two-thread split. The caller quantizes the
// activation once (QuantizeActA8) and hands the shared int8 vector to both
// threads; each thread computes a disjoint output-row range with exactly the
// per-row math MatVecA8 uses, so results are bit-identical to j1 no matter
// where a row is evaluated. No internal phase timing: the orchestrating
// thread owns the region's wall-clock accounting.
void MatVecA8Range(float* y, const int8_t* q8, const float* scales,
                   const int8_t* qx, float sx, int r0, int n_rows, int cols);
// Partial argmax over rows [r0, r0+n_rows); returns the local best index and
// writes its score to *bestv. Ties keep the smallest local index, matching
// the sequential scan.
int ArgMaxA8Range(const int8_t* q8, const float* scales, const int8_t* qx,
                  float sx, int r0, int n_rows, int cols, float* bestv);

// Dynamic-A8 + OCTAV blockwise W4 matvec:
//   y[r] = sx * sum_b s[r][b] * (int32 sum_c q4[r][c] * qx[c]),
// with the same nibble/fp16-scale format MatVecQ4 reads and sx from
// QuantizeActA8. The int32 block dot is exact, so the SDOT kernel (which
// unpacks the two's-complement nibbles into NEON registers — never into an
// int8 shadow matrix) matches the scalar reference bit-for-bit.
void MatVecQ4A8(float* y, const uint8_t* q4, const uint16_t* scales,
                const float* x, int rows, int cols);
int ArgMaxMatVecQ4A8(const uint8_t* q4, const uint16_t* scales,
                     const float* x, int rows, int cols);

// Scalar reference for the above (identical math, no SDOT); kept for the
// correctness self-test.
void MatVecQ4A8Scalar(float* y, const uint8_t* q4, const uint16_t* scales,
                      const float* x, int rows, int cols);
int ArgMaxMatVecQ4A8Scalar(const uint8_t* q4, const uint16_t* scales,
                           const float* x, int rows, int cols);

// Row-range kernels backing the two-thread W4 split; same contract as
// MatVecA8Range/ArgMaxA8Range (caller quantizes once, disjoint output rows,
// no internal phase timing).
void MatVecQ4A8Range(float* y, const uint8_t* q4, const uint16_t* scales,
                     const int8_t* qx, float sx, int r0, int n_rows, int cols);
int ArgMaxQ4A8Range(const uint8_t* q4, const uint16_t* scales,
                    const int8_t* qx, float sx, int r0, int n_rows, int cols,
                    float* bestv);

// argmax of W @ x without materializing logits (ties -> smallest index).
int ArgMaxMatVecF32(const float* W, const float* x, int rows, int cols);
int ArgMaxMatVecQ4(const uint8_t* q4, const uint16_t* scales,
                   const float* x, int rows, int cols);
int ArgMaxMatVecI8(const int8_t* q8, const float* scales,
                   const float* x, int rows, int cols);

// y[i] = silu(x[i]) * x[i + n] for i in [0, n); x holds [gate | up]
// contiguously and the result is stored back into x[0..n-1]. tmp >= n floats.
void SwiGLU(float* gate_up, float* tmp, int n);

// Embedding row lookup; q4 variant dequantizes the row.
void EmbedRowF32(float* dst, const float* table, int row, int cols);
void EmbedRowQ4(float* dst, const uint8_t* q4, const uint16_t* scales,
                int row, int cols);
void EmbedRowI8(float* dst, const int8_t* q8, const float* scales,
                int row, int cols);

// fp16 -> fp32 (exact; the packed scales are IEEE binary16).
inline float Fp16ToF32(uint16_t h) {
  uint32_t sign = (uint32_t)(h & 0x8000u) << 16;
  uint32_t em = h & 0x7FFFu;
  uint32_t bits;
  if (em >= 0x7C00u) {
    bits = sign | 0x7F800000u | ((em & 0x03FFu) << 13);
  } else if (em >= 0x0400u) {
    bits = sign | ((em + (127u - 15u) * 1024u) << 13);
  } else if (em == 0) {
    bits = sign;
  } else {
    int shift = 0;
    uint32_t m = em;
    while (!(m & 0x0400u)) { m <<= 1; shift++; }
    bits = sign | ((uint32_t)(127 - 15 - shift) << 23) | ((m & 0x03FFu) << 13);
  }
  float f;
  __builtin_memcpy(&f, &bits, sizeof(f));
  return f;
}

inline int NibbleAt(const uint8_t* q4, size_t idx) {
  uint8_t byte = q4[idx >> 1];
  int nib = (idx & 1) ? (byte >> 4) : (byte & 0x0F);
  return nib >= 8 ? nib - 16 : nib;
}

}  // namespace mtp

#endif  // MTP_KERNELS_H
