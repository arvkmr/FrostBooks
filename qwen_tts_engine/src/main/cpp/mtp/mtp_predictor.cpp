/*
 * mtp_predictor.cpp - Native MTP Code Predictor (see mtp_predictor.h).
 */
#include "mtp_predictor.h"

#include <chrono>
#include <math.h>
#include <string.h>

#if defined(__linux__)
#include <pthread.h>
#include <sys/resource.h>
#endif

#if defined(__APPLE__)
#include <pthread.h>
#include <sys/qos.h>
#include <sys/resource.h>
#endif

#include "mtp_kernels.h"

namespace mtp {

namespace {

// 1/sqrt(128), the standard attention scale.
constexpr float kAttnScale = 0.08838834764831845f;

inline int64_t NowNs() {
  return std::chrono::duration_cast<std::chrono::nanoseconds>(
             std::chrono::steady_clock::now().time_since_epoch())
      .count();
}

// Cheap backoff hint so the Post/Join spin loops do not steal issue slots
// from the other hyper-thread-free ARM core doing real SDOT work.
inline void SpinPause() {
#if defined(__aarch64__) || defined(__ARM_NEON)
  asm volatile("yield");
#else
  std::this_thread::yield();
#endif
}

// Bounded spin before falling back to the condition variable. The worker
// stays hot through the intra-frame gaps between matvec regions (the
// sequential norm/attention phases, at most a few hundred microseconds) and
// parks only between frames; Join just waits out the tail of the worker's
// half, which is a few microseconds when both cores run at full speed.
// Measured on the host gate corpus: an 8 us-class spin budget left the worker
// parked at most Post points and cost ~10 us of futex latency per join,
// erasing the parallel gain; 1.5 ms keeps every intra-frame Post hot.
constexpr int64_t kWorkerSpinNs = 1500000;  // 1.5 ms
constexpr int64_t kJoinSpinNs = 250000;     // 250 us

// ---- Worker job descriptors (preallocated in the predictor; one in flight)
//
// A job is one quantized activation vector plus one or two disjoint output
// row ranges. MatVecA8Range is the exact per-row kernel the sequential path
// uses, so a row's result is independent of which thread evaluates it.
struct A8RangePart {
  const int8_t* q8;
  const float* scales;
  float* y;
  int r0;
  int n_rows;
};

struct A8MatvecJob {
  const int8_t* qx;
  float sx;
  int cols;
  A8RangePart parts[2];
};

void A8MatvecJobRun(void* ctx) {
  A8MatvecJob* j = static_cast<A8MatvecJob*>(ctx);
  for (int i = 0; i < 2; i++) {
    const A8RangePart& p = j->parts[i];
    if (p.n_rows > 0) {
      MatVecA8Range(p.y, p.q8, p.scales, j->qx, j->sx, p.r0, p.n_rows,
                    j->cols);
    }
  }
}

struct A8ArgmaxJob {
  const int8_t* q8;
  const float* scales;
  const int8_t* qx;
  float sx;
  int r0;
  int n_rows;
  int cols;
  int best;
  float bestv;
};

void A8ArgmaxJobRun(void* ctx) {
  A8ArgmaxJob* j = static_cast<A8ArgmaxJob*>(ctx);
  j->best = ArgMaxA8Range(j->q8, j->scales, j->qx, j->sx, j->r0, j->n_rows,
                          j->cols, &j->bestv);
}

}  // namespace

// ---- MtpWorkerPool ----

MtpWorkerPool::~MtpWorkerPool() { Stop(); }

bool MtpWorkerPool::Start() {
  if (started_.load(std::memory_order_acquire)) return true;
  // Match the caller's scheduling class so the worker is not demoted to an
  // efficiency core / background QoS (which would starve the split).
  worker_nice_ = getpriority(PRIO_PROCESS, 0);
  try {
    th_ = std::thread([this] { Loop(); });
  } catch (...) {
    return false;
  }
  started_.store(true, std::memory_order_release);
  return true;
}

void MtpWorkerPool::Stop() {
  if (!started_.exchange(false, std::memory_order_acq_rel)) return;
  stop_.store(true, std::memory_order_release);
  {
    // The mutex edge orders the stop flag before the notify even if the
    // worker is between predicate checks (no lost wakeup).
    std::lock_guard<std::mutex> lk(mu_);
  }
  cv_wake_.notify_all();
  if (th_.joinable()) th_.join();
}

void MtpWorkerPool::Post(void (*fn)(void*), void* ctx) {
  {
    std::lock_guard<std::mutex> lk(mu_);
    fn_ = fn;
    ctx_ = ctx;
  }
  // Publish the ticket after the slot is filled. The mutex edge below
  // cannot lose a wakeup: a worker about to park holds mu_ between its
  // predicate check and wait, so notify happens after it is parked.
  seq_.fetch_add(1, std::memory_order_acq_rel);
  {
    std::lock_guard<std::mutex> lk(mu_);
  }
  cv_wake_.notify_all();
}

void MtpWorkerPool::Join() {
  const uint32_t want = seq_.load(std::memory_order_acquire);
  const int64_t t0 = NowNs();
  const int64_t spin_until = t0 + kJoinSpinNs;
  while (NowNs() < spin_until) {
    if (done_seq_.load(std::memory_order_acquire) >= want) {
      sync_ns_.fetch_add(NowNs() - t0, std::memory_order_relaxed);
      return;
    }
    SpinPause();
  }
  {
    std::unique_lock<std::mutex> lk(mu_);
    cv_done_.wait(lk, [this, want] {
      return done_seq_.load(std::memory_order_acquire) >= want;
    });
  }
  sync_ns_.fetch_add(NowNs() - t0, std::memory_order_relaxed);
}

void MtpWorkerPool::Loop() {
#if defined(__APPLE__)
  // std::thread defaults to a low QoS class on Darwin; pin the worker to
  // the interactive class so it shares performance cores with the caller.
  pthread_set_qos_class_self_np(QOS_CLASS_USER_INTERACTIVE, 0);
#endif
#if defined(__APPLE__) || defined(__linux__)
  if (worker_nice_ != -1) {
    setpriority(PRIO_PROCESS, 0, worker_nice_);
  }
#endif
#if defined(__linux__)
  pthread_setname_np(pthread_self(), "mtp-cp-worker");
#endif
  // No phase timing on the worker: MtpTiming keeps main-thread wall clock
  // (including the join wait), which is what the j1/j2 comparison measures.
  MtpSetPhaseTiming(nullptr);
  uint32_t last = 0;
  for (;;) {
    const int64_t spin_until = NowNs() + kWorkerSpinNs;
    while (NowNs() < spin_until) {
      if (seq_.load(std::memory_order_acquire) != last) break;
      if (stop_.load(std::memory_order_acquire)) break;
      SpinPause();
    }
    if (seq_.load(std::memory_order_acquire) == last &&
        !stop_.load(std::memory_order_acquire)) {
      std::unique_lock<std::mutex> lk(mu_);
      cv_wake_.wait(lk, [this, &last] {
        return seq_.load(std::memory_order_acquire) != last ||
               stop_.load(std::memory_order_acquire);
      });
    }
    if (stop_.load(std::memory_order_acquire) &&
        seq_.load(std::memory_order_acquire) == last) {
      break;
    }
    last = seq_.load(std::memory_order_acquire);
    void (*fn)(void*) = fn_;
    void* ctx = ctx_;
    fn(ctx);
    done_seq_.store(last, std::memory_order_release);
    {
      std::lock_guard<std::mutex> lk(mu_);
    }
    cv_done_.notify_all();
  }
}

MtpPredictor::~MtpPredictor() {
  pool_.Stop();  // join the worker before any scratch it touches dies
  delete weights_;
}

MtpPredictor* MtpPredictor::Create(const char* weights_path, int backend,
                                   int threads) {
  MtpWeights* w = MtpWeights::Load(weights_path);
  if (!w) return nullptr;
  if (backend == kMtpFp32 && !w->HasFp32()) { delete w; return nullptr; }
  if ((backend == kMtpQ4 || backend == kMtpQ4Sdot) && !w->HasQ4()) {
    delete w;
    return nullptr;
  }
  if ((backend == kMtpI8 || backend == kMtpI8Sdot || backend == kMtpI8Scalar) &&
      !w->HasI8()) {
    delete w;
    return nullptr;
  }
  MtpPredictor* p = new MtpPredictor();
  p->weights_ = w;
  p->backend_ = backend;
  p->threads_ = threads < 1 ? 1 : threads;
  // Two-worker mode: exactly one persistent helper thread for the SDOT
  // matvec row split, started here (session setup) and never in the
  // recurrent loop. Failure falls back to the sequential j1 path.
  if (backend == kMtpI8Sdot && p->threads_ >= 2) {
    p->parallel_ = p->pool_.Start();
  }
  // Precompute the per-position RoPE cos/sin (NeoX, theta = 1e6).
  for (int pos = 0; pos < kCache; pos++) {
    for (int i = 0; i < kHeadDim / 2; i++) {
      float angle = (float)pos * powf(kTheta, -(float)(2 * i) / kHeadDim);
      p->rope_cos_[pos * (kHeadDim / 2) + i] = cosf(angle);
      p->rope_sin_[pos * (kHeadDim / 2) + i] = sinf(angle);
    }
  }
  p->Reset();
  return p;
}

void MtpPredictor::Reset() {
  memset(kv_k_, 0, sizeof(kv_k_));
  memset(kv_v_, 0, sizeof(kv_v_));
}

void MtpPredictor::Gemv(const MtpMatrix& m, const float* x, float* y) const {
  if (backend_ == kMtpI8Sdot) {
    MatVecA8(y, m.q8, m.q8_scales, x, m.rows, m.cols);
  } else if (backend_ == kMtpI8Scalar) {
    MatVecA8Scalar(y, m.q8, m.q8_scales, x, m.rows, m.cols);
  } else if (backend_ == kMtpI8) {
    MatVecI8(y, m.q8, m.q8_scales, x, m.rows, m.cols);
  } else if (backend_ == kMtpFp32) {
    MatVecF32(y, m.f32, x, m.rows, m.cols);
  } else {
    MatVecQ4(y, m.q4, m.q4_scales, x, m.rows, m.cols);
  }
}

int MtpPredictor::HeadArgmax(const MtpMatrix& m, const float* x) const {
  if (backend_ == kMtpI8Sdot) {
    return ArgMaxMatVecA8(m.q8, m.q8_scales, x, m.rows, m.cols);
  } else if (backend_ == kMtpI8Scalar) {
    return ArgMaxMatVecA8Scalar(m.q8, m.q8_scales, x, m.rows, m.cols);
  } else if (backend_ == kMtpI8) {
    return ArgMaxMatVecI8(m.q8, m.q8_scales, x, m.rows, m.cols);
  } else if (backend_ == kMtpFp32) {
    return ArgMaxMatVecF32(m.f32, x, m.rows, m.cols);
  }
  return ArgMaxMatVecQ4(m.q4, m.q4_scales, x, m.rows, m.cols);
}

void MtpPredictor::EmbedRow(const MtpMatrix& m, int row, float* dst) const {
  if (backend_ == kMtpI8 || backend_ == kMtpI8Sdot || backend_ == kMtpI8Scalar) {
    EmbedRowI8(dst, m.q8, m.q8_scales, row, m.cols);
  } else if (backend_ == kMtpFp32) {
    EmbedRowF32(dst, m.f32, row, m.cols);
  } else {
    EmbedRowQ4(dst, m.q4, m.q4_scales, row, m.cols);
  }
}

// ---- j2 split helpers ----
//
// Every helper follows the same contract: quantize the activation once on
// the main thread into the shared qx_ buffer, hand the worker a disjoint
// set of output rows via a preallocated job, compute the main rows with the
// identical MatVecA8Range kernel, and join. Because rows are independent
// and the int32 dot is exact, outputs are bit-for-bit equal to j1.

void MtpPredictor::GemvQkvSplit(const MtpMatrix& q, const MtpMatrix& k,
                                const MtpMatrix& v, const float* x) {
  {
    MtpPhaseScope _t(&MtpPhaseTiming::quantize_ns);
    sx_ = QuantizeActA8(qx_, x, q.cols);
  }
  MtpPhaseScope _t(&MtpPhaseTiming::matvec_ns);
  // Balance by MACs: q (2048x1024) on the main thread versus k + v
  // (2 x 1024x1024) on the worker — 2M MACs per side, disjoint outputs.
  A8MatvecJob job;
  job.qx = qx_;
  job.sx = sx_;
  job.cols = k.cols;
  job.parts[0] = {k.q8, k.q8_scales, k_, 0, k.rows};
  job.parts[1] = {v.q8, v.q8_scales, v_, 0, v.rows};
  pool_.Post(A8MatvecJobRun, &job);
  MatVecA8Range(q_, q.q8, q.q8_scales, qx_, sx_, 0, q.rows, q.cols);
  pool_.Join();
}

void MtpPredictor::GemvRowSplit(const MtpMatrix& m, const float* x, float* y,
                                int main_rows) {
  {
    MtpPhaseScope _t(&MtpPhaseTiming::quantize_ns);
    sx_ = QuantizeActA8(qx_, x, m.cols);
  }
  MtpPhaseScope _t(&MtpPhaseTiming::matvec_ns);
  A8MatvecJob job;
  job.qx = qx_;
  job.sx = sx_;
  job.cols = m.cols;
  job.parts[0] = {m.q8, m.q8_scales, y, main_rows, m.rows - main_rows};
  job.parts[1] = {nullptr, nullptr, nullptr, 0, 0};
  pool_.Post(A8MatvecJobRun, &job);
  MatVecA8Range(y, m.q8, m.q8_scales, qx_, sx_, 0, main_rows, m.cols);
  pool_.Join();
}

void MtpPredictor::GemvPairSplit(const MtpMatrix& a, float* ya,
                                 const MtpMatrix& b, float* yb,
                                 const float* x) {
  {
    MtpPhaseScope _t(&MtpPhaseTiming::quantize_ns);
    sx_ = QuantizeActA8(qx_, x, a.cols);
  }
  MtpPhaseScope _t(&MtpPhaseTiming::matvec_ns);
  // Two same-size projections over one activation: one whole matrix per
  // thread (gate on main, up on worker). Output buffers are disjoint.
  A8MatvecJob job;
  job.qx = qx_;
  job.sx = sx_;
  job.cols = b.cols;
  job.parts[0] = {b.q8, b.q8_scales, yb, 0, b.rows};
  job.parts[1] = {nullptr, nullptr, nullptr, 0, 0};
  pool_.Post(A8MatvecJobRun, &job);
  MatVecA8Range(ya, a.q8, a.q8_scales, qx_, sx_, 0, a.rows, a.cols);
  pool_.Join();
}

int MtpPredictor::HeadArgmaxSplit(const MtpMatrix& m, const float* x,
                                  int main_rows) {
  {
    MtpPhaseScope _t(&MtpPhaseTiming::quantize_ns);
    sx_ = QuantizeActA8(qx_, x, m.cols);
  }
  MtpPhaseScope _t(&MtpPhaseTiming::argmax_ns);
  A8ArgmaxJob job;
  job.q8 = m.q8;
  job.scales = m.q8_scales;
  job.qx = qx_;
  job.sx = sx_;
  job.r0 = main_rows;
  job.n_rows = m.rows - main_rows;
  job.cols = m.cols;
  job.best = 0;
  job.bestv = -INFINITY;
  pool_.Post(A8ArgmaxJobRun, &job);
  float main_bestv;
  int main_best = ArgMaxA8Range(m.q8, m.q8_scales, qx_, sx_, 0, main_rows,
                                m.cols, &main_bestv);
  pool_.Join();
  // Combine preserving the sequential tie rule (smallest index wins): every
  // worker index is larger than every main index, so the worker's candidate
  // replaces the main one only on a strictly greater score.
  return job.bestv > main_bestv ? job.best : main_best;
}

// One transformer layer body. x is the residual stream (in/out), x_norm is
// scratch that holds RMSNorm(x) on entry and the next layer's norm on exit.
void MtpPredictor::LayerBody(int layer, int pos) {
  MtpWeights* w = weights_;
  const float* x_norm = x_norm_;

  // --- QKV projections ---
  if (parallel_) {
    GemvQkvSplit(w->proj(layer, 0), w->proj(layer, 1), w->proj(layer, 2),
                 x_norm);
  } else {
    Gemv(w->proj(layer, 0), x_norm, q_);
    Gemv(w->proj(layer, 1), x_norm, k_);
    Gemv(w->proj(layer, 2), x_norm, v_);
  }

  // --- Q/K per-head RMSNorm + RoPE ---
  RmsNormPerHead(q_, w->norm(layer, 1), kHeads, kHeadDim, kEps);
  RmsNormPerHead(k_, w->norm(layer, 2), kKvHeads, kHeadDim, kEps);
  const float* cs = rope_cos_ + pos * (kHeadDim / 2);
  const float* sn = rope_sin_ + pos * (kHeadDim / 2);
  RoPENeoX(q_, kHeads, kHeadDim, cs, sn);
  RoPENeoX(k_, kKvHeads, kHeadDim, cs, sn);

  // --- KV store (fp32 cache, per-head scatter into [kvhead][slot][dim]) ---
  float* k_cache = kv_k_ + (size_t)layer * kKvHeads * kCache * kHeadDim;
  float* v_cache = kv_v_ + (size_t)layer * kKvHeads * kCache * kHeadDim;
  for (int h = 0; h < kKvHeads; h++) {
    memcpy(k_cache + ((size_t)h * kCache + pos) * kHeadDim,
           k_ + (size_t)h * kHeadDim, kHeadDim * sizeof(float));
    memcpy(v_cache + ((size_t)h * kCache + pos) * kHeadDim,
           v_ + (size_t)h * kHeadDim, kHeadDim * sizeof(float));
  }

  // --- Causal GQA attention ---
  CausalAttention(attn_out_, q_, k_cache, v_cache, kHeads, kKvHeads,
                  kHeadDim, kCache, pos, kAttnScale);

  // --- Output projection + residual + post-attention norm ---
  if (parallel_) {
    GemvRowSplit(w->proj(layer, 3), attn_out_, proj_, 512);
  } else {
    Gemv(w->proj(layer, 3), attn_out_, proj_);
  }
  for (int i = 0; i < kHidden; i++) x_[i] += proj_[i];
  RmsNorm(x_norm_, x_, w->norm(layer, 3), kHidden, kEps);

  // --- SwiGLU FFN: gate+up, silu, down ---
  if (parallel_) {
    GemvPairSplit(w->proj(layer, 4), gate_up_, w->proj(layer, 5),
                  gate_up_ + kIntermediate, x_norm_);
  } else {
    Gemv(w->proj(layer, 4), x_norm_, gate_up_);
    Gemv(w->proj(layer, 5), x_norm_, gate_up_ + kIntermediate);
  }
  SwiGLU(gate_up_, swiglu_tmp_, kIntermediate);
  if (parallel_) {
    GemvRowSplit(w->proj(layer, 6), gate_up_, proj_, 512);
  } else {
    Gemv(w->proj(layer, 6), gate_up_, proj_);
  }
  for (int i = 0; i < kHidden; i++) x_[i] += proj_[i];

  // Next layer's input norm (or none for the last layer).
  if (layer + 1 < kLayers) {
    RmsNorm(x_norm_, x_, w->norm(layer + 1, 0), kHidden, kEps);
  }
}

// One full 5-layer transformer step at `pos` over x (residual in/out).
void MtpPredictor::TransformerStep(int pos) {
  RmsNorm(x_norm_, x_, weights_->norm(0, 0), kHidden, kEps);
  for (int layer = 0; layer < kLayers; layer++) {
    LayerBody(layer, pos);
  }
}

int MtpPredictor::PredictFrame(const float* hidden, const float* cb0_embed,
                               int32_t* codes) {
  using Clock = std::chrono::steady_clock;
  auto t_start = Clock::now();
  MtpPhaseTiming phase;
  MtpSetPhaseTiming(&phase);
  MtpTiming t;
  Reset();

  // Position 0: talker hidden state (no code predicted).
  memcpy(x_, hidden, kHidden * sizeof(float));
  TransformerStep(0);

  // Position 1: codebook-0 embedding.
  memcpy(x_, cb0_embed, kHidden * sizeof(float));
  TransformerStep(1);

  // Positions 1..15: predict code g at position g+1, then feed the embedding
  // of the previous code (table g-1) into position g+2.
  for (int g = 0; g < kCodebooks; g++) {
    auto t_step = Clock::now();
    int pos = g + 1;
    // Final norm + fused head argmax.
    RmsNorm(hidden_, x_, weights_->final_norm(), kHidden, kEps);
    codes[g] = parallel_ ? HeadArgmaxSplit(weights_->head(g), hidden_, 1024)
                         : HeadArgmax(weights_->head(g), hidden_);
    if (g + 1 < kCodebooks) {
      // Embed previous code for the next position (tables 0..13).
      EmbedRow(weights_->embedding(g), codes[g], embed_);
      memcpy(x_, embed_, kHidden * sizeof(float));
      TransformerStep(pos + 1);
    }
    t.step_ns[g] = std::chrono::duration_cast<std::chrono::nanoseconds>(
                       Clock::now() - t_step).count();
  }

  MtpSetPhaseTiming(nullptr);
  t.total_ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
                   Clock::now() - t_start).count();
  t.quantize_ns = phase.quantize_ns;
  t.matvec_ns = phase.matvec_ns;
  t.argmax_ns = phase.argmax_ns;
  t.attention_ns = phase.attention_ns;
  t.norm_ffn_ns = phase.norm_ffn_ns;
  // j2 sync cost is the main-thread time the joins blocked; read per frame
  // so the Kotlin side can sum it across the run like the other phases.
  t.thread_sync_ns = pool_.sync_ns();
  pool_.ResetSync();
  timing_ = t;
  return 0;
}

void MtpDebug::Snapshot(MtpPredictor* p, float* x, float* hidden, int* codes) {
  memcpy(x, p->x_, mtp::kHidden * sizeof(float));
  memcpy(hidden, p->hidden_, mtp::kHidden * sizeof(float));
  if (codes) {
    for (int i = 0; i < 15; i++) codes[i] = 0;
  }
}

void MtpDebug::RunUntil(MtpPredictor* p, int pos_limit, const float* hidden,
                        const float* cb0_embed, float* x_out) {
  p->Reset();
  memcpy(p->x_, hidden, mtp::kHidden * sizeof(float));
  p->TransformerStep(0);
  memcpy(p->x_, cb0_embed, mtp::kHidden * sizeof(float));
  p->TransformerStep(1);
  int32_t codes[15];
  for (int g = 0; g < mtp::kCodebooks && g + 1 <= pos_limit; g++) {
    mtp::RmsNorm(p->hidden_, p->x_, p->weights_->final_norm(), mtp::kHidden,
                 mtp::kEps);
    mtp::MtpMatrix mh = p->weights_->head(g);
    codes[g] = mtp::ArgMaxMatVecF32(mh.f32, p->hidden_, mh.rows, mh.cols);
    if (g + 1 < mtp::kCodebooks) {
      mtp::MtpMatrix me = p->weights_->embedding(g);
      mtp::EmbedRowF32(p->embed_, me.f32, codes[g], mtp::kHidden);
      memcpy(p->x_, p->embed_, mtp::kHidden * sizeof(float));
      p->TransformerStep(g + 2);
    }
  }
  memcpy(x_out, p->x_, mtp::kHidden * sizeof(float));
}

void MtpDebug::LayerStates(MtpPredictor* p, const float* hidden, float* out) {
  p->Reset();
  memcpy(p->x_, hidden, mtp::kHidden * sizeof(float));
  mtp::RmsNorm(p->x_norm_, p->x_, p->weights_->norm(0, 0), mtp::kHidden,
               mtp::kEps);
  for (int layer = 0; layer < mtp::kLayers; layer++) {
    p->LayerBody(layer, 0);
    memcpy(out + (size_t)layer * mtp::kHidden, p->x_,
           mtp::kHidden * sizeof(float));
  }
}

void MtpDebug::Layer0Dump(MtpPredictor* p, const float* hidden, float* out) {
  // Replays LayerBody(0, 0) with per-stage dumps. Offsets in floats:
  //   x_norm 0 | q 1024 | k 3072 | v 4096 | q_rope 5120 | k_rope 7168 |
  //   attn 8192 | proj_o 10240 | x_attn 11264 | x_norm2 12288 |
  //   gate_up 13312 | swiglu 19456 | proj_d 22528 | x_final 23552.
  p->Reset();
  memcpy(p->x_, hidden, mtp::kHidden * sizeof(float));
  mtp::RmsNorm(p->x_norm_, p->x_, p->weights_->norm(0, 0), mtp::kHidden,
               mtp::kEps);
  memcpy(out, p->x_norm_, mtp::kHidden * sizeof(float));
  mtp::MtpMatrix mq = p->weights_->proj(0, 0);
  mtp::MtpMatrix mk = p->weights_->proj(0, 1);
  mtp::MtpMatrix mv = p->weights_->proj(0, 2);
  mtp::MatVecF32(p->q_, mq.f32, p->x_norm_, mq.rows, mq.cols);
  mtp::MatVecF32(p->k_, mk.f32, p->x_norm_, mk.rows, mk.cols);
  mtp::MatVecF32(p->v_, mv.f32, p->x_norm_, mv.rows, mv.cols);
  memcpy(out + 1024, p->q_, mtp::kQDim * sizeof(float));
  memcpy(out + 3072, p->k_, mtp::kKvDim * sizeof(float));
  memcpy(out + 4096, p->v_, mtp::kKvDim * sizeof(float));
  mtp::RmsNormPerHead(p->q_, p->weights_->norm(0, 1), mtp::kHeads,
                      mtp::kHeadDim, mtp::kEps);
  mtp::RmsNormPerHead(p->k_, p->weights_->norm(0, 2), mtp::kKvHeads,
                      mtp::kHeadDim, mtp::kEps);
  mtp::RoPENeoX(p->q_, mtp::kHeads, mtp::kHeadDim, p->rope_cos_,
                p->rope_sin_);
  mtp::RoPENeoX(p->k_, mtp::kKvHeads, mtp::kHeadDim, p->rope_cos_,
                p->rope_sin_);
  memcpy(out + 5120, p->q_, mtp::kQDim * sizeof(float));
  memcpy(out + 7168, p->k_, mtp::kKvDim * sizeof(float));
  float* k_cache = p->kv_k_;
  float* v_cache = p->kv_v_;
  for (int h = 0; h < mtp::kKvHeads; h++) {
    memcpy(k_cache + (size_t)h * mtp::kCache * mtp::kHeadDim,
           p->k_ + (size_t)h * mtp::kHeadDim, mtp::kHeadDim * sizeof(float));
    memcpy(v_cache + (size_t)h * mtp::kCache * mtp::kHeadDim,
           p->v_ + (size_t)h * mtp::kHeadDim, mtp::kHeadDim * sizeof(float));
  }
  mtp::CausalAttention(p->attn_out_, p->q_, k_cache, v_cache, mtp::kHeads,
                       mtp::kKvHeads, mtp::kHeadDim, mtp::kCache, 0,
                       mtp::kAttnScale);
  memcpy(out + 8192, p->attn_out_, mtp::kQDim * sizeof(float));
  mtp::MtpMatrix mo = p->weights_->proj(0, 3);
  mtp::MatVecF32(p->proj_, mo.f32, p->attn_out_, mo.rows, mo.cols);
  memcpy(out + 10240, p->proj_, mtp::kHidden * sizeof(float));
  for (int i = 0; i < mtp::kHidden; i++) p->x_[i] += p->proj_[i];
  memcpy(out + 11264, p->x_, mtp::kHidden * sizeof(float));
  mtp::RmsNorm(p->x_norm_, p->x_, p->weights_->norm(0, 3), mtp::kHidden,
               mtp::kEps);
  memcpy(out + 12288, p->x_norm_, mtp::kHidden * sizeof(float));
  mtp::MtpMatrix mg = p->weights_->proj(0, 4);
  mtp::MtpMatrix mu = p->weights_->proj(0, 5);
  mtp::MtpMatrix md = p->weights_->proj(0, 6);
  mtp::MatVecF32(p->gate_up_, mg.f32, p->x_norm_, mg.rows, mg.cols);
  mtp::MatVecF32(p->gate_up_ + mtp::kIntermediate, mu.f32, p->x_norm_,
                 mu.rows, mu.cols);
  memcpy(out + 13312, p->gate_up_, 2 * mtp::kIntermediate * sizeof(float));
  mtp::SwiGLU(p->gate_up_, p->swiglu_tmp_, mtp::kIntermediate);
  memcpy(out + 19456, p->gate_up_, mtp::kIntermediate * sizeof(float));
  mtp::MatVecF32(p->proj_, md.f32, p->gate_up_, md.rows, md.cols);
  memcpy(out + 22528, p->proj_, mtp::kHidden * sizeof(float));
  for (int i = 0; i < mtp::kHidden; i++) p->x_[i] += p->proj_[i];
  memcpy(out + 23552, p->x_, mtp::kHidden * sizeof(float));
}

void MtpDebug::RunTo(MtpPredictor* p, int pos, const float* hidden,
                    const float* cb0_embed, float* x_out) {
  p->Reset();
  memcpy(p->x_, hidden, mtp::kHidden * sizeof(float));
  p->TransformerStep(0);
  if (pos <= 0) {
    memcpy(x_out, p->x_, mtp::kHidden * sizeof(float));
    return;
  }
  memcpy(p->x_, cb0_embed, mtp::kHidden * sizeof(float));
  p->TransformerStep(1);
  int32_t codes[15];
  for (int g = 0; g < mtp::kCodebooks; g++) {
    // Position g+1 state is already computed; position g+2 needs the
    // embedding of code g. Stop once position `pos` has been reached.
    if (g + 2 > pos) break;
    mtp::RmsNorm(p->hidden_, p->x_, p->weights_->final_norm(), mtp::kHidden,
                 mtp::kEps);
    mtp::MtpMatrix mh = p->weights_->head(g);
    codes[g] = mtp::ArgMaxMatVecF32(mh.f32, p->hidden_, mh.rows, mh.cols);
    mtp::MtpMatrix me = p->weights_->embedding(g);
    mtp::EmbedRowF32(p->embed_, me.f32, codes[g], mtp::kHidden);
    memcpy(p->x_, p->embed_, mtp::kHidden * sizeof(float));
    p->TransformerStep(g + 2);
  }
  memcpy(x_out, p->x_, mtp::kHidden * sizeof(float));
}

void MtpDebug::DumpQKV(MtpPredictor* p, int pos_limit, const float* hidden,
                       const float* cb0_embed, float* q, float* k, float* v) {
  float x[1024];
  RunUntil(p, pos_limit, hidden, cb0_embed, x);
  // Re-run one layer body manually for the last executed position.
  int pos = pos_limit + 1 >= 1 ? 0 : 0;  // position 0 only for the dump
  p->Reset();
  memcpy(p->x_, hidden, mtp::kHidden * sizeof(float));
  mtp::RmsNorm(p->x_norm_, p->x_, p->weights_->norm(0, 0), mtp::kHidden,
               mtp::kEps);
  mtp::MtpMatrix mq = p->weights_->proj(0, 0);
  mtp::MatVecF32(p->q_, mq.f32, p->x_norm_, mq.rows, mq.cols);
  mtp::RmsNormPerHead(p->q_, p->weights_->norm(0, 1), mtp::kHeads,
                      mtp::kHeadDim, mtp::kEps);
  mtp::RoPENeoX(p->q_, mtp::kHeads, mtp::kHeadDim, p->rope_cos_,
                p->rope_sin_);
  mtp::MtpMatrix mk = p->weights_->proj(0, 1);
  mtp::MatVecF32(p->k_, mk.f32, p->x_norm_, mk.rows, mk.cols);
  mtp::RmsNormPerHead(p->k_, p->weights_->norm(0, 2), mtp::kKvHeads,
                      mtp::kHeadDim, mtp::kEps);
  mtp::RoPENeoX(p->k_, mtp::kKvHeads, mtp::kHeadDim, p->rope_cos_,
                p->rope_sin_);
  memcpy(q, p->q_, mtp::kQDim * sizeof(float));
  memcpy(k, p->k_, mtp::kKvDim * sizeof(float));
  memcpy(v, p->v_, mtp::kKvDim * sizeof(float));
}

}  // namespace mtp
