/*
 * mtp_predictor.cpp - Native MTP Code Predictor (see mtp_predictor.h).
 */
#include "mtp_predictor.h"

#include <chrono>
#include <math.h>
#include <string.h>

#include "mtp_kernels.h"

namespace mtp {

namespace {

// 1/sqrt(128), the standard attention scale.
constexpr float kAttnScale = 0.08838834764831845f;

}  // namespace

MtpPredictor::~MtpPredictor() {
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

// One transformer layer body. x is the residual stream (in/out), x_norm is
// scratch that holds RMSNorm(x) on entry and the next layer's norm on exit.
void MtpPredictor::LayerBody(int layer, int pos) {
  MtpWeights* w = weights_;
  const float* x_norm = x_norm_;

  // --- QKV projections ---
  Gemv(w->proj(layer, 0), x_norm, q_);
  Gemv(w->proj(layer, 1), x_norm, k_);
  Gemv(w->proj(layer, 2), x_norm, v_);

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
  Gemv(w->proj(layer, 3), attn_out_, proj_);
  for (int i = 0; i < kHidden; i++) x_[i] += proj_[i];
  RmsNorm(x_norm_, x_, w->norm(layer, 3), kHidden, kEps);

  // --- SwiGLU FFN: gate+up, silu, down ---
  Gemv(w->proj(layer, 4), x_norm_, gate_up_);
  Gemv(w->proj(layer, 5), x_norm_, gate_up_ + kIntermediate);
  SwiGLU(gate_up_, swiglu_tmp_, kIntermediate);
  Gemv(w->proj(layer, 6), gate_up_, proj_);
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
    codes[g] = HeadArgmax(weights_->head(g), hidden_);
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
  t.thread_sync_ns = 0;
  timing_ = t;
  return 0;
}

void MtpDebug::Snapshot(MtpPredictor* p, float* x, float* hidden, int* codes) {
  memcpy(x, p->x_, mtp::kHidden * sizeof(float));
  memcpy(hidden, p->hidden_, mtp::kHidden * sizeof(float));
  for (int i = 0; i < 15; i++) codes[i] = 0;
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
