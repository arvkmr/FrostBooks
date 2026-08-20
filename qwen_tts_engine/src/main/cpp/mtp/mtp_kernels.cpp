/*
 * mtp_kernels.cpp - Code Predictor compute kernels.
 *
 * Portable FP32/Q4 scalar reference plus ARM64 NEON variants for the hot
 * FP32 path (GEMV, norms, attention, SwiGLU, RoPE). NEON is selected
 * automatically on AArch64; everything else falls back to scalar.
 */
#include "mtp_kernels.h"

#include <chrono>
#include <math.h>
#include <string.h>

#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#define MTP_NEON 1
#else
#define MTP_NEON 0
#endif

namespace mtp {

namespace {
thread_local MtpPhaseTiming* g_timing = nullptr;

// Per-thread dispatch counters for the J2 split diagnostics.
thread_local MtpKernelCounters g_kc;

inline int64_t NowNs() {
  return std::chrono::duration_cast<std::chrono::nanoseconds>(
             std::chrono::steady_clock::now().time_since_epoch())
      .count();
}

// RAII scoped accumulator; zero-cost when g_timing is null.
struct ScopedPhaseTimer {
  MtpPhaseTiming* t;
  int64_t MtpPhaseTiming::*field;
  int64_t t0;
  ScopedPhaseTimer(int64_t MtpPhaseTiming::*f)
      : t(g_timing), field(f), t0(t ? NowNs() : 0) {}
  ~ScopedPhaseTimer() {
    if (t) t->*field += NowNs() - t0;
  }
};

// Exact fp16 -> fp32 expansion of one row of block scales. Both the W4-A8
// scalar reference and the SDOT kernel expand through this helper, so their
// scale values (and hence their fp32 accumulation order) are identical by
// construction.
inline void ExpandScaleRow(float* dst, const uint16_t* src, int blocks) {
#if MTP_NEON && defined(__aarch64__)
  int b = 0;
  for (; b + 7 < blocks; b += 8) {
    uint16x8_t h = vld1q_u16(src + b);
    vst1q_f32(dst + b, vcvt_f32_f16(vreinterpret_f16_u16(vget_low_u16(h))));
    vst1q_f32(dst + b + 4, vcvt_f32_f16(vreinterpret_f16_u16(vget_high_u16(h))));
  }
  for (; b < blocks; b++) dst[b] = Fp16ToF32(src[b]);
#else
  for (int b = 0; b < blocks; b++) dst[b] = Fp16ToF32(src[b]);
#endif
}
}  // namespace

MtpKernelCounters MtpThreadKernelCounters() { return g_kc; }

void MtpSetPhaseTiming(MtpPhaseTiming* t) { g_timing = t; }

MtpPhaseScope::MtpPhaseScope(int64_t MtpPhaseTiming::*field)
    : t_(g_timing), field_(field), t0_(t_ ? NowNs() : 0) {}

MtpPhaseScope::~MtpPhaseScope() {
  if (t_) t_->*field_ += NowNs() - t0_;
}

void RmsNorm(float* y, const float* x, const float* w, int n, float eps) {
  ScopedPhaseTimer _t(&MtpPhaseTiming::norm_ffn_ns);
#if MTP_NEON
  float32x4_t sum4 = vdupq_n_f32(0.0f);
  int i = 0;
  for (; i + 3 < n; i += 4) {
    float32x4_t xv = vld1q_f32(x + i);
    sum4 = vfmaq_f32(sum4, xv, xv);
  }
  float sum = vaddvq_f32(sum4);
  for (; i < n; i++) sum += x[i] * x[i];
  float inv = 1.0f / sqrtf(sum / (float)n + eps);
  float32x4_t inv4 = vdupq_n_f32(inv);
  for (i = 0; i + 3 < n; i += 4) {
    float32x4_t xv = vld1q_f32(x + i);
    float32x4_t wv = vld1q_f32(w + i);
    vst1q_f32(y + i, vmulq_f32(vmulq_f32(xv, inv4), wv));
  }
  for (; i < n; i++) y[i] = x[i] * inv * w[i];
#else
  float sum = 0.0f;
  for (int i = 0; i < n; i++) sum += x[i] * x[i];
  float inv = 1.0f / sqrtf(sum / (float)n + eps);
  for (int i = 0; i < n; i++) y[i] = x[i] * inv * w[i];
#endif
}

void RmsNormPerHead(float* x, const float* w, int n_heads, int head_dim,
                    float eps) {
  ScopedPhaseTimer _t(&MtpPhaseTiming::norm_ffn_ns);
  for (int h = 0; h < n_heads; h++) {
    float* xh = x + h * head_dim;
#if MTP_NEON
    float32x4_t sum4 = vdupq_n_f32(0.0f);
    int i = 0;
    for (; i + 3 < head_dim; i += 4) {
      float32x4_t xv = vld1q_f32(xh + i);
      sum4 = vfmaq_f32(sum4, xv, xv);
    }
    float sum = vaddvq_f32(sum4);
    for (; i < head_dim; i++) sum += xh[i] * xh[i];
    float inv = 1.0f / sqrtf(sum / (float)head_dim + eps);
    float32x4_t inv4 = vdupq_n_f32(inv);
    for (i = 0; i + 3 < head_dim; i += 4) {
      float32x4_t xv = vld1q_f32(xh + i);
      float32x4_t wv = vld1q_f32(w + i);
      vst1q_f32(xh + i, vmulq_f32(vmulq_f32(xv, inv4), wv));
    }
    for (; i < head_dim; i++) xh[i] = xh[i] * inv * w[i];
#else
    float sum = 0.0f;
    for (int i = 0; i < head_dim; i++) sum += xh[i] * xh[i];
    float inv = 1.0f / sqrtf(sum / (float)head_dim + eps);
    for (int i = 0; i < head_dim; i++) xh[i] = xh[i] * inv * w[i];
#endif
  }
}

void RoPENeoX(float* x, int n_heads, int head_dim, const float* cos,
              const float* sin) {
  ScopedPhaseTimer _t(&MtpPhaseTiming::norm_ffn_ns);
  int half = head_dim / 2;
  for (int h = 0; h < n_heads; h++) {
    float* xh = x + h * head_dim;
#if MTP_NEON
    int i = 0;
    for (; i + 3 < half; i += 4) {
      float32x4_t x1 = vld1q_f32(xh + i);
      float32x4_t x2 = vld1q_f32(xh + i + half);
      float32x4_t c = vld1q_f32(cos + i);
      float32x4_t s = vld1q_f32(sin + i);
      vst1q_f32(xh + i, vsubq_f32(vmulq_f32(x1, c), vmulq_f32(x2, s)));
      vst1q_f32(xh + i + half,
                vaddq_f32(vmulq_f32(x2, c), vmulq_f32(x1, s)));
    }
    for (; i < half; i++) {
      float x1 = xh[i], x2 = xh[i + half];
      xh[i] = x1 * cos[i] - x2 * sin[i];
      xh[i + half] = x2 * cos[i] + x1 * sin[i];
    }
#else
    for (int i = 0; i < half; i++) {
      float x1 = xh[i], x2 = xh[i + half];
      xh[i] = x1 * cos[i] - x2 * sin[i];
      xh[i + half] = x2 * cos[i] + x1 * sin[i];
    }
#endif
  }
}

void CausalAttention(float* out, const float* q,
                     const float* k_cache, const float* v_cache,
                     int n_heads, int n_kv_heads, int head_dim, int cache,
                     int pos, float scale) {
  ScopedPhaseTimer _t(&MtpPhaseTiming::attention_ns);
  int kv_head = 0;
  for (int h = 0; h < n_heads; h++) {
    if (h > 0 && h % (n_heads / n_kv_heads) == 0) kv_head++;
    const float* qh = q + h * head_dim;
    const float* kh = k_cache + kv_head * cache * head_dim;
    const float* vh = v_cache + kv_head * cache * head_dim;
    float maxv = -INFINITY;
    float scores[16];
    for (int j = 0; j <= pos; j++) {
      const float* kj = kh + j * head_dim;
#if MTP_NEON
      float32x4_t s4 = vdupq_n_f32(0.0f);
      int d = 0;
      for (; d + 3 < head_dim; d += 4) {
        s4 = vfmaq_f32(s4, vld1q_f32(qh + d), vld1q_f32(kj + d));
      }
      float s = vaddvq_f32(s4);
      for (; d < head_dim; d++) s += qh[d] * kj[d];
#else
      float s = 0.0f;
      for (int d = 0; d < head_dim; d++) s += qh[d] * kj[d];
#endif
      s *= scale;
      scores[j] = s;
      if (s > maxv) maxv = s;
    }
    float sum = 0.0f;
    for (int j = 0; j <= pos; j++) {
      scores[j] = expf(scores[j] - maxv);
      sum += scores[j];
    }
    float inv = 1.0f / sum;
    float* outh = out + h * head_dim;
    memset(outh, 0, head_dim * sizeof(float));
    for (int j = 0; j <= pos; j++) {
      const float* vj = vh + j * head_dim;
      float p = scores[j] * inv;
#if MTP_NEON
      int d = 0;
      for (; d + 3 < head_dim; d += 4) {
        float32x4_t ov = vld1q_f32(outh + d);
        ov = vfmaq_f32(ov, vld1q_f32(vj + d), vdupq_n_f32(p));
        vst1q_f32(outh + d, ov);
      }
      for (; d < head_dim; d++) outh[d] += p * vj[d];
#else
      for (int d = 0; d < head_dim; d++) outh[d] += p * vj[d];
#endif
    }
  }
}

void MatVecF32(float* y, const float* W, const float* x, int rows, int cols) {
#if MTP_NEON
  for (int r = 0; r < rows; r++) {
    const float* wr = W + (size_t)r * cols;
    float32x4_t a0 = vdupq_n_f32(0.0f), a1 = vdupq_n_f32(0.0f);
    float32x4_t a2 = vdupq_n_f32(0.0f), a3 = vdupq_n_f32(0.0f);
    int c = 0;
    for (; c + 15 < cols; c += 16) {
      a0 = vfmaq_f32(a0, vld1q_f32(wr + c), vld1q_f32(x + c));
      a1 = vfmaq_f32(a1, vld1q_f32(wr + c + 4), vld1q_f32(x + c + 4));
      a2 = vfmaq_f32(a2, vld1q_f32(wr + c + 8), vld1q_f32(x + c + 8));
      a3 = vfmaq_f32(a3, vld1q_f32(wr + c + 12), vld1q_f32(x + c + 12));
    }
    float32x4_t s4 = vaddq_f32(vaddq_f32(a0, a1), vaddq_f32(a2, a3));
    float acc = vaddvq_f32(s4);
    for (; c < cols; c++) acc += wr[c] * x[c];
    y[r] = acc;
  }
#else
  for (int r = 0; r < rows; r++) {
    const float* wr = W + (size_t)r * cols;
    float acc = 0.0f;
    for (int c = 0; c < cols; c++) acc += wr[c] * x[c];
    y[r] = acc;
  }
#endif
}

void MatVecQ4(float* y, const uint8_t* q4, const uint16_t* scales,
              const float* x, int rows, int cols) {
  int blocks = cols / kBlock;
  for (int r = 0; r < rows; r++) {
    const uint8_t* qr = q4 + (size_t)r * cols / 2;
    const uint16_t* sr = scales + (size_t)r * blocks;
    const float* xr = x;
    float acc = 0.0f;
    for (int b = 0; b < blocks; b++) {
      float s = Fp16ToF32(sr[b]);
      for (int i = 0; i < kBlock; i++) {
        int v = NibbleAt(qr, (size_t)b * kBlock + i);
        acc += (float)v * s * xr[i];
      }
      xr += kBlock;
    }
    y[r] = acc;
  }
}

void MatVecI8(float* y, const int8_t* q8, const float* scales,
              const float* x, int rows, int cols) {
#if MTP_NEON
  for (int r = 0; r < rows; r++) {
    const int8_t* qr = q8 + (size_t)r * cols;
    float32x4_t a0 = vdupq_n_f32(0.0f), a1 = vdupq_n_f32(0.0f);
    float32x4_t a2 = vdupq_n_f32(0.0f), a3 = vdupq_n_f32(0.0f);
    int c = 0;
    for (; c + 15 < cols; c += 16) {
      int8x16_t qv = vld1q_s8(qr + c);
      int16x8_t ql = vmovl_s8(vget_low_s8(qv));
      int16x8_t qh = vmovl_s8(vget_high_s8(qv));
      float32x4_t f0 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(ql)));
      float32x4_t f1 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(ql)));
      float32x4_t f2 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(qh)));
      float32x4_t f3 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(qh)));
      a0 = vfmaq_f32(a0, f0, vld1q_f32(x + c));
      a1 = vfmaq_f32(a1, f1, vld1q_f32(x + c + 4));
      a2 = vfmaq_f32(a2, f2, vld1q_f32(x + c + 8));
      a3 = vfmaq_f32(a3, f3, vld1q_f32(x + c + 12));
    }
    float32x4_t s4 = vaddq_f32(vaddq_f32(a0, a1), vaddq_f32(a2, a3));
    float acc = vaddvq_f32(s4);
    for (; c < cols; c++) acc += (float)qr[c] * x[c];
    y[r] = acc * scales[r];
  }
#else
  for (int r = 0; r < rows; r++) {
    const int8_t* qr = q8 + (size_t)r * cols;
    float acc = 0.0f;
    for (int c = 0; c < cols; c++) acc += (float)qr[c] * x[c];
    y[r] = acc * scales[r];
  }
#endif
}

int ArgMaxMatVecF32(const float* W, const float* x, int rows, int cols) {
#if MTP_NEON
  int best = 0;
  float bestv = -INFINITY;
  for (int r = 0; r < rows; r++) {
    const float* wr = W + (size_t)r * cols;
    float32x4_t a0 = vdupq_n_f32(0.0f), a1 = vdupq_n_f32(0.0f);
    float32x4_t a2 = vdupq_n_f32(0.0f), a3 = vdupq_n_f32(0.0f);
    int c = 0;
    for (; c + 15 < cols; c += 16) {
      a0 = vfmaq_f32(a0, vld1q_f32(wr + c), vld1q_f32(x + c));
      a1 = vfmaq_f32(a1, vld1q_f32(wr + c + 4), vld1q_f32(x + c + 4));
      a2 = vfmaq_f32(a2, vld1q_f32(wr + c + 8), vld1q_f32(x + c + 8));
      a3 = vfmaq_f32(a3, vld1q_f32(wr + c + 12), vld1q_f32(x + c + 12));
    }
    float32x4_t s4 = vaddq_f32(vaddq_f32(a0, a1), vaddq_f32(a2, a3));
    float acc = vaddvq_f32(s4);
    for (; c < cols; c++) acc += wr[c] * x[c];
    if (acc > bestv) { bestv = acc; best = r; }
  }
  return best;
#else
  int best = 0;
  float bestv = -INFINITY;
  for (int r = 0; r < rows; r++) {
    const float* wr = W + (size_t)r * cols;
    float acc = 0.0f;
    for (int c = 0; c < cols; c++) acc += wr[c] * x[c];
    if (acc > bestv) { bestv = acc; best = r; }
  }
  return best;
#endif
}

int ArgMaxMatVecQ4(const uint8_t* q4, const uint16_t* scales,
                   const float* x, int rows, int cols) {
  int blocks = cols / kBlock;
  int best = 0;
  float bestv = -INFINITY;
  for (int r = 0; r < rows; r++) {
    const uint8_t* qr = q4 + (size_t)r * cols / 2;
    const uint16_t* sr = scales + (size_t)r * blocks;
    const float* xr = x;
    float acc = 0.0f;
    for (int b = 0; b < blocks; b++) {
      float s = Fp16ToF32(sr[b]);
      for (int i = 0; i < kBlock; i++) {
        int v = NibbleAt(qr, (size_t)b * kBlock + i);
        acc += (float)v * s * xr[i];
      }
      xr += kBlock;
    }
    if (acc > bestv) { bestv = acc; best = r; }
  }
  return best;
}

int ArgMaxMatVecI8(const int8_t* q8, const float* scales,
                   const float* x, int rows, int cols) {
  int best = 0;
  float bestv = -INFINITY;
#if MTP_NEON
  for (int r = 0; r < rows; r++) {
    const int8_t* qr = q8 + (size_t)r * cols;
    float32x4_t a0 = vdupq_n_f32(0.0f), a1 = vdupq_n_f32(0.0f);
    float32x4_t a2 = vdupq_n_f32(0.0f), a3 = vdupq_n_f32(0.0f);
    int c = 0;
    for (; c + 15 < cols; c += 16) {
      int8x16_t qv = vld1q_s8(qr + c);
      int16x8_t ql = vmovl_s8(vget_low_s8(qv));
      int16x8_t qh = vmovl_s8(vget_high_s8(qv));
      float32x4_t f0 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(ql)));
      float32x4_t f1 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(ql)));
      float32x4_t f2 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(qh)));
      float32x4_t f3 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(qh)));
      a0 = vfmaq_f32(a0, f0, vld1q_f32(x + c));
      a1 = vfmaq_f32(a1, f1, vld1q_f32(x + c + 4));
      a2 = vfmaq_f32(a2, f2, vld1q_f32(x + c + 8));
      a3 = vfmaq_f32(a3, f3, vld1q_f32(x + c + 12));
    }
    float32x4_t s4 = vaddq_f32(vaddq_f32(a0, a1), vaddq_f32(a2, a3));
    float acc = vaddvq_f32(s4);
    for (; c < cols; c++) acc += (float)qr[c] * x[c];
    acc *= scales[r];
    if (acc > bestv) { bestv = acc; best = r; }
  }
#else
  for (int r = 0; r < rows; r++) {
    const int8_t* qr = q8 + (size_t)r * cols;
    float acc = 0.0f;
    for (int c = 0; c < cols; c++) acc += (float)qr[c] * x[c];
    acc *= scales[r];
    if (acc > bestv) { bestv = acc; best = r; }
  }
#endif
  return best;
}

float QuantizeActA8(int8_t* qx, const float* x, int n) {
  g_kc.quantize_calls++;
  float amax = 0.0f;
  for (int i = 0; i < n; i++) {
    float a = fabsf(x[i]);
    if (a > amax) amax = a;
  }
  if (amax == 0.0f) {
    memset(qx, 0, (size_t)n);
    return 0.0f;
  }
  float inv = 127.0f / amax;
  for (int i = 0; i < n; i++) {
    int v = (int)lrintf(x[i] * inv);
    qx[i] = (int8_t)(v > 127 ? 127 : (v < -128 ? -128 : v));
  }
  return amax / 127.0f;
}

void MatVecA8Scalar(float* y, const int8_t* q8, const float* scales,
                    const float* x, int rows, int cols) {
  g_kc.scalar_rows += rows;
  int8_t qx[kIntermediate];  // cols <= kIntermediate (3072)
  float sx = QuantizeActA8(qx, x, cols);
  for (int r = 0; r < rows; r++) {
    const int8_t* qr = q8 + (size_t)r * cols;
    int32_t acc = 0;
    for (int c = 0; c < cols; c++) acc += (int32_t)qr[c] * qx[c];
    y[r] = (float)acc * scales[r] * sx;
  }
}

int ArgMaxMatVecA8Scalar(const int8_t* q8, const float* scales,
                         const float* x, int rows, int cols) {
  g_kc.scalar_rows += rows;
  int8_t qx[kIntermediate];
  float sx = QuantizeActA8(qx, x, cols);
  int best = 0;
  float bestv = -INFINITY;
  for (int r = 0; r < rows; r++) {
    const int8_t* qr = q8 + (size_t)r * cols;
    int32_t acc = 0;
    for (int c = 0; c < cols; c++) acc += (int32_t)qr[c] * qx[c];
    float v = (float)acc * scales[r] * sx;
    if (v > bestv) { bestv = v; best = r; }
  }
  return best;
}

void MatVecQ4A8Scalar(float* y, const uint8_t* q4, const uint16_t* scales,
                      const float* x, int rows, int cols) {
  g_kc.scalar_rows += rows;
  int8_t qx[kIntermediate];
  float sx = QuantizeActA8(qx, x, cols);
  const int blocks = cols / kBlock;
  float sf[kIntermediate / kBlock];
  for (int r = 0; r < rows; r++) {
    const uint8_t* qr = q4 + (size_t)r * cols / 2;
    const uint16_t* sr = scales + (size_t)r * blocks;
    ExpandScaleRow(sf, sr, blocks);
    float acc = 0.0f;
    for (int b = 0; b < blocks; b++) {
      int32_t dot = 0;
      for (int i = 0; i < kBlock; i++) {
        dot += (int32_t)NibbleAt(qr, (size_t)b * kBlock + i) *
               qx[b * kBlock + i];
      }
      acc += (float)dot * sf[b];
    }
    y[r] = acc * sx;
  }
}

int ArgMaxMatVecQ4A8Scalar(const uint8_t* q4, const uint16_t* scales,
                           const float* x, int rows, int cols) {
  g_kc.scalar_rows += rows;
  int8_t qx[kIntermediate];
  float sx = QuantizeActA8(qx, x, cols);
  const int blocks = cols / kBlock;
  float sf[kIntermediate / kBlock];
  int best = 0;
  float bestv = -INFINITY;
  for (int r = 0; r < rows; r++) {
    const uint8_t* qr = q4 + (size_t)r * cols / 2;
    const uint16_t* sr = scales + (size_t)r * blocks;
    ExpandScaleRow(sf, sr, blocks);
    float acc = 0.0f;
    for (int b = 0; b < blocks; b++) {
      int32_t dot = 0;
      for (int i = 0; i < kBlock; i++) {
        dot += (int32_t)NibbleAt(qr, (size_t)b * kBlock + i) *
               qx[b * kBlock + i];
      }
      acc += (float)dot * sf[b];
    }
    float v = acc * sx;
    if (v > bestv) { bestv = v; best = r; }
  }
  return best;
}

#if MTP_NEON && defined(__ARM_FEATURE_DOTPROD)
void MatVecA8Range(float* y, const int8_t* q8, const float* scales,
                   const int8_t* qx, float sx, int r0, int n_rows, int cols) {
  g_kc.sdot_rows += n_rows;
  int r = r0;
  const int rend = r0 + n_rows;
  for (; r + 1 < rend; r += 2) {
    const int8_t* w0 = q8 + (size_t)r * cols;
    const int8_t* w1 = q8 + (size_t)(r + 1) * cols;
    int32x4_t a0 = vdupq_n_s32(0), a1 = vdupq_n_s32(0);
    int c = 0;
    for (; c + 15 < cols; c += 16) {
      int8x16_t xv = vld1q_s8(qx + c);
      a0 = vdotq_s32(a0, vld1q_s8(w0 + c), xv);
      a1 = vdotq_s32(a1, vld1q_s8(w1 + c), xv);
    }
    int32_t s0 = vaddvq_s32(a0), s1 = vaddvq_s32(a1);
    for (; c < cols; c++) {
      s0 += (int32_t)w0[c] * qx[c];
      s1 += (int32_t)w1[c] * qx[c];
    }
    y[r]     = (float)s0 * scales[r] * sx;
    y[r + 1] = (float)s1 * scales[r + 1] * sx;
  }
  if (r < rend) {
    const int8_t* w0 = q8 + (size_t)r * cols;
    int32x4_t a0 = vdupq_n_s32(0);
    int c = 0;
    for (; c + 15 < cols; c += 16)
      a0 = vdotq_s32(a0, vld1q_s8(w0 + c), vld1q_s8(qx + c));
    int32_t s0 = vaddvq_s32(a0);
    for (; c < cols; c++) s0 += (int32_t)w0[c] * qx[c];
    y[r] = (float)s0 * scales[r] * sx;
  }
}

int ArgMaxA8Range(const int8_t* q8, const float* scales, const int8_t* qx,
                  float sx, int r0, int n_rows, int cols, float* bestv) {
  g_kc.sdot_rows += n_rows;
  int best = r0;
  float bv = -INFINITY;
  int r = r0;
  const int rend = r0 + n_rows;
  for (; r + 1 < rend; r += 2) {
    const int8_t* w0 = q8 + (size_t)r * cols;
    const int8_t* w1 = q8 + (size_t)(r + 1) * cols;
    int32x4_t a0 = vdupq_n_s32(0), a1 = vdupq_n_s32(0);
    int c = 0;
    for (; c + 15 < cols; c += 16) {
      int8x16_t xv = vld1q_s8(qx + c);
      a0 = vdotq_s32(a0, vld1q_s8(w0 + c), xv);
      a1 = vdotq_s32(a1, vld1q_s8(w1 + c), xv);
    }
    int32_t s0 = vaddvq_s32(a0), s1 = vaddvq_s32(a1);
    for (; c < cols; c++) {
      s0 += (int32_t)w0[c] * qx[c];
      s1 += (int32_t)w1[c] * qx[c];
    }
    float v0 = (float)s0 * scales[r] * sx;
    if (v0 > bv) { bv = v0; best = r; }
    float v1 = (float)s1 * scales[r + 1] * sx;
    if (v1 > bv) { bv = v1; best = r + 1; }
  }
  if (r < rend) {
    const int8_t* w0 = q8 + (size_t)r * cols;
    int32x4_t a0 = vdupq_n_s32(0);
    int c = 0;
    for (; c + 15 < cols; c += 16)
      a0 = vdotq_s32(a0, vld1q_s8(w0 + c), vld1q_s8(qx + c));
    int32_t s0 = vaddvq_s32(a0);
    for (; c < cols; c++) s0 += (int32_t)w0[c] * qx[c];
    float v0 = (float)s0 * scales[r] * sx;
    if (v0 > bv) { bv = v0; best = r; }
  }
  *bestv = bv;
  return best;
}

// W4 dynamic-A8 row-range kernels. One block (32 columns) is 16 packed
// bytes; the two's-complement nibbles are sign-extended into NEON registers
// (shl #4 / sshr #4), re-interleaved (vzip) so lanes match consecutive
// activation columns, and fed straight into SDOT — the int4 matrix is never
// expanded to int8 in memory. The per-block int32 dot is exact and the fp32
// accumulation follows the scalar reference's order (ExpandScaleRow plus one
// fma per block), so results are bit-for-bit equal to MatVecQ4A8Scalar.
void MatVecQ4A8Range(float* y, const uint8_t* q4, const uint16_t* scales,
                     const int8_t* qx, float sx, int r0, int n_rows, int cols) {
  g_kc.sdot_rows += n_rows;
  const int blocks = cols / kBlock;
  float sf[kIntermediate / kBlock];
  for (int r = r0; r < r0 + n_rows; r++) {
    const uint8_t* qr = q4 + (size_t)r * cols / 2;
    const uint16_t* sr = scales + (size_t)r * blocks;
    ExpandScaleRow(sf, sr, blocks);
    const int8_t* xr = qx;
    float acc = 0.0f;
    for (int b = 0; b < blocks; b++) {
      // Packed layout: byte j holds col 2j (low nibble) and col 2j+1 (high),
      // so after sign extension `lo` spans the even and `hi` the odd columns;
      // vzip restores consecutive column order against the qx loads.
      uint8x16_t pk = vld1q_u8(qr + (size_t)b * 16);
      int8x16_t lo = vshrq_n_s8(
          vshlq_n_s8((int8x16_t)vandq_u8(pk, vdupq_n_u8(0x0F)), 4), 4);
      int8x16_t hi = vshrq_n_s8(
          vshlq_n_s8((int8x16_t)vshrq_n_u8(pk, 4), 4), 4);
      int8x16_t w0 = vzip1q_s8(lo, hi);
      int8x16_t w1 = vzip2q_s8(lo, hi);
      int32x4_t a = vdupq_n_s32(0);
      a = vdotq_s32(a, w0, vld1q_s8(xr));
      a = vdotq_s32(a, w1, vld1q_s8(xr + 16));
      xr += kBlock;
      acc += (float)vaddvq_s32(a) * sf[b];
    }
    y[r] = acc * sx;
  }
}

int ArgMaxQ4A8Range(const uint8_t* q4, const uint16_t* scales,
                    const int8_t* qx, float sx, int r0, int n_rows, int cols,
                    float* bestv) {
  g_kc.sdot_rows += n_rows;
  const int blocks = cols / kBlock;
  float sf[kIntermediate / kBlock];
  int best = r0;
  float bv = -INFINITY;
  for (int r = r0; r < r0 + n_rows; r++) {
    const uint8_t* qr = q4 + (size_t)r * cols / 2;
    const uint16_t* sr = scales + (size_t)r * blocks;
    ExpandScaleRow(sf, sr, blocks);
    const int8_t* xr = qx;
    float acc = 0.0f;
    for (int b = 0; b < blocks; b++) {
      uint8x16_t pk = vld1q_u8(qr + (size_t)b * 16);
      int8x16_t lo = vshrq_n_s8(
          vshlq_n_s8((int8x16_t)vandq_u8(pk, vdupq_n_u8(0x0F)), 4), 4);
      int8x16_t hi = vshrq_n_s8(
          vshlq_n_s8((int8x16_t)vshrq_n_u8(pk, 4), 4), 4);
      int8x16_t w0 = vzip1q_s8(lo, hi);
      int8x16_t w1 = vzip2q_s8(lo, hi);
      int32x4_t a = vdupq_n_s32(0);
      a = vdotq_s32(a, w0, vld1q_s8(xr));
      a = vdotq_s32(a, w1, vld1q_s8(xr + 16));
      xr += kBlock;
      acc += (float)vaddvq_s32(a) * sf[b];
    }
    float v = acc * sx;
    if (v > bv) { bv = v; best = r; }
  }
  *bestv = bv;
  return best;
}
#else
void MatVecA8Range(float* y, const int8_t* q8, const float* scales,
                   const int8_t* qx, float sx, int r0, int n_rows, int cols) {
  g_kc.scalar_rows += n_rows;
  for (int r = r0; r < r0 + n_rows; r++) {
    const int8_t* qr = q8 + (size_t)r * cols;
    int32_t acc = 0;
    for (int c = 0; c < cols; c++) acc += (int32_t)qr[c] * qx[c];
    y[r] = (float)acc * scales[r] * sx;
  }
}

int ArgMaxA8Range(const int8_t* q8, const float* scales, const int8_t* qx,
                  float sx, int r0, int n_rows, int cols, float* bestv) {
  g_kc.scalar_rows += n_rows;
  int best = r0;
  float bv = -INFINITY;
  for (int r = r0; r < r0 + n_rows; r++) {
    const int8_t* qr = q8 + (size_t)r * cols;
    int32_t acc = 0;
    for (int c = 0; c < cols; c++) acc += (int32_t)qr[c] * qx[c];
    float v = (float)acc * scales[r] * sx;
    if (v > bv) { bv = v; best = r; }
  }
  *bestv = bv;
  return best;
}

// Scalar fallbacks (identical math to the dotprod branch, no SDOT).
void MatVecQ4A8Range(float* y, const uint8_t* q4, const uint16_t* scales,
                     const int8_t* qx, float sx, int r0, int n_rows, int cols) {
  g_kc.scalar_rows += n_rows;
  const int blocks = cols / kBlock;
  float sf[kIntermediate / kBlock];
  for (int r = r0; r < r0 + n_rows; r++) {
    const uint8_t* qr = q4 + (size_t)r * cols / 2;
    const uint16_t* sr = scales + (size_t)r * blocks;
    ExpandScaleRow(sf, sr, blocks);
    float acc = 0.0f;
    for (int b = 0; b < blocks; b++) {
      int32_t dot = 0;
      for (int i = 0; i < kBlock; i++) {
        dot += (int32_t)NibbleAt(qr, (size_t)b * kBlock + i) *
               qx[b * kBlock + i];
      }
      acc += (float)dot * sf[b];
    }
    y[r] = acc * sx;
  }
}

int ArgMaxQ4A8Range(const uint8_t* q4, const uint16_t* scales,
                    const int8_t* qx, float sx, int r0, int n_rows, int cols,
                    float* bestv) {
  g_kc.scalar_rows += n_rows;
  const int blocks = cols / kBlock;
  float sf[kIntermediate / kBlock];
  int best = r0;
  float bv = -INFINITY;
  for (int r = r0; r < r0 + n_rows; r++) {
    const uint8_t* qr = q4 + (size_t)r * cols / 2;
    const uint16_t* sr = scales + (size_t)r * blocks;
    ExpandScaleRow(sf, sr, blocks);
    float acc = 0.0f;
    for (int b = 0; b < blocks; b++) {
      int32_t dot = 0;
      for (int i = 0; i < kBlock; i++) {
        dot += (int32_t)NibbleAt(qr, (size_t)b * kBlock + i) *
               qx[b * kBlock + i];
      }
      acc += (float)dot * sf[b];
    }
    float v = acc * sx;
    if (v > bv) { bv = v; best = r; }
  }
  *bestv = bv;
  return best;
}
#endif  // MTP_NEON && __ARM_FEATURE_DOTPROD

void MatVecA8(float* y, const int8_t* q8, const float* scales,
              const float* x, int rows, int cols) {
  int8_t qx[kIntermediate];
  float sx;
  {
    ScopedPhaseTimer _t(&MtpPhaseTiming::quantize_ns);
    sx = QuantizeActA8(qx, x, cols);
  }
  ScopedPhaseTimer _t(&MtpPhaseTiming::matvec_ns);
  MatVecA8Range(y, q8, scales, qx, sx, 0, rows, cols);
}

int ArgMaxMatVecA8(const int8_t* q8, const float* scales,
                   const float* x, int rows, int cols) {
  int8_t qx[kIntermediate];
  float sx;
  {
    ScopedPhaseTimer _t(&MtpPhaseTiming::quantize_ns);
    sx = QuantizeActA8(qx, x, cols);
  }
  ScopedPhaseTimer _t(&MtpPhaseTiming::argmax_ns);
  float bestv;
  return ArgMaxA8Range(q8, scales, qx, sx, 0, rows, cols, &bestv);
}

void MatVecQ4A8(float* y, const uint8_t* q4, const uint16_t* scales,
                const float* x, int rows, int cols) {
  int8_t qx[kIntermediate];
  float sx;
  {
    ScopedPhaseTimer _t(&MtpPhaseTiming::quantize_ns);
    sx = QuantizeActA8(qx, x, cols);
  }
  ScopedPhaseTimer _t(&MtpPhaseTiming::matvec_ns);
  MatVecQ4A8Range(y, q4, scales, qx, sx, 0, rows, cols);
}

int ArgMaxMatVecQ4A8(const uint8_t* q4, const uint16_t* scales,
                     const float* x, int rows, int cols) {
  int8_t qx[kIntermediate];
  float sx;
  {
    ScopedPhaseTimer _t(&MtpPhaseTiming::quantize_ns);
    sx = QuantizeActA8(qx, x, cols);
  }
  ScopedPhaseTimer _t(&MtpPhaseTiming::argmax_ns);
  float bestv;
  return ArgMaxQ4A8Range(q4, scales, qx, sx, 0, rows, cols, &bestv);
}

void SwiGLU(float* gate_up, float* tmp, int n) {
  ScopedPhaseTimer _t(&MtpPhaseTiming::norm_ffn_ns);
  for (int i = 0; i < n; i++) {
    float g = gate_up[i];
    tmp[i] = g / (1.0f + expf(-g)) * gate_up[i + n];
  }
  memcpy(gate_up, tmp, n * sizeof(float));
}

void EmbedRowF32(float* dst, const float* table, int row, int cols) {
  memcpy(dst, table + (size_t)row * cols, cols * sizeof(float));
}

void EmbedRowQ4(float* dst, const uint8_t* q4, const uint16_t* scales,
                int row, int cols) {
  const uint8_t* qr = q4 + (size_t)row * cols / 2;
  const uint16_t* sr = scales + (size_t)row * (cols / kBlock);
  int blocks = cols / kBlock;
  int i = 0;
  for (int b = 0; b < blocks; b++) {
    float s = Fp16ToF32(sr[b]);
    for (int k = 0; k < kBlock; k++, i++) {
      dst[i] = (float)NibbleAt(qr, (size_t)b * kBlock + k) * s;
    }
  }
}

void EmbedRowI8(float* dst, const int8_t* q8, const float* scales,
                int row, int cols) {
  const int8_t* qr = q8 + (size_t)row * cols;
  float s = scales[row];
  for (int i = 0; i < cols; i++) dst[i] = (float)qr[i] * s;
}

}  // namespace mtp
