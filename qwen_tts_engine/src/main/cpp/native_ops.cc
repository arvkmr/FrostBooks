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

#include <cstddef>

namespace {

constexpr int kHeads = 15;
constexpr int kVocab = 2048;
constexpr int kHidden = 1024;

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
    logits[row] = vaddvq_f32(vaddq_f32(vaddq_f32(sum0, sum1),
                                        vaddq_f32(sum2, sum3)));
  }

  env->ReleaseFloatArrayElements(hidden_array, hidden, JNI_ABORT);
  env->ReleaseFloatArrayElements(logits_array, logits, 0);
}

const JNINativeMethod kMethods[] = {
    {const_cast<char*>("mtpHeadLogits"),
     const_cast<char*>("(Ljava/nio/FloatBuffer;I[F[F)V"),
     reinterpret_cast<void*>(MtpHeadLogits)},
};

}  // namespace

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
  JNIEnv* env = nullptr;
  if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
    return JNI_ERR;
  }
  jclass cls = env->FindClass(
      "com/google/ai/edge/examples/text_to_speech_lm/NativeOps");
  if (cls == nullptr ||
      env->RegisterNatives(cls, kMethods,
                           sizeof(kMethods) / sizeof(kMethods[0])) != JNI_OK) {
    return JNI_ERR;
  }
  return JNI_VERSION_1_6;
}

