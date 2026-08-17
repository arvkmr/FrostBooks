/*
 * Copyright 2026 The Google AI Edge Authors. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#include <arm_neon.h>
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>

namespace {

constexpr int kHeads = 15;
constexpr int kVocab = 2048;
constexpr int kHidden = 1024;
constexpr int kTopK = 50;

float HeadLogit(const float* weights, const float* hidden) {
  float32x4_t sum0 = vdupq_n_f32(0.0f);
  float32x4_t sum1 = vdupq_n_f32(0.0f);
  float32x4_t sum2 = vdupq_n_f32(0.0f);
  float32x4_t sum3 = vdupq_n_f32(0.0f);
  for (int col = 0; col < kHidden; col += 16) {
    sum0 = vfmaq_f32(sum0, vld1q_f32(weights + col),
                     vld1q_f32(hidden + col));
    sum1 = vfmaq_f32(sum1, vld1q_f32(weights + col + 4),
                     vld1q_f32(hidden + col + 4));
    sum2 = vfmaq_f32(sum2, vld1q_f32(weights + col + 8),
                     vld1q_f32(hidden + col + 8));
    sum3 = vfmaq_f32(sum3, vld1q_f32(weights + col + 12),
                     vld1q_f32(hidden + col + 12));
  }
  return vaddvq_f32(vaddq_f32(vaddq_f32(sum0, sum1),
                               vaddq_f32(sum2, sum3)));
}

int32_t Int8Dot(const int8_t* weights, const int8_t* hidden) {
  int32x4_t sum = vdupq_n_s32(0);
  for (int col = 0; col < kHidden; col += 16) {
    const int8x16_t w = vld1q_s8(weights + col);
    const int8x16_t h = vld1q_s8(hidden + col);
    sum = vaddq_s32(sum, vpaddlq_s16(
        vmull_s8(vget_low_s8(w), vget_low_s8(h))));
    sum = vaddq_s32(sum, vpaddlq_s16(
        vmull_s8(vget_high_s8(w), vget_high_s8(h))));
  }
  return vaddvq_s32(sum);
}

float QuantizeHidden(const float* hidden, int8_t* quantized) {
  float32x4_t maximum = vdupq_n_f32(0.0f);
  for (int col = 0; col < kHidden; col += 4) {
    maximum = vmaxq_f32(maximum, vabsq_f32(vld1q_f32(hidden + col)));
  }
  const float max_abs = vmaxvq_f32(maximum);
  const float scale = max_abs > 0.0f ? max_abs / 127.0f : 1.0f;
  const float inverse = 1.0f / scale;
  for (int col = 0; col < kHidden; ++col) {
    const int value = static_cast<int>(std::nearbyint(hidden[col] * inverse));
    quantized[col] = static_cast<int8_t>(
        value < -127 ? -127 : (value > 127 ? 127 : value));
  }
  return scale;
}

void SiftMinHeap(float* scores, int* ids, int start, int size) {
  int root = start;
  while (true) {
    const int left = root * 2 + 1;
    if (left >= size) return;
    int child = left;
    const int right = left + 1;
    if (right < size && scores[right] < scores[left]) child = right;
    if (scores[root] <= scores[child]) return;
    const float score = scores[root];
    scores[root] = scores[child];
    scores[child] = score;
    const int id = ids[root];
    ids[root] = ids[child];
    ids[child] = id;
    root = child;
  }
}

void MtpHeadLogits(JNIEnv* env, jobject, jobject heads_buffer,
                   jint head_index, jfloatArray hidden_array,
                   jfloatArray logits_array) {
  if (head_index < 0 || head_index >= kHeads ||
      env->GetArrayLength(hidden_array) != kHidden ||
      env->GetArrayLength(logits_array) != kVocab) {
    jclass exception = env->FindClass("java/lang/IllegalArgumentException");
    env->ThrowNew(exception, "invalid MTP head index or tensor shape");
    return;
  }

  const auto* all_heads = static_cast<const float*>(
      env->GetDirectBufferAddress(heads_buffer));
  const jlong head_elements = env->GetDirectBufferCapacity(heads_buffer);
  if (all_heads == nullptr ||
      head_elements != static_cast<jlong>(kHeads) * kVocab * kHidden) {
    jclass exception = env->FindClass("java/lang/IllegalArgumentException");
    env->ThrowNew(exception,
                  "MTP heads must be a direct [15,2048,1024] FloatBuffer");
    return;
  }

  jfloat* hidden = env->GetFloatArrayElements(hidden_array, nullptr);
  jfloat* logits = env->GetFloatArrayElements(logits_array, nullptr);
  if (hidden == nullptr || logits == nullptr) {
    if (hidden != nullptr) env->ReleaseFloatArrayElements(hidden_array, hidden, JNI_ABORT);
    if (logits != nullptr) env->ReleaseFloatArrayElements(logits_array, logits, 0);
    return;
  }

  const float* head = all_heads +
      static_cast<std::size_t>(head_index) * kVocab * kHidden;
  for (int row = 0; row < kVocab; ++row) {
    const float* weights = head + static_cast<std::size_t>(row) * kHidden;
    logits[row] = HeadLogit(weights, hidden);
  }

  env->ReleaseFloatArrayElements(hidden_array, hidden, JNI_ABORT);
  env->ReleaseFloatArrayElements(logits_array, logits, 0);
}

jint MtpHeadSample(JNIEnv* env, jobject, jobject heads_buffer,
                   jint head_index, jfloatArray hidden_array,
                   jfloat temperature, jdouble random_unit) {
  if (head_index < 0 || head_index >= kHeads ||
      env->GetArrayLength(hidden_array) != kHidden ||
      !std::isfinite(temperature) || temperature <= 0.0f ||
      !std::isfinite(random_unit) || random_unit < 0.0 || random_unit >= 1.0) {
    jclass exception = env->FindClass("java/lang/IllegalArgumentException");
    env->ThrowNew(exception, "invalid MTP sampling arguments");
    return 0;
  }
  const auto* all_heads = static_cast<const float*>(
      env->GetDirectBufferAddress(heads_buffer));
  const jlong head_elements = env->GetDirectBufferCapacity(heads_buffer);
  if (all_heads == nullptr ||
      head_elements != static_cast<jlong>(kHeads) * kVocab * kHidden) {
    jclass exception = env->FindClass("java/lang/IllegalArgumentException");
    env->ThrowNew(exception,
                  "MTP heads must be a direct [15,2048,1024] FloatBuffer");
    return 0;
  }

  jfloat* hidden = env->GetFloatArrayElements(hidden_array, nullptr);
  if (hidden == nullptr) return 0;
  const float* head = all_heads +
      static_cast<std::size_t>(head_index) * kVocab * kHidden;
  float scores[kTopK];
  int ids[kTopK];
  for (int row = 0; row < kVocab; ++row) {
    const float score = HeadLogit(
        head + static_cast<std::size_t>(row) * kHidden, hidden);
    if (row < kTopK) {
      scores[row] = score;
      ids[row] = row;
      if (row == kTopK - 1) {
        for (int i = kTopK / 2 - 1; i >= 0; --i) {
          SiftMinHeap(scores, ids, i, kTopK);
        }
      }
    } else if (score > scores[0]) {
      scores[0] = score;
      ids[0] = row;
      SiftMinHeap(scores, ids, 0, kTopK);
    }
  }
  env->ReleaseFloatArrayElements(hidden_array, hidden, JNI_ABORT);

  double max_scaled = -INFINITY;
  for (int i = 0; i < kTopK; ++i) {
    const double scaled = scores[i] / static_cast<double>(temperature);
    if (scaled > max_scaled) max_scaled = scaled;
  }
  double weights[kTopK];
  double total = 0.0;
  for (int i = 0; i < kTopK; ++i) {
    weights[i] = std::exp(
        scores[i] / static_cast<double>(temperature) - max_scaled);
    total += weights[i];
  }
  double sample = random_unit * total;
  for (int i = 0; i < kTopK; ++i) {
    sample -= weights[i];
    if (sample <= 0.0) return ids[i];
  }
  return ids[kTopK - 1];
}

bool ValidateInt8Heads(JNIEnv* env, jobject heads_buffer, jobject scales_buffer,
                       jint head_index, jfloatArray hidden_array) {
  if (head_index < 0 || head_index >= kHeads ||
      env->GetArrayLength(hidden_array) != kHidden ||
      env->GetDirectBufferAddress(heads_buffer) == nullptr ||
      env->GetDirectBufferCapacity(heads_buffer) !=
          static_cast<jlong>(kHeads) * kVocab * kHidden ||
      env->GetDirectBufferAddress(scales_buffer) == nullptr ||
      env->GetDirectBufferCapacity(scales_buffer) !=
          static_cast<jlong>(kHeads) * kVocab) {
    jclass exception = env->FindClass("java/lang/IllegalArgumentException");
    env->ThrowNew(exception, "invalid INT8 MTP head table or tensor shape");
    return false;
  }
  return true;
}

void MtpHeadLogitsInt8(JNIEnv* env, jobject, jobject heads_buffer,
                       jobject scales_buffer, jint head_index,
                       jfloatArray hidden_array, jfloatArray logits_array) {
  if (!ValidateInt8Heads(env, heads_buffer, scales_buffer, head_index,
                         hidden_array) ||
      env->GetArrayLength(logits_array) != kVocab) {
    if (!env->ExceptionCheck()) {
      jclass exception = env->FindClass("java/lang/IllegalArgumentException");
      env->ThrowNew(exception, "invalid INT8 MTP logits output");
    }
    return;
  }
  const auto* all_heads = static_cast<const int8_t*>(
      env->GetDirectBufferAddress(heads_buffer));
  const auto* all_scales = static_cast<const float*>(
      env->GetDirectBufferAddress(scales_buffer));
  jfloat* hidden = env->GetFloatArrayElements(hidden_array, nullptr);
  jfloat* logits = env->GetFloatArrayElements(logits_array, nullptr);
  if (hidden == nullptr || logits == nullptr) {
    if (hidden != nullptr) env->ReleaseFloatArrayElements(hidden_array, hidden, JNI_ABORT);
    if (logits != nullptr) env->ReleaseFloatArrayElements(logits_array, logits, 0);
    return;
  }
  alignas(16) int8_t quantized_hidden[kHidden];
  const float hidden_scale = QuantizeHidden(hidden, quantized_hidden);
  const std::size_t row_offset =
      static_cast<std::size_t>(head_index) * kVocab;
  const int8_t* head = all_heads + row_offset * kHidden;
  const float* scales = all_scales + row_offset;
  for (int row = 0; row < kVocab; ++row) {
    logits[row] = static_cast<float>(Int8Dot(
        head + static_cast<std::size_t>(row) * kHidden, quantized_hidden)) *
        scales[row] * hidden_scale;
  }
  env->ReleaseFloatArrayElements(hidden_array, hidden, JNI_ABORT);
  env->ReleaseFloatArrayElements(logits_array, logits, 0);
}

jint MtpHeadSampleInt8(JNIEnv* env, jobject, jobject heads_buffer,
                       jobject scales_buffer, jint head_index,
                       jfloatArray hidden_array, jfloat temperature,
                       jdouble random_unit) {
  if (!ValidateInt8Heads(env, heads_buffer, scales_buffer, head_index,
                         hidden_array) ||
      !std::isfinite(temperature) || temperature <= 0.0f ||
      !std::isfinite(random_unit) || random_unit < 0.0 || random_unit >= 1.0) {
    if (!env->ExceptionCheck()) {
      jclass exception = env->FindClass("java/lang/IllegalArgumentException");
      env->ThrowNew(exception, "invalid INT8 MTP sampling arguments");
    }
    return 0;
  }
  const auto* all_heads = static_cast<const int8_t*>(
      env->GetDirectBufferAddress(heads_buffer));
  const auto* all_scales = static_cast<const float*>(
      env->GetDirectBufferAddress(scales_buffer));
  jfloat* hidden = env->GetFloatArrayElements(hidden_array, nullptr);
  if (hidden == nullptr) return 0;
  alignas(16) int8_t quantized_hidden[kHidden];
  const float hidden_scale = QuantizeHidden(hidden, quantized_hidden);
  const std::size_t row_offset =
      static_cast<std::size_t>(head_index) * kVocab;
  const int8_t* head = all_heads + row_offset * kHidden;
  const float* scales = all_scales + row_offset;
  float scores[kTopK];
  int ids[kTopK];
  for (int row = 0; row < kVocab; ++row) {
    const float score = static_cast<float>(Int8Dot(
        head + static_cast<std::size_t>(row) * kHidden, quantized_hidden)) *
        scales[row] * hidden_scale;
    if (row < kTopK) {
      scores[row] = score;
      ids[row] = row;
      if (row == kTopK - 1) {
        for (int i = kTopK / 2 - 1; i >= 0; --i) {
          SiftMinHeap(scores, ids, i, kTopK);
        }
      }
    } else if (score > scores[0]) {
      scores[0] = score;
      ids[0] = row;
      SiftMinHeap(scores, ids, 0, kTopK);
    }
  }
  env->ReleaseFloatArrayElements(hidden_array, hidden, JNI_ABORT);
  double max_scaled = -INFINITY;
  for (int i = 0; i < kTopK; ++i) {
    max_scaled = std::max(max_scaled,
        scores[i] / static_cast<double>(temperature));
  }
  double weights[kTopK];
  double total = 0.0;
  for (int i = 0; i < kTopK; ++i) {
    weights[i] = std::exp(
        scores[i] / static_cast<double>(temperature) - max_scaled);
    total += weights[i];
  }
  double sample = random_unit * total;
  for (int i = 0; i < kTopK; ++i) {
    sample -= weights[i];
    if (sample <= 0.0) return ids[i];
  }
  return ids[kTopK - 1];
}

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_krossreg_tts_qwen_NativeOps_mtpHeadLogits(
    JNIEnv* env, jobject receiver, jobject heads_buffer, jint head_index,
    jfloatArray hidden_array, jfloatArray logits_array) {
  MtpHeadLogits(env, receiver, heads_buffer, head_index, hidden_array,
                logits_array);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_krossreg_tts_qwen_NativeOps_mtpHeadSample(
    JNIEnv* env, jobject receiver, jobject heads_buffer, jint head_index,
    jfloatArray hidden_array, jfloat temperature, jdouble random_unit) {
  return MtpHeadSample(env, receiver, heads_buffer, head_index, hidden_array,
                       temperature, random_unit);
}

extern "C" JNIEXPORT void JNICALL
Java_com_krossreg_tts_qwen_NativeOps_mtpHeadLogitsInt8(
    JNIEnv* env, jobject receiver, jobject heads_buffer, jobject scales_buffer,
    jint head_index, jfloatArray hidden_array, jfloatArray logits_array) {
  MtpHeadLogitsInt8(env, receiver, heads_buffer, scales_buffer, head_index,
                    hidden_array, logits_array);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_krossreg_tts_qwen_NativeOps_mtpHeadSampleInt8(
    JNIEnv* env, jobject receiver, jobject heads_buffer, jobject scales_buffer,
    jint head_index, jfloatArray hidden_array, jfloat temperature,
    jdouble random_unit) {
  return MtpHeadSampleInt8(env, receiver, heads_buffer, scales_buffer,
                           head_index, hidden_array, temperature, random_unit);
}
