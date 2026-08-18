/*
 * mtp_gate_main.cpp - Host recurrent-token gate for the native MTP predictor.
 *
 * Usage:
 *   mtp_gate <weights.bin> <corpus.bin> [--backend fp32|q4] [--timing]
 *
 * Corpus format (dump_mtp_corpus.py):
 *   magic "MTPC", u16 version, u32 n_frames, u16 hidden,
 *   per frame: hidden f32[1024], cb0_embed f32[1024], codes i32[15].
 *
 * Exit code 0 only when every frame matches 15/15 (the production gate).
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <chrono>

#include "mtp_predictor.h"

namespace {

struct Corpus {
  int n = 0;
  float* hidden = nullptr;    // [n][1024]
  float* cb0_embed = nullptr; // [n][1024]
  int32_t* codes = nullptr;   // [n][15]
};

Corpus* LoadCorpus(const char* path) {
  FILE* f = fopen(path, "rb");
  if (!f) return nullptr;
  char magic[4];
  uint16_t version, hidden;
  uint32_t n;
  if (fread(magic, 1, 4, f) != 4 || memcmp(magic, "MTPC", 4) != 0 ||
      fread(&version, 2, 1, f) != 1 || version != 1 ||
      fread(&n, 4, 1, f) != 1 || fread(&hidden, 2, 1, f) != 1 ||
      hidden != 1024) {
    fclose(f);
    return nullptr;
  }
  Corpus* c = new Corpus();
  c->n = (int)n;
  c->hidden = (float*)malloc((size_t)n * 1024 * sizeof(float));
  c->cb0_embed = (float*)malloc((size_t)n * 1024 * sizeof(float));
  c->codes = (int32_t*)malloc((size_t)n * 15 * sizeof(int32_t));
  for (int i = 0; i < c->n; i++) {
    if (fread(c->hidden + (size_t)i * 1024, 4, 1024, f) != 1024 ||
        fread(c->cb0_embed + (size_t)i * 1024, 4, 1024, f) != 1024 ||
        fread(c->codes + (size_t)i * 15, 4, 15, f) != 15) {
      fclose(f);
      return c;  // truncated: caller sees n frames actually read
    }
  }
  fclose(f);
  return c;
}

}  // namespace

int main(int argc, char** argv) {
  if (argc < 3) {
    fprintf(stderr, "usage: mtp_gate <weights.bin> <corpus.bin> "
                    "[--backend fp32|q4|i8|i8sdot] [--timing]\n");
    return 2;
  }
  int backend = mtp::kMtpQ4;
  bool timing = false;
  for (int i = 3; i < argc; i++) {
    if (!strcmp(argv[i], "--backend") && i + 1 < argc) {
      if (!strcmp(argv[i + 1], "fp32")) backend = mtp::kMtpFp32;
      else if (!strcmp(argv[i + 1], "i8")) backend = mtp::kMtpI8;
      else if (!strcmp(argv[i + 1], "i8sdot")) backend = mtp::kMtpI8Sdot;
      else if (!strcmp(argv[i + 1], "i8scalar")) backend = mtp::kMtpI8Scalar;
      else backend = mtp::kMtpQ4;
      i++;
    } else if (!strcmp(argv[i], "--timing")) {
      timing = true;
    }
  }

  mtp::MtpPredictor* predictor = mtp::MtpPredictor::Create(argv[1], backend);
  if (!predictor) {
    fprintf(stderr, "failed to load weights/backend from %s\n", argv[1]);
    return 2;
  }
  Corpus* corpus = LoadCorpus(argv[2]);
  if (!corpus) {
    fprintf(stderr, "failed to load corpus %s\n", argv[2]);
    return 2;
  }

  int32_t actual[15];
  int frames_ok = 0, tokens_ok = 0;
  int first_fail_frame = -1, first_fail_pos = -1;
  int expected_at_fail = -1, actual_at_fail = -1;
  auto t0 = std::chrono::steady_clock::now();
  for (int i = 0; i < corpus->n; i++) {
    predictor->PredictFrame(corpus->hidden + (size_t)i * 1024,
                            corpus->cb0_embed + (size_t)i * 1024, actual);
    bool ok = true;
    for (int g = 0; g < 15; g++) {
      if (actual[g] != corpus->codes[(size_t)i * 15 + g]) {
        ok = false;
        if (first_fail_frame < 0) {
          first_fail_frame = i;
          first_fail_pos = g;
          expected_at_fail = corpus->codes[(size_t)i * 15 + g];
          actual_at_fail = actual[g];
        }
      } else {
        tokens_ok++;
      }
    }
    if (ok) frames_ok++;
  }
  auto ms = std::chrono::duration<double, std::milli>(
      std::chrono::steady_clock::now() - t0).count();

  const char* bname = backend == mtp::kMtpFp32 ? "fp32" :
                       backend == mtp::kMtpI8 ? "i8" :
                       backend == mtp::kMtpI8Sdot ? "i8sdot" :
                       backend == mtp::kMtpI8Scalar ? "i8scalar" : "q4";
  printf("backend=%s weights=%s corpus=%s frames=%d\n", bname, argv[1],
         argv[2], corpus->n);
  printf("exact frames: %d/%d\n", frames_ok, corpus->n);
  printf("exact tokens: %d/%d\n", tokens_ok, corpus->n * 15);
  if (first_fail_frame >= 0) {
    printf("first failure: frame=%d pos=%d (expected %d, got %d)\n",
           first_fail_frame, first_fail_pos, expected_at_fail,
           actual_at_fail);
  }
  printf("wall: %.1f ms total, %.3f ms/frame\n", ms,
         ms / (double)corpus->n);

  if (timing) {
    const mtp::MtpTiming& t = predictor->timing();
    printf("last-frame: total=%lld quantize=%lld matvec=%lld argmax=%lld "
           "attention=%lld norm_ffn=%lld sync=%lld ns\n",
           (long long)t.total_ns, (long long)t.quantize_ns,
           (long long)t.matvec_ns, (long long)t.argmax_ns,
           (long long)t.attention_ns, (long long)t.norm_ffn_ns,
           (long long)t.thread_sync_ns);
    printf("steps(ns):");
    for (int g = 0; g < 15; g++) printf(" %lld", (long long)t.step_ns[g]);
    printf("\n");
  }
  int rc = (frames_ok == corpus->n) ? 0 : 1;
  delete corpus;
  delete predictor;
  return rc;
}
