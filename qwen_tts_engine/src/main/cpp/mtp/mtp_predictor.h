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

#include <atomic>
#include <condition_variable>
#include <mutex>
#include <thread>

#if defined(__linux__)
#include <sched.h>
#endif

#include "mtp_kernels.h"
#include "mtp_weights.h"

namespace mtp {

enum MtpBackend {
  kMtpFp32 = 0,  // numerically-safe reference backend (FP32 weights)
  kMtpQ4 = 1,    // production candidate (OCTAV blockwise INT4 + FP32 act)
  kMtpQ4Sdot = 2, // OCTAV INT4 weights + dynamic A8 + SDOT (native_i4_sdot)
  kMtpI8 = 3,    // per-channel INT8 + FP32 activations (W8A32)
  kMtpI8Sdot = 4, // dynamic A8 + W8 SDOT (production speed path)
  kMtpI8Scalar = 5, // scalar reference for the W8 SDOT path (verification)
  kMtpQ4Scalar = 6 // scalar reference for the W4 SDOT path (verification)
};

// Persistent single-worker pool behind the two-thread SDOT split (j2 mode).
// The worker is started once per predictor — i.e. once per synthesis session,
// outside the recurrent loop — and joined at destruction. The hot loop only
// performs Post/Join pairs over preallocated job structs: no allocation, no
// thread creation, and since the per-frame rework no mutex or condition
// variable either — Post is a release publish of a monotonic ticket, Join is
// an acquire spin. Exactly one job may be in flight; the caller must Join
// before staging the next job (it always does: both halves of a split must
// complete before the next region consumes the results).
//
// Frame bracketing: PredictFrame calls FrameBegin/FrameEnd around the ~335
// split regions. While a frame is active the worker spin-waits on the ticket
// (with yield) so it stays hot through the sequential norm/attention gaps;
// it parks on the condition variable only between frames, where a single
// wake per frame replaces the old per-region handshake. FrameBegin also
// re-publishes the caller's current nice value so the worker re-applies it
// each frame — a priority change after engine load (e.g. the synthesis
// thread dropping to -16) can otherwise leave the worker at the stale nice
// it sampled at Start() and change its core placement.
class MtpWorkerPool {
 public:
  MtpWorkerPool() = default;
  ~MtpWorkerPool();
  MtpWorkerPool(const MtpWorkerPool&) = delete;
  MtpWorkerPool& operator=(const MtpWorkerPool&) = delete;

  // Spawns the worker thread. Returns false (and stays stopped) if the OS
  // refuses the thread; the predictor then keeps the sequential j1 path.
  bool Start();
  void Stop();
  bool started() const { return started_.load(std::memory_order_acquire); }

  // Stages fn(ctx) for the worker. The job slot must stay valid until Join.
  // Hot path: plain slot stores ordered by the ticket release; no locks.
  void Post(void (*fn)(void*), void* ctx);
  // Blocks until the worker finished the posted job; accumulates the blocked
  // wall time (the j2 sync cost surfaced as MtpTiming.thread_sync_ns).
  void Join();

  // Brackets one PredictFrame: worker stays spinning for the whole frame
  // and re-mirrors the caller's nice value; parks after FrameEnd.
  void FrameBegin();
  void FrameEnd();

  // Linux kernel tid of the worker (0 until published), for scheduler
  // diagnostics and affinity pinning.
  long worker_tid() const { return worker_tid_.load(std::memory_order_acquire); }

  int64_t sync_ns() const { return sync_ns_.load(std::memory_order_relaxed); }
  void ResetSync() { sync_ns_.store(0, std::memory_order_relaxed); }

 private:
  void Loop();

  std::thread th_;
  std::mutex mu_;              // parks/wakes and stop only; never per region
  std::condition_variable cv_wake_, cv_done_;
  std::atomic<uint32_t> seq_{0};       // job tickets (Post increments)
  std::atomic<uint32_t> done_seq_{0};  // last completed ticket
  std::atomic<bool> started_{false};
  std::atomic<bool> stop_{false};
  std::atomic<bool> frame_active_{false};
  std::atomic<int> desired_nice_{-1000};  // -1000: nothing to apply yet
  std::atomic<long> worker_tid_{0};
  int applied_nice_ = -1000;  // last nice the worker actually set on itself
  void (*fn_)(void*) = nullptr;  // job slot, ordered by seq_ release/acquire
  void* ctx_ = nullptr;
  std::atomic<int64_t> sync_ns_{0};
};

// Per-frame J2 split diagnostics (all zero in j1). Decomposes each split
// region's wall time (main compute vs worker compute vs the caller's join
// wait), rows per side, per-thread kernel dispatch (the identical-kernel
// and quantize-once proofs: a healthy split shows sdot_rows on BOTH
// threads, zero scalar rows, and zero worker quantize calls), CPU
// placement of both threads, and whether concurrent parts ever touch the
// same weight bytes (packed-nibble or scale spans intersecting).
struct MtpSplitDiag {
  int32_t regions = 0;
  int64_t main_ns = 0;
  int64_t worker_ns = 0;
  int64_t wait_ns = 0;
  int64_t rows_main = 0;
  int64_t rows_worker = 0;
  int32_t quant_main = 0;
  int32_t quant_worker = 0;
  int64_t sdot_rows_main = 0;
  int64_t sdot_rows_worker = 0;
  int64_t scalar_rows = 0;  // main + worker scalar reference/fallback rows
  int32_t main_cpu = -1;    // last sched_getcpu() sample (-1: unavailable)
  int32_t worker_cpu = -1;
  int32_t cpu_moves_main = 0;
  int32_t cpu_moves_worker = 0;
  int32_t overlaps = 0;     // byte-span overlaps between concurrent parts
  // Per-thread scheduler state sampled once per frame (Linux; sentinels
  // elsewhere): nice (127 unknown), scheduler policy (-1 unknown), CPU
  // affinity mask (bit i = cpu i), and the sampled cpus' current frequency
  // in kHz (-1 unavailable) — the core-asymmetry evidence.
  int32_t main_nice = 127;
  int32_t worker_nice = 127;
  int32_t main_policy = -1;
  int32_t worker_policy = -1;
  uint64_t main_affinity = 0;
  uint64_t worker_affinity = 0;
  int64_t main_freq_khz = -1;
  int64_t worker_freq_khz = -1;
};

struct MtpTiming {
  int64_t total_ns = 0;
  int64_t quantize_ns = 0;   // dynamic A8 activation quantization
  int64_t matvec_ns = 0;     // projection SDOT dot products
  int64_t argmax_ns = 0;     // head SDOT dot products
  int64_t attention_ns = 0;
  int64_t norm_ffn_ns = 0;   // RMSNorm + per-head norm + RoPE + SwiGLU
  int64_t thread_sync_ns = 0;  // j2: main-thread time blocked in MtpWorkerPool::Join
  int64_t step_ns[kCodebooks] = {};  // per code-prediction step (15)
  MtpSplitDiag split;                // j2 split diagnostics (zeros in j1)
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

  // Diagnostic pinning of the caller and/or worker thread to specific CPUs
  // (Linux; e.g. two performance cores). Negative cpu disables that side.
  // The worker pin applies immediately (by tid); the caller pin is applied
  // frame-scoped inside PredictFrame — the engine loader thread that calls
  // this is NOT the inference thread. Returns false on failure.
  bool SetAffinity(int main_cpu, int worker_cpu);

  const MtpTiming& timing() const { return timing_; }
  void ClearTiming() { timing_ = MtpTiming(); }
  int backend() const { return backend_; }
  int threads() const { return threads_; }

 private:
  MtpPredictor() = default;
  MtpWeights* weights_ = nullptr;
  int backend_ = kMtpFp32;
  int threads_ = 1;

  // j2 mode: persistent worker + shared activation-quantization scratch.
  // Started once in Create() (never inside PredictFrame); `parallel_` is a
  // plain copy of pool_.started() because only Create/Stop ever change it.
  MtpWorkerPool pool_;
  bool parallel_ = false;
  int8_t qx_[kIntermediate];  // shared quantized activation (main writes,
                              // worker reads; Post/Join order the access)
  float sx_ = 0.0f;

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

  // J2 split diagnostics accumulated during the current frame.
  MtpSplitDiag diag_;
  int last_main_cpu_ = -1;
  int last_worker_cpu_ = -1;
  MtpKernelCounters kc_frame_start_;
  // Caller-side CPU pin, applied only while a frame runs (Linux).
  int pin_main_ = -1;
  int pin_worker_ = -1;
  bool main_pin_active_ = false;
#if defined(__linux__)
  cpu_set_t saved_main_mask_;
#endif

  void LayerBody(int layer, int pos);
  void TransformerStep(int pos);
  // Backend-dispatched GEMV / argmax / embedding row lookup.
  void Gemv(const MtpMatrix& m, const float* x, float* y) const;
  int HeadArgmax(const MtpMatrix& m, const float* x) const;
  void EmbedRow(const MtpMatrix& m, int row, float* dst) const;
  // Dispatch a pre-quantized row range to the live backend's range kernel
  // (W8 or W4 dynamic-A8); used by the j2 splits on the inference thread.
  void MatvecRange(const MtpMatrix& m, float* y, int r0, int n_rows) const;
  int ArgmaxRange(const MtpMatrix& m, int r0, int n_rows,
                  float* bestv) const;
  bool IsQ4Sdot() const { return backend_ == kMtpQ4Sdot; }

  // J2 diagnostics: CPU tracking for the caller at each region start, and
  // accumulation of one worker job's compute/rows/kernel counters.
  void DiagMainCpu();
  void DiagWorkerJob(int64_t compute_ns, int64_t rows, int cpu,
                     const MtpKernelCounters& kc);
  // Frame-scoped caller CPU pin (see SetAffinity).
  void ApplyMainPinScoped();
  void RestoreMainPinScoped();

  // j2 split helpers (kMtpI8Sdot/kMtpQ4Sdot with a live worker only). Each
  // quantizes the shared activation once, partitions rows 63/37 (caller is
  // the fast core; see SplitMainRows in the .cpp), runs the disjoint row
  // ranges on both threads, and joins. Output rows never overlap, and
  // per-row math is identical to the sequential path, so results are
  // bit-for-bit equal.
  void GemvQkvSplit(const MtpMatrix& q, const MtpMatrix& k,
                    const MtpMatrix& v, const float* x);
  void GemvRowSplit(const MtpMatrix& m, const float* x, float* y);
  void GemvPairSplit(const MtpMatrix& a, float* ya, const MtpMatrix& b,
                     float* yb, const float* x);
  int HeadArgmaxSplit(const MtpMatrix& m, const float* x);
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
