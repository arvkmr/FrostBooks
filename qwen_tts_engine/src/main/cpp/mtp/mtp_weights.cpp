/*
 * mtp_weights.cpp - packed-weight loader (see mtp_weights.h).
 */
#include "mtp_weights.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

namespace mtp {

namespace {

uint64_t Fnv1a64(const uint8_t* p, size_t n) {
  uint64_t h = 0xCBF29CE484222325ull;
  for (size_t i = 0; i < n; i++) {
    h ^= p[i];
    h *= 0x100000001B3ull;
  }
  return h;
}

constexpr size_t kHeaderSize = 128;

// Element counts in file order (must match pack_mtp_weights.py).
constexpr size_t kNorms = (kLayers * (kHidden + kHeadDim + kHeadDim +
                                      kHidden) + kHidden);
constexpr size_t kProjElems[kLayers * 7] = {
  2048*1024, 1024*1024, 1024*1024, 1024*2048, 3072*1024, 3072*1024, 1024*3072,
  2048*1024, 1024*1024, 1024*1024, 1024*2048, 3072*1024, 3072*1024, 1024*3072,
  2048*1024, 1024*1024, 1024*1024, 1024*2048, 3072*1024, 3072*1024, 1024*3072,
  2048*1024, 1024*1024, 1024*1024, 1024*2048, 3072*1024, 3072*1024, 1024*3072,
  2048*1024, 1024*1024, 1024*1024, 1024*2048, 3072*1024, 3072*1024, 1024*3072,
};
constexpr size_t kTableElems = kVocab * kHidden;  // heads and embeddings

int RowsOf(int which) {
  static const int kRows[7] = {2048, 1024, 1024, 1024, 3072, 3072, 1024};
  return kRows[which];
}
int ColsOf(int which) {
  static const int kCols[7] = {1024, 1024, 1024, 2048, 1024, 1024, 3072};
  return kCols[which];
}

}  // namespace

MtpWeights::~MtpWeights() {
  if (data_) free(data_);
}

MtpWeights* MtpWeights::Load(const char* path) {
  FILE* f = fopen(path, "rb");
  if (!f) return nullptr;
  // Read into a full-size buffer first: MtpHeader is packed (74 bytes) and
  // freading 128 bytes directly into it would clobber the stack.
  uint8_t hbuf[kHeaderSize];
  if (fread(hbuf, 1, kHeaderSize, f) != kHeaderSize) {
    fclose(f);
    return nullptr;
  }
  MtpHeader h;
  memcpy(&h, hbuf, sizeof(h));
  fseek(f, 0, SEEK_END);
  long file_size = ftell(f);
  fclose(f);
  if (memcmp(h.magic, "MTPN", 4) != 0 || h.version != 1 ||
      h.payload_bytes == 0 || h.payload_bytes > (uint64_t)file_size ||
      (size_t)file_size != kHeaderSize + h.payload_bytes) {
    return nullptr;
  }
  MtpWeights* w = new MtpWeights();
  w->header_ = h;
  w->data_size_ = (size_t)h.payload_bytes;
  w->data_ = (uint8_t*)malloc(w->data_size_);
  if (!w->data_) {
    delete w;
    return nullptr;
  }
  FILE* g = fopen(path, "rb");
  if (!g || fseek(g, kHeaderSize, SEEK_SET) != 0 ||
      fread(w->data_, 1, w->data_size_, g) != w->data_size_) {
    if (g) fclose(g);
    delete w;
    return nullptr;
  }
  fclose(g);
  if (Fnv1a64(w->data_, w->data_size_) != h.payload_checksum) {
    delete w;
    return nullptr;
  }
  // Validate dimensions against the compile-time contract.
  if (h.hidden != kHidden || h.layers != kLayers || h.n_heads != kHeads ||
      h.n_kv_heads != kKvHeads || h.head_dim != kHeadDim ||
      h.intermediate != kIntermediate || h.vocab != kVocab ||
      h.n_codebooks != kCodebooks || h.cache != kCache ||
      h.block_size != kBlock || h.quant_max != kQuantMax ||
      h.eps != kEps || h.rope_theta != kTheta) {
    delete w;
    return nullptr;
  }
  // Offsets: norms always first, then fp32, then q4.
  size_t off = 0;
  w->norm_off_ = off;
  off += kNorms * sizeof(float);
  if (w->HasFp32()) {
    w->fp32_off_ = off;
    size_t elems = kLayers * 7 * 0;  // computed below per tensor
    for (int l = 0; l < kLayers; l++)
      for (int p = 0; p < 7; p++) elems += kProjElems[l * 7 + p];
    elems += 2 * kCodebooks * kTableElems;  // heads + embeddings
    off += elems * sizeof(float);
  }
  if (w->HasQ4()) {
    w->q4_off_ = off;
    size_t bytes = 0;
    for (int l = 0; l < kLayers; l++)
      for (int p = 0; p < 7; p++) {
        int rows = RowsOf(p), cols = ColsOf(p);
        bytes += (size_t)rows * cols / 2;                    // nibbles
        bytes += (size_t)rows * (cols / kBlock) * sizeof(uint16_t);
      }
    for (int g = 0; g < kCodebooks; g++) {
      bytes += (size_t)kVocab * kHidden / 2;
      bytes += (size_t)kVocab * (kHidden / kBlock) * sizeof(uint16_t);
    }
    bytes += kCodebooks * ((size_t)kVocab * kHidden / 2 +
                           (size_t)kVocab * (kHidden / kBlock) *
                               sizeof(uint16_t));
    off += bytes;
  }
  if (w->HasI8()) {
    w->i8_off_ = off;
    size_t bytes = 0;
    for (int l = 0; l < kLayers; l++)
      for (int p = 0; p < 7; p++) {
        int rows = RowsOf(p), cols = ColsOf(p);
        bytes += (size_t)rows * cols + (size_t)rows * sizeof(float);
      }
    for (int g = 0; g < kCodebooks; g++) {
      bytes += (size_t)kVocab * kHidden + (size_t)kVocab * sizeof(float);
    }
    bytes += kCodebooks * ((size_t)kVocab * kHidden +
                           (size_t)kVocab * sizeof(float));
    off += bytes;
  }
  if (off != w->data_size_) {
    delete w;
    return nullptr;
  }
  return w;
}

const float* MtpWeights::norm(int layer, int which) const {
  static const int kLens[4] = {kHidden, kHeadDim, kHeadDim, kHidden};
  const float* base = (const float*)(data_ + norm_off_);
  size_t off = 0;
  for (int l = 0; l < layer; l++)
    for (int w = 0; w < 4; w++) off += kLens[w];
  for (int w = 0; w < which; w++) off += kLens[w];
  return base + off;
}

const float* MtpWeights::final_norm() const {
  const float* base = (const float*)(data_ + norm_off_);
  size_t off = kNorms - kHidden;
  return base + off;
}

MtpMatrix MtpWeights::proj(int layer, int which) const {
  MtpMatrix m;
  m.rows = RowsOf(which);
  m.cols = ColsOf(which);
  if (HasFp32()) {
    const float* base = (const float*)(data_ + fp32_off_);
    size_t off = 0;
    for (int l = 0; l < layer; l++)
      for (int p = 0; p < 7; p++) off += kProjElems[l * 7 + p];
    for (int p = 0; p < which; p++) off += kProjElems[layer * 7 + p];
    m.f32 = base + off;
  }
  if (HasQ4()) {
    const uint8_t* base = data_ + q4_off_;
    size_t off = 0;
    for (int l = 0; l < layer; l++)
      for (int p = 0; p < 7; p++) {
        int rows = RowsOf(p), cols = ColsOf(p);
        off += (size_t)rows * cols / 2 +
               (size_t)rows * (cols / kBlock) * sizeof(uint16_t);
      }
    for (int p = 0; p < which; p++) {
      int rows = RowsOf(p), cols = ColsOf(p);
      off += (size_t)rows * cols / 2 +
             (size_t)rows * (cols / kBlock) * sizeof(uint16_t);
    }
    m.q4 = base + off;
    m.q4_scales = (const uint16_t*)(m.q4 + (size_t)m.rows * m.cols / 2);
  }
  if (HasI8()) {
    const uint8_t* base = data_ + i8_off_;
    size_t off = 0;
    for (int l = 0; l < layer; l++)
      for (int p = 0; p < 7; p++)
        off += (size_t)RowsOf(p) * ColsOf(p) + (size_t)RowsOf(p) * sizeof(float);
    for (int p = 0; p < which; p++)
      off += (size_t)RowsOf(p) * ColsOf(p) + (size_t)RowsOf(p) * sizeof(float);
    m.q8 = (const int8_t*)(base + off);
    m.q8_scales = (const float*)(base + off + (size_t)m.rows * m.cols);
  }
  return m;
}

MtpMatrix MtpWeights::head(int g) const {
  MtpMatrix m;
  m.rows = kVocab;
  m.cols = kHidden;
  if (HasFp32()) {
    const float* base = (const float*)(data_ + fp32_off_);
    size_t off = 0;
    for (int l = 0; l < kLayers; l++)
      for (int p = 0; p < 7; p++) off += kProjElems[l * 7 + p];
    off += (size_t)g * kTableElems;
    m.f32 = base + off;
  }
  if (HasQ4()) {
    const uint8_t* base = data_ + q4_off_;
    size_t off = 0;
    for (int l = 0; l < kLayers; l++)
      for (int p = 0; p < 7; p++) {
        int rows = RowsOf(p), cols = ColsOf(p);
        off += (size_t)rows * cols / 2 +
               (size_t)rows * (cols / kBlock) * sizeof(uint16_t);
      }
    off += (size_t)g * ((size_t)kVocab * kHidden / 2 +
                        (size_t)kVocab * (kHidden / kBlock) *
                            sizeof(uint16_t));
    m.q4 = base + off;
    m.q4_scales = (const uint16_t*)(m.q4 + (size_t)m.rows * m.cols / 2);
  }
  if (HasI8()) {
    const uint8_t* base = data_ + i8_off_;
    size_t off = 0;
    for (int l = 0; l < kLayers; l++)
      for (int p = 0; p < 7; p++)
        off += (size_t)RowsOf(p) * ColsOf(p) + (size_t)RowsOf(p) * sizeof(float);
    off += (size_t)g * ((size_t)kVocab * kHidden + (size_t)kVocab * sizeof(float));
    m.q8 = (const int8_t*)(base + off);
    m.q8_scales = (const float*)(base + off + (size_t)m.rows * m.cols);
  }
  return m;
}

MtpMatrix MtpWeights::embedding(int g) const {
  MtpMatrix m;
  m.rows = kVocab;
  m.cols = kHidden;
  if (HasFp32()) {
    const float* base = (const float*)(data_ + fp32_off_);
    size_t off = 0;
    for (int l = 0; l < kLayers; l++)
      for (int p = 0; p < 7; p++) off += kProjElems[l * 7 + p];
    off += (size_t)kCodebooks * kTableElems;  // heads
    off += (size_t)g * kTableElems;
    m.f32 = base + off;
  }
  if (HasQ4()) {
    const uint8_t* base = data_ + q4_off_;
    size_t off = 0;
    for (int l = 0; l < kLayers; l++)
      for (int p = 0; p < 7; p++) {
        int rows = RowsOf(p), cols = ColsOf(p);
        off += (size_t)rows * cols / 2 +
               (size_t)rows * (cols / kBlock) * sizeof(uint16_t);
      }
    off += (size_t)kCodebooks * ((size_t)kVocab * kHidden / 2 +
                                 (size_t)kVocab * (kHidden / kBlock) *
                                     sizeof(uint16_t));
    off += (size_t)g * ((size_t)kVocab * kHidden / 2 +
                        (size_t)kVocab * (kHidden / kBlock) *
                            sizeof(uint16_t));
    m.q4 = base + off;
    m.q4_scales = (const uint16_t*)(m.q4 + (size_t)m.rows * m.cols / 2);
  }
  if (HasI8()) {
    const uint8_t* base = data_ + i8_off_;
    size_t off = 0;
    for (int l = 0; l < kLayers; l++)
      for (int p = 0; p < 7; p++)
        off += (size_t)RowsOf(p) * ColsOf(p) + (size_t)RowsOf(p) * sizeof(float);
    off += (size_t)kCodebooks * ((size_t)kVocab * kHidden +
                                 (size_t)kVocab * sizeof(float));
    off += (size_t)g * ((size_t)kVocab * kHidden + (size_t)kVocab * sizeof(float));
    m.q8 = (const int8_t*)(base + off);
    m.q8_scales = (const float*)(base + off + (size_t)m.rows * m.cols);
  }
  return m;
}

}  // namespace mtp
