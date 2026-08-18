/*
 * mtp_weights.h - MTP Code Predictor packed-weight loader.
 *
 * Loads the versioned binary produced by
 * qwen_tts_engine/tools/pack_mtp_weights.py. The file is self-describing
 * (magic, version, dimensions, per-section flags, FNV-1a checksum) so an
 * incompatible artifact fails fast at load time instead of at inference.
 */
#ifndef MTP_WEIGHTS_H
#define MTP_WEIGHTS_H

#include <stddef.h>
#include <stdint.h>

namespace mtp {

// Model contract shared with conversion/export_mtp_frame.py.
static constexpr int kLayers = 5;
static constexpr int kHeads = 16;
static constexpr int kKvHeads = 8;
static constexpr int kHeadDim = 128;
static constexpr int kHidden = 1024;
static constexpr int kIntermediate = 3072;
static constexpr int kVocab = 2048;
static constexpr int kCodebooks = 15;
static constexpr int kCache = 16;
static constexpr int kBlock = 32;
static constexpr int kQuantMax = 7;
static constexpr float kEps = 1e-6f;
static constexpr float kTheta = 1e6f;
static constexpr int kQDim = kHeads * kHeadDim;      // 2048
static constexpr int kKvDim = kKvHeads * kHeadDim;   // 1024

#if defined(_MSC_VER)
#define MTP_PACKED_STRUCT(name) __pragma(pack(push, 1)) struct name __pragma(pack(pop))
#else
#define MTP_PACKED_STRUCT(name) struct __attribute__((packed)) name
#endif

MTP_PACKED_STRUCT(MtpHeader) {
  char magic[4];
  uint16_t version;
  uint16_t flags;  // bit0: fp32, bit1: q4, bit2: i8
  uint16_t hidden, layers, n_heads, n_kv_heads, head_dim, intermediate;
  uint16_t vocab, n_codebooks, cache, block_size, quant_max;
  float eps, rope_theta;
  uint32_t reserved[4];
  uint64_t payload_bytes;
  uint64_t payload_checksum;
};

// One (rows x cols) row-major matrix in either precision.
struct MtpMatrix {
  const float* f32 = nullptr;       // FP32 mode
  const uint8_t* q4 = nullptr;      // Q4 mode: packed nibbles (rows*cols/2)
  const uint16_t* q4_scales = nullptr;  // Q4 mode: fp16 [rows, cols/32]
  const int8_t* q8 = nullptr;        // I8 mode: int8 [rows, cols]
  const float* q8_scales = nullptr;  // I8 mode: fp32 per-row [rows]
  int rows = 0, cols = 0;
};

class MtpWeights {
 public:
  ~MtpWeights();
  MtpWeights(const MtpWeights&) = delete;
  MtpWeights& operator=(const MtpWeights&) = delete;

  // Loads and validates the packed binary. Returns nullptr on any mismatch.
  static MtpWeights* Load(const char* path);

  bool HasFp32() const { return (header_.flags & 1) != 0; }
  bool HasQ4() const { return (header_.flags & 2) != 0; }
  bool HasI8() const { return (header_.flags & 4) != 0; }

  const float* norm(int layer, int which) const;  // which: 0=input,1=q,2=k,3=post
  const float* final_norm() const;

  MtpMatrix proj(int layer, int which) const;  // 0=q,1=k,2=v,3=o,4=gate,5=up,6=down
  MtpMatrix head(int g) const;                 // g in [0,15)
  MtpMatrix embedding(int g) const;            // g in [0,15)

  const MtpHeader& header() const { return header_; }

 private:
  MtpWeights() = default;
  MtpHeader header_ = {};
  uint8_t* data_ = nullptr;   // owned copy (host) or mmap base
  size_t data_size_ = 0;
  size_t norm_off_ = 0;
  size_t fp32_off_ = 0;       // transformer + heads + embeddings (fp32)
  size_t q4_off_ = 0;         // transformer + heads + embeddings (q4)
  size_t i8_off_ = 0;         // transformer + heads + embeddings (i8)
};

}  // namespace mtp

#endif  // MTP_WEIGHTS_H
