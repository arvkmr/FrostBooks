/*
 * mtp_predictor.h - Native MTP Code Predictor.
 *
 * Replaces the fused `mtp_frame_greedy_int4.tflite` graph on the CPU hot
 * path. The whole 16-position recurrent frame runs inside one call with no
 * allocations, no framework boundary, and a persistent FP32 KV cache.
 *
 * Adapted from the MIT-licensed reference implementation
 * https://github.com/gabriele-mastrapasqua/qwen3-tts (qwen_tts_code_predictor.c):
 * same layer algebra (RMSNorm + GQA + NeoX RoPE + SwiGLU) and the same
 * fused argmax-matvec for the output heads. The weight layout follows the
 * production OCTAV blockwise-INT4 quantization instead of the reference's
 * Q4_0 format so the native backend reproduces the known-good TFLite graph.
 */
#ifndef MTP_PREDICTOR_H
#define MTP_PREDICTOR_H

#include <stdint.h>

#include "mtp_weights.h"

namespace mtp {

enum MtpBackend {
  kMtpFp32 = 0,  // numerically-safe reference backend (FP32 weights)
  kMtpQ4 = 1,    // production candidate (OCTAV blockwise INT4 + FP32 act)
  kMtpQ4Sdot = 2, // dynamic A8 SDOT variant (Stage 10, optional)
  kMtpI8 = 3,    // per-channel INT8 + FP32 activations (W8A32)
  kMtpI8Sdot = 4, // dynamic A8 + W8 SDOT (production speed path)
  kMtpI8Scalar = 5 // scalar reference for the SDOT path (verification only)
};

struct MtpTiming {
  int64_t total_ns = 0;
  int64_t quantize_ns = 0;   // dynamic A8 activation quantization
  int64_t matvec_ns = 0;     // projection SDOT dot products
  int64_t argmax_ns = 0;     // head SDOT dot products
  int64_t attention_ns = 0;
  int64_t norm_ffn_ns = 0;   // RMSNorm + per-head norm + RoPE + SwiGLU
  int64_t thread_sync_ns = 0;  // 0 until a worker pool is added
  int64_t step_ns[kCodebooks] = {};  // per code-prediction step (15)
};

class MtpPredictor {
 public:
  ~MtpPredictor();
  MtpPredictor(const MtpPredictor&) = delete;
  MtpPredictor& operator=(const MtpPredictor&) = delete;

  // backend must match a section present in the weights file.
  static MtpPredictor* Create(const char* weights_path, int backend,
                              int threads = 1);

  // Runs one complete acoustic frame: 16 transformer positions, 15 greedy
  // residual codes written to codes[15]. No heap allocation, no JNI, no
  // TFLite inside this call. Returns 0 on success.
  int PredictFrame(const float* hidden, const float* cb0_embed,
                   int32_t* codes);

  // Zeros the frame-local KV cache (called implicitly at frame start).
  void Reset();

  const MtpTiming& timing() const { return timing_; }
  void ClearTiming() { timing_ = MtpTiming(); }
  int backend() const { return backend_; }
  int threads() const { return threads_; }

 private:
  MtpPredictor() = default;
  MtpWeights* weights_ = nullptr;
  int backend_ = kMtpFp32;
  int threads_ = 1;

  // Persistent scratch (no allocation in the hot loop).
  float x_[kHidden];
  float x_norm_[kHidden];
  float q_[kQDim];
  float k_[kKvDim];
  float v_[kKvDim];
  float attn_out_[kQDim];
  float proj_[kHidden];
  float gate_up_[2 * kIntermediate];
  float swiglu_tmp_[kIntermediate];
  float hidden_[kHidden];
  float embed_[kHidden];
  // KV cache: [kLayers][kKvHeads][kCache][kHeadDim].
  float kv_k_[kLayers * kKvHeads * kCache * kHeadDim];
  float kv_v_[kLayers * kKvHeads * kCache * kHeadDim];
  // RoPE cos/sin per position: [kCache][kHeadDim / 2].
  float rope_cos_[kCache * (kHeadDim / 2)];
  float rope_sin_[kCache * (kHeadDim / 2)];

  MtpTiming timing_;

  void LayerBody(int layer, int pos);
  void TransformerStep(int pos);
  // Backend-dispatched GEMV / argmax / embedding row lookup.
  void Gemv(const MtpMatrix& m, const float* x, float* y) const;
  int HeadArgmax(const MtpMatrix& m, const float* x) const;
  void EmbedRow(const MtpMatrix& m, int row, float* dst) const;
  friend struct MtpDebug;  // temporary: host gate diagnostics
};

struct MtpDebug {  // temporary: removed once the gate passes
  static void Snapshot(MtpPredictor* p, float* x, float* hidden, int* codes);
  // Runs positions 0..pos_limit (inclusive) and copies the residual stream.
  static void RunUntil(MtpPredictor* p, int pos_limit, const float* hidden,
                       const float* cb0_embed, float* x_out);
  // Runs positions 0..pos (inclusive) and copies x after position `pos`.
  static void RunTo(MtpPredictor* p, int pos, const float* hidden,
                    const float* cb0_embed, float* x_out);
  // Runs position 0 and copies x after each of the 5 layer bodies.
  static void LayerStates(MtpPredictor* p, const float* hidden, float* out);
  // Replays layer 0 at position 0, dumping internals. Layout (floats):
  // x_norm 1024 | q 2048 | k 1024 | v 1024 | q_rope 2048 | k_rope 1024 |
  // attn 2048 | proj_o 1024 | x_attn 1024 | x_norm2 1024 | gate_up 6144 |
  // swiglu 3072 | proj_d 1024 | x_final 1024  (total 26624).
  static void Layer0Dump(MtpPredictor* p, const float* hidden, float* out);
  // Dumps layer-0 QKV after norm+rope at the given position (0..pos_limit).
  static void DumpQKV(MtpPredictor* p, int pos_limit, const float* hidden,
                      const float* cb0_embed, float* q, float* k, float* v);
};

}  // namespace mtp

#endif  // MTP_PREDICTOR_H
