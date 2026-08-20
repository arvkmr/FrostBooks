/*
 * mtp_predictor.cpp - Native MTP Code Predictor (see mtp_predictor.h).
 */
#include "mtp_predictor.h"

#include <chrono>
#include <errno.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

#if defined(__linux__)
#include <pthread.h>
#include <sched.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>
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

// Bounded spins before falling back to the condition variable. Intra-frame
// the worker never parks (frame_active_ gates it into a yield-spin on the
// job ticket), so Join's spin only waits out the tail of the worker's half
// and the futex path is a safety net. Between frames the worker parks after
// a short idle spin; a single wake per frame (FrameBegin) replaces the old
// per-region handshake. Measured on the host gate corpus: an 8 us-class
// spin budget left the worker parked at most Post points and cost ~10 us of
// futex latency per join, erasing the parallel gain.
constexpr int64_t kWorkerIdleSpinNs = 200000;  // 200 us, between frames only
constexpr int64_t kJoinSpinNs = 2000000;       // 2 ms, intra-frame safety net

// ---- J2 split diagnostics helpers ----

// Current CPU id (-1 where sched_getcpu is unavailable, e.g. Darwin host).
inline int CurrentCpu() {
#if defined(__linux__)
  return sched_getcpu();
#else
  return -1;
#endif
}

// Per-thread scheduler state for the split diagnostics. tid 0 queries the
// calling thread; the worker is queried by its Linux tid so the caller can
// collect both sides without racing the worker (Linux only).
struct MtpThreadSched {
  int32_t nice = 127;   // 127: unknown
  int32_t policy = -1;  // -1: unknown
  uint64_t affinity = 0;
};

MtpThreadSched SchedInfoFor(long tid) {
  MtpThreadSched s;
#if defined(__linux__)
  errno = 0;
  int n = getpriority(PRIO_PROCESS, (id_t)tid);
  if (errno == 0) s.nice = n;
  int pol = sched_getscheduler((pid_t)tid);
  if (pol >= 0) s.policy = pol;
  cpu_set_t set;
  CPU_ZERO(&set);
  if (sched_getaffinity((pid_t)tid, sizeof(set), &set) == 0) {
    for (int i = 0; i < 64 && i < CPU_SETSIZE; i++)
      if (CPU_ISSET(i, &set)) s.affinity |= (1ull << i);
  }
#else
  (void)tid;
#endif
  return s;
}

int64_t CpuFreqKhz(int cpu) {
#if defined(__linux__)
  if (cpu < 0) return -1;
  char path[96];
  snprintf(path, sizeof(path),
           "/sys/devices/system/cpu/cpu%d/cpufreq/scaling_cur_freq", cpu);
  FILE* f = fopen(path, "r");
  if (!f) return -1;
  long v = -1;
  if (fscanf(f, "%ld", &v) != 1) v = -1;
  fclose(f);
  return v;
#else
  (void)cpu;
  return -1;
#endif
}

// Work split between the caller (fast core) and the worker for j2. The
// measured per-row execution ratio is extremely stable at worker/main ~=
// 1.71-1.72 (cool and hot), so equal finish times need the caller to take
// ~63% of the rows. Rows are independent (identical per-row math, so
// outputs stay bit-equal to j1); boundaries are kept multiples of 4.
constexpr int kSplitMainPercent = 63;

int SplitMainRows(int total_rows) {
  int main = (total_rows * kSplitMainPercent + 50) / 100;
  return main & ~3;
}

// Byte spans one side of a split touches for rows [r0, r0+n_rows): the
// packed weight rows and the per-row scale entries. The Q4 layout is
// [all nibbles | all fp16 block scales]; W8 is [all int8 | all fp32 row
// scales]. Two concurrent parts must never intersect in either span.
struct PartSpans {
  const uint8_t *nib_lo, *nib_hi, *scl_lo, *scl_hi;
};

PartSpans SpansOf(const MtpMatrix& m, bool i4, int r0, int n_rows) {
  PartSpans s;
  if (i4) {
    size_t nib_row = (size_t)m.cols / 2;
    size_t blocks = (size_t)m.cols / kBlock;
    s.nib_lo = m.q4 + (size_t)r0 * nib_row;
    s.nib_hi = m.q4 + (size_t)(r0 + n_rows) * nib_row;
    s.scl_lo = (const uint8_t*)m.q4_scales + (size_t)r0 * blocks * 2;
    s.scl_hi = (const uint8_t*)m.q4_scales + (size_t)(r0 + n_rows) * blocks * 2;
  } else {
    s.nib_lo = (const uint8_t*)m.q8 + (size_t)r0 * m.cols;
    s.nib_hi = (const uint8_t*)m.q8 + (size_t)(r0 + n_rows) * m.cols;
    s.scl_lo = (const uint8_t*)m.q8_scales + (size_t)r0 * sizeof(float);
    s.scl_hi = (const uint8_t*)m.q8_scales +
               (size_t)(r0 + n_rows) * sizeof(float);
  }
  return s;
}

inline bool Intersects(const uint8_t* alo, const uint8_t* ahi,
                       const uint8_t* blo, const uint8_t* bhi) {
  return alo < bhi && blo < ahi;
}

bool PartsOverlap(const MtpMatrix& a, int ar0, int an, const MtpMatrix& b,
                  int br0, int bn, bool i4) {
  PartSpans x = SpansOf(a, i4, ar0, an);
  PartSpans y = SpansOf(b, i4, br0, bn);
  return Intersects(x.nib_lo, x.nib_hi, y.nib_lo, y.nib_hi) ||
         Intersects(x.scl_lo, x.scl_hi, y.scl_lo, y.scl_hi) ||
         Intersects(x.nib_lo, x.nib_hi, y.scl_lo, y.scl_hi) ||
         Intersects(x.scl_lo, x.scl_hi, y.nib_lo, y.nib_hi);
}

// ---- Worker job descriptors (preallocated in the predictor; one in flight)
//
// A job is one quantized activation vector plus one or two disjoint output
// row ranges over whole matrices. The runner picks the W8 or W4 range kernel
// (the exact per-row kernels the sequential paths use), so a row's result is
// independent of which thread evaluates it.
struct MtpRangePart {
  const MtpMatrix* m;
  float* y;
  int r0;
  int n_rows;
};

struct MtpMatvecJob {
  const int8_t* qx;
  float sx;
  bool i4;  // W4 dynamic-A8 range kernel instead of W8
  MtpRangePart parts[2];
  // Worker-side diagnostics (read by the caller after Join).
  int64_t compute_ns;
  int64_t rows;
  int cpu;
  MtpKernelCounters kc;
};

void MtpMatvecJobRun(void* ctx) {
  MtpMatvecJob* j = static_cast<MtpMatvecJob*>(ctx);
  MtpKernelCounters before = MtpThreadKernelCounters();
  int64_t t0 = NowNs();
  int64_t rows = 0;
  for (int i = 0; i < 2; i++) {
    const MtpRangePart& p = j->parts[i];
    if (p.n_rows > 0) {
      if (j->i4) {
        MatVecQ4A8Range(p.y, p.m->q4, p.m->q4_scales, j->qx, j->sx, p.r0,
                        p.n_rows, p.m->cols);
      } else {
        MatVecA8Range(p.y, p.m->q8, p.m->q8_scales, j->qx, j->sx, p.r0,
                      p.n_rows, p.m->cols);
      }
      rows += p.n_rows;
    }
  }
  j->compute_ns = NowNs() - t0;
  j->rows = rows;
  j->cpu = CurrentCpu();
  MtpKernelCounters after = MtpThreadKernelCounters();
  j->kc.quantize_calls = after.quantize_calls - before.quantize_calls;
  j->kc.sdot_rows = after.sdot_rows - before.sdot_rows;
  j->kc.scalar_rows = after.scalar_rows - before.scalar_rows;
}

struct MtpArgmaxJob {
  const MtpMatrix* m;
  const int8_t* qx;
  float sx;
  int r0;
  int n_rows;
  bool i4;
  int best;
  float bestv;
  // Worker-side diagnostics (read by the caller after Join).
  int64_t compute_ns;
  int cpu;
  MtpKernelCounters kc;
};

void MtpArgmaxJobRun(void* ctx) {
  MtpArgmaxJob* j = static_cast<MtpArgmaxJob*>(ctx);
  MtpKernelCounters before = MtpThreadKernelCounters();
  int64_t t0 = NowNs();
  if (j->i4) {
    j->best = ArgMaxQ4A8Range(j->m->q4, j->m->q4_scales, j->qx, j->sx, j->r0,
                              j->n_rows, j->m->cols, &j->bestv);
  } else {
    j->best = ArgMaxA8Range(j->m->q8, j->m->q8_scales, j->qx, j->sx, j->r0,
                            j->n_rows, j->m->cols, &j->bestv);
  }
  j->compute_ns = NowNs() - t0;
  j->cpu = CurrentCpu();
  MtpKernelCounters after = MtpThreadKernelCounters();
  j->kc.quantize_calls = after.quantize_calls - before.quantize_calls;
  j->kc.sdot_rows = after.sdot_rows - before.sdot_rows;
  j->kc.scalar_rows = after.scalar_rows - before.scalar_rows;
}

}  // namespace

// ---- MtpWorkerPool ----

MtpWorkerPool::~MtpWorkerPool() { Stop(); }

bool MtpWorkerPool::Start() {
  if (started_.load(std::memory_order_acquire)) return true;
  // Match the caller's scheduling class so the worker is not demoted to an
  // efficiency core / background QoS (which would starve the split). The
  // nice value is re-published every FrameBegin (see Loop) so later
  // priority changes on the caller propagate too.
  desired_nice_.store(getpriority(PRIO_PROCESS, 0),
                      std::memory_order_relaxed);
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
  // Hot path: plain slot stores ordered by the ticket's release publish.
  // The worker either spins on the ticket (frame active) or was woken by
  // FrameBegin's notify before the first Post of the frame; the mutex/
  // condition variable are never touched per region. The mutex edge below
  // is a belt-and-braces wake for a Post issued outside a frame bracket:
  // a worker about to park holds mu_ between its predicate check and its
  // wait, so this ordering cannot lose the wakeup.
  fn_ = fn;
  ctx_ = ctx;
  seq_.fetch_add(1, std::memory_order_acq_rel);
  if (!frame_active_.load(std::memory_order_acquire)) {
    {
      std::lock_guard<std::mutex> lk(mu_);
    }
    cv_wake_.notify_all();
  }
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
    // Safety net only: an intra-frame worker should never be gone 2 ms.
    std::unique_lock<std::mutex> lk(mu_);
    cv_done_.wait(lk, [this, want] {
      return done_seq_.load(std::memory_order_acquire) >= want;
    });
  }
  sync_ns_.fetch_add(NowNs() - t0, std::memory_order_relaxed);
}

void MtpWorkerPool::FrameBegin() {
#if defined(__APPLE__) || defined(__linux__)
  // Re-publish the caller's CURRENT nice every frame so the worker mirrors
  // priority changes made after Start() (e.g. the synthesis thread's -16).
  desired_nice_.store(getpriority(PRIO_PROCESS, 0),
                      std::memory_order_relaxed);
#endif
  {
    std::lock_guard<std::mutex> lk(mu_);
    frame_active_.store(true, std::memory_order_release);
  }
  cv_wake_.notify_all();
}

void MtpWorkerPool::FrameEnd() {
  frame_active_.store(false, std::memory_order_release);
}

void MtpWorkerPool::Loop() {
#if defined(__APPLE__)
  // std::thread defaults to a low QoS class on Darwin; pin the worker to
  // the interactive class so it shares performance cores with the caller.
  pthread_set_qos_class_self_np(QOS_CLASS_USER_INTERACTIVE, 0);
#endif
#if defined(__linux__)
  pthread_setname_np(pthread_self(), "mtp-cp-worker");
  worker_tid_.store((long)syscall(SYS_gettid), std::memory_order_release);
#endif
  // No phase timing on the worker: MtpTiming keeps main-thread wall clock
  // (including the join wait), which is what the j1/j2 comparison measures.
  MtpSetPhaseTiming(nullptr);
  uint32_t last = 0;
  for (;;) {
    if (seq_.load(std::memory_order_acquire) == last) {
      if (frame_active_.load(std::memory_order_acquire)) {
        // Intra-frame: stay hot through the sequential phases; a frame is
        // tens of milliseconds, so this spin is bounded by FrameEnd.
        while (seq_.load(std::memory_order_acquire) == last &&
               !stop_.load(std::memory_order_acquire)) {
          SpinPause();
        }
      } else {
        // Between frames: short idle spin, then park until FrameBegin.
        const int64_t spin_until = NowNs() + kWorkerIdleSpinNs;
        while (NowNs() < spin_until) {
          if (seq_.load(std::memory_order_acquire) != last) break;
          if (stop_.load(std::memory_order_acquire)) break;
          SpinPause();
        }
        if (seq_.load(std::memory_order_acquire) == last &&
            !stop_.load(std::memory_order_acquire)) {
          std::unique_lock<std::mutex> lk(mu_);
          // frame_active_ in the predicate (and FrameBegin setting it under
          // the same mutex) guarantees a parked worker is released by the
          // per-frame wake, not only by a job ticket. Re-evaluate at the
          // loop top afterwards: a wake by frame_active_ alone must lead
          // back into the hot spin, never straight to the job slot (which
          // would still be empty for the frame's first region).
          cv_wake_.wait(lk, [this, &last] {
            return seq_.load(std::memory_order_acquire) != last ||
                   stop_.load(std::memory_order_acquire) ||
                   frame_active_.load(std::memory_order_acquire);
          });
          continue;
        }
      }
    }
    if (stop_.load(std::memory_order_acquire) &&
        seq_.load(std::memory_order_acquire) == last) {
      break;
    }
    last = seq_.load(std::memory_order_acquire);
    // Mirror the caller's nice value (published per frame by FrameBegin).
    int nice = desired_nice_.load(std::memory_order_relaxed);
    if (nice != -1000 && nice != applied_nice_) {
#if defined(__APPLE__) || defined(__linux__)
      setpriority(PRIO_PROCESS, 0, nice);
#endif
      applied_nice_ = nice;
    }
    void (*fn)(void*) = fn_;
    void* ctx = ctx_;
    fn(ctx);
    done_seq_.store(last, std::memory_order_release);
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
  if ((backend == kMtpQ4 || backend == kMtpQ4Sdot || backend == kMtpQ4Scalar) &&
      !w->HasQ4()) {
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
  if ((backend == kMtpI8Sdot || backend == kMtpQ4Sdot) && p->threads_ >= 2) {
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

bool MtpPredictor::SetAffinity(int main_cpu, int worker_cpu) {
  pin_main_ = main_cpu;
  pin_worker_ = worker_cpu;
#if defined(__linux__)
  bool ok = true;
  // The caller-side pin must NOT be applied here: this runs on the engine
  // loader thread, while PredictFrame later executes on the synthesis
  // thread. pin_main_ is applied frame-scoped inside PredictFrame (and the
  // original mask restored afterwards so the rest of the synthesis loop —
  // Talker, codec orchestration — stays unpinned).
  if (worker_cpu >= 0) {
    long tid = pool_.worker_tid();
    for (int i = 0; i < 1000 && tid == 0; i++) {
      std::this_thread::yield();
      tid = pool_.worker_tid();
    }
    if (tid == 0) return false;
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(worker_cpu, &set);
    ok = sched_setaffinity((pid_t)tid, sizeof(set), &set) == 0 && ok;
  }
  return ok;
#else
  return main_cpu < 0 && worker_cpu < 0;
#endif
}

void MtpPredictor::ApplyMainPinScoped() {
#if defined(__linux__)
  if (pin_main_ < 0 || main_pin_active_) return;
  cpu_set_t pin;
  CPU_ZERO(&pin);
  CPU_SET(pin_main_, &pin);
  if (sched_getaffinity(0, sizeof(saved_main_mask_), &saved_main_mask_) == 0 &&
      sched_setaffinity(0, sizeof(pin), &pin) == 0) {
    main_pin_active_ = true;  // restored in RestoreMainPinScoped()
  }
#endif
}

void MtpPredictor::RestoreMainPinScoped() {
#if defined(__linux__)
  if (!main_pin_active_) return;
  sched_setaffinity(0, sizeof(saved_main_mask_), &saved_main_mask_);
  main_pin_active_ = false;
#endif
}

void MtpPredictor::Gemv(const MtpMatrix& m, const float* x, float* y) const {
  if (backend_ == kMtpI8Sdot) {
    MatVecA8(y, m.q8, m.q8_scales, x, m.rows, m.cols);
  } else if (backend_ == kMtpI8Scalar) {
    MatVecA8Scalar(y, m.q8, m.q8_scales, x, m.rows, m.cols);
  } else if (backend_ == kMtpQ4Sdot) {
    MatVecQ4A8(y, m.q4, m.q4_scales, x, m.rows, m.cols);
  } else if (backend_ == kMtpQ4Scalar) {
    MatVecQ4A8Scalar(y, m.q4, m.q4_scales, x, m.rows, m.cols);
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
  } else if (backend_ == kMtpQ4Sdot) {
    return ArgMaxMatVecQ4A8(m.q4, m.q4_scales, x, m.rows, m.cols);
  } else if (backend_ == kMtpQ4Scalar) {
    return ArgMaxMatVecQ4A8Scalar(m.q4, m.q4_scales, x, m.rows, m.cols);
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
// identical per-backend range kernel, and join. Because rows are independent
// and the int32 block dot is exact, outputs are bit-for-bit equal to j1.
// Each helper also feeds MtpSplitDiag: region count, main/worker compute
// and wait time, rows per side, kernel dispatch counters, CPU placement,
// and a byte-span overlap check on the concurrent weight ranges.

void MtpPredictor::DiagMainCpu() {
  int cpu = CurrentCpu();
  if (cpu < 0) return;
  if (last_main_cpu_ != -1 && cpu != last_main_cpu_) diag_.cpu_moves_main++;
  last_main_cpu_ = cpu;
  diag_.main_cpu = cpu;
}

void MtpPredictor::DiagWorkerJob(int64_t compute_ns, int64_t rows, int cpu,
                                 const MtpKernelCounters& kc) {
  diag_.worker_ns += compute_ns;
  diag_.rows_worker += rows;
  diag_.quant_worker += (int32_t)kc.quantize_calls;
  diag_.sdot_rows_worker += kc.sdot_rows;
  diag_.scalar_rows += kc.scalar_rows;
  if (cpu >= 0) {
    if (last_worker_cpu_ != -1 && cpu != last_worker_cpu_) {
      diag_.cpu_moves_worker++;
    }
    last_worker_cpu_ = cpu;
    diag_.worker_cpu = cpu;
  }
}

void MtpPredictor::GemvQkvSplit(const MtpMatrix& q, const MtpMatrix& k,
                                const MtpMatrix& v, const float* x) {
  {
    MtpPhaseScope _t(&MtpPhaseTiming::quantize_ns);
    sx_ = QuantizeActA8(qx_, x, q.cols);
  }
  MtpPhaseScope _t(&MtpPhaseTiming::matvec_ns);
  diag_.regions++;
  DiagMainCpu();
  // 63/37 by rows (all three matrices share cols): the caller (fast core)
  // takes all of q plus a prefix of k; the worker takes the rest of k plus
  // all of v. Output ranges are disjoint prefix/suffix splits.
  const int main_rows = SplitMainRows(q.rows + k.rows + v.rows);
  const int k_main = main_rows - q.rows;
  diag_.overlaps +=
      PartsOverlap(q, 0, q.rows, k, k_main, k.rows - k_main, IsQ4Sdot()) ||
      PartsOverlap(q, 0, q.rows, v, 0, v.rows, IsQ4Sdot()) ||
      PartsOverlap(k, 0, k_main, k, k_main, k.rows - k_main, IsQ4Sdot()) ||
      PartsOverlap(k, 0, k_main, v, 0, v.rows, IsQ4Sdot());
  MtpMatvecJob job;
  job.qx = qx_;
  job.sx = sx_;
  job.i4 = IsQ4Sdot();
  job.parts[0] = {&k, k_, k_main, k.rows - k_main};
  job.parts[1] = {&v, v_, 0, v.rows};
  pool_.Post(MtpMatvecJobRun, &job);
  int64_t t0 = NowNs();
  MatvecRange(q, q_, 0, q.rows);
  MatvecRange(k, k_, 0, k_main);
  diag_.main_ns += NowNs() - t0;
  diag_.rows_main += q.rows + k_main;
  int64_t tj = NowNs();
  pool_.Join();
  diag_.wait_ns += NowNs() - tj;
  DiagWorkerJob(job.compute_ns, job.rows, job.cpu, job.kc);
}

void MtpPredictor::GemvRowSplit(const MtpMatrix& m, const float* x,
                                float* y) {
  {
    MtpPhaseScope _t(&MtpPhaseTiming::quantize_ns);
    sx_ = QuantizeActA8(qx_, x, m.cols);
  }
  MtpPhaseScope _t(&MtpPhaseTiming::matvec_ns);
  diag_.regions++;
  DiagMainCpu();
  // 63/37 prefix/suffix row split (see SplitMainRows).
  const int main_rows = SplitMainRows(m.rows);
  diag_.overlaps += PartsOverlap(m, 0, main_rows, m, main_rows,
                                 m.rows - main_rows, IsQ4Sdot());
  MtpMatvecJob job;
  job.qx = qx_;
  job.sx = sx_;
  job.i4 = IsQ4Sdot();
  job.parts[0] = {&m, y, main_rows, m.rows - main_rows};
  job.parts[1] = {nullptr, nullptr, 0, 0};
  pool_.Post(MtpMatvecJobRun, &job);
  int64_t t0 = NowNs();
  MatvecRange(m, y, 0, main_rows);
  diag_.main_ns += NowNs() - t0;
  diag_.rows_main += main_rows;
  int64_t tj = NowNs();
  pool_.Join();
  diag_.wait_ns += NowNs() - tj;
  DiagWorkerJob(job.compute_ns, job.rows, job.cpu, job.kc);
}

void MtpPredictor::GemvPairSplit(const MtpMatrix& a, float* ya,
                                 const MtpMatrix& b, float* yb,
                                 const float* x) {
  {
    MtpPhaseScope _t(&MtpPhaseTiming::quantize_ns);
    sx_ = QuantizeActA8(qx_, x, a.cols);
  }
  MtpPhaseScope _t(&MtpPhaseTiming::matvec_ns);
  diag_.regions++;
  DiagMainCpu();
  // 63/37 across the pair (same shapes): the caller takes all of a plus a
  // prefix of b; the worker takes the rest of b. Output buffers disjoint.
  const int main_rows = SplitMainRows(a.rows + b.rows);
  const int b_main = main_rows - a.rows;
  diag_.overlaps +=
      PartsOverlap(a, 0, a.rows, b, b_main, b.rows - b_main, IsQ4Sdot()) ||
      PartsOverlap(b, 0, b_main, b, b_main, b.rows - b_main, IsQ4Sdot());
  MtpMatvecJob job;
  job.qx = qx_;
  job.sx = sx_;
  job.i4 = IsQ4Sdot();
  job.parts[0] = {&b, yb, b_main, b.rows - b_main};
  job.parts[1] = {nullptr, nullptr, 0, 0};
  pool_.Post(MtpMatvecJobRun, &job);
  int64_t t0 = NowNs();
  MatvecRange(a, ya, 0, a.rows);
  MatvecRange(b, yb, 0, b_main);
  diag_.main_ns += NowNs() - t0;
  diag_.rows_main += a.rows + b_main;
  int64_t tj = NowNs();
  pool_.Join();
  diag_.wait_ns += NowNs() - tj;
  DiagWorkerJob(job.compute_ns, job.rows, job.cpu, job.kc);
}

int MtpPredictor::HeadArgmaxSplit(const MtpMatrix& m, const float* x) {
  {
    MtpPhaseScope _t(&MtpPhaseTiming::quantize_ns);
    sx_ = QuantizeActA8(qx_, x, m.cols);
  }
  MtpPhaseScope _t(&MtpPhaseTiming::argmax_ns);
  diag_.regions++;
  DiagMainCpu();
  // 63/37 prefix/suffix row split (see SplitMainRows).
  const int main_rows = SplitMainRows(m.rows);
  diag_.overlaps += PartsOverlap(m, 0, main_rows, m, main_rows,
                                 m.rows - main_rows, IsQ4Sdot());
  MtpArgmaxJob job;
  job.m = &m;
  job.qx = qx_;
  job.sx = sx_;
  job.r0 = main_rows;
  job.n_rows = m.rows - main_rows;
  job.i4 = IsQ4Sdot();
  job.best = 0;
  job.bestv = -INFINITY;
  pool_.Post(MtpArgmaxJobRun, &job);
  int64_t t0 = NowNs();
  float main_bestv;
  int main_best = ArgmaxRange(m, 0, main_rows, &main_bestv);
  diag_.main_ns += NowNs() - t0;
  diag_.rows_main += main_rows;
  int64_t tj = NowNs();
  pool_.Join();
  diag_.wait_ns += NowNs() - tj;
  DiagWorkerJob(job.compute_ns, (int64_t)job.n_rows, job.cpu, job.kc);
  // Combine preserving the sequential tie rule (smallest index wins): every
  // worker index is larger than every main index, so the worker's candidate
  // replaces the main one only on a strictly greater score.
  return job.bestv > main_bestv ? job.best : main_best;
}
void MtpPredictor::MatvecRange(const MtpMatrix& m, float* y, int r0,
                               int n_rows) const {
  if (backend_ == kMtpQ4Sdot) {
    MatVecQ4A8Range(y, m.q4, m.q4_scales, qx_, sx_, r0, n_rows, m.cols);
  } else {
    MatVecA8Range(y, m.q8, m.q8_scales, qx_, sx_, r0, n_rows, m.cols);
  }
}

int MtpPredictor::ArgmaxRange(const MtpMatrix& m, int r0, int n_rows,
                              float* bestv) const {
  if (backend_ == kMtpQ4Sdot) {
    return ArgMaxQ4A8Range(m.q4, m.q4_scales, qx_, sx_, r0, n_rows, m.cols,
                           bestv);
  }
  return ArgMaxA8Range(m.q8, m.q8_scales, qx_, sx_, r0, n_rows, m.cols,
                       bestv);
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
    GemvRowSplit(w->proj(layer, 3), attn_out_, proj_);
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
    GemvRowSplit(w->proj(layer, 6), gate_up_, proj_);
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
  diag_ = MtpSplitDiag();
  last_main_cpu_ = last_worker_cpu_ = -1;
  kc_frame_start_ = MtpThreadKernelCounters();
  ApplyMainPinScoped();  // pin the actual inference thread, this one
  if (parallel_) pool_.FrameBegin();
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
    codes[g] = parallel_ ? HeadArgmaxSplit(weights_->head(g), hidden_)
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
  // Main-thread kernel dispatch deltas for this frame (the worker's are
  // accumulated per job in DiagWorkerJob).
  MtpKernelCounters kend = MtpThreadKernelCounters();
  diag_.quant_main =
      (int32_t)(kend.quantize_calls - kc_frame_start_.quantize_calls);
  diag_.sdot_rows_main = kend.sdot_rows - kc_frame_start_.sdot_rows;
  diag_.scalar_rows += kend.scalar_rows - kc_frame_start_.scalar_rows;
  if (parallel_) {
    pool_.FrameEnd();
    // Per-thread scheduler state: the core-asymmetry evidence. Sampled at
    // frame end so the frequencies reflect the sustained DVFS state.
    MtpThreadSched ms = SchedInfoFor(0);
    MtpThreadSched ws = SchedInfoFor(pool_.worker_tid());
    diag_.main_nice = ms.nice;
    diag_.worker_nice = ws.nice;
    diag_.main_policy = ms.policy;
    diag_.worker_policy = ws.policy;
    diag_.main_affinity = ms.affinity;
    diag_.worker_affinity = ws.affinity;
    diag_.main_freq_khz = CpuFreqKhz(diag_.main_cpu);
    diag_.worker_freq_khz = CpuFreqKhz(diag_.worker_cpu);
  }
  // Restore the inference thread's original affinity AFTER sampling the
  // scheduler state, so the profiler reports the mask that was actually
  // active during the frame (e.g. a single-bit pin like 0x80 for CPU7).
  RestoreMainPinScoped();
  t.split = diag_;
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
