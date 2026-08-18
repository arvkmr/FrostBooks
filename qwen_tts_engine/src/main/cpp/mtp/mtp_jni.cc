/*
 * mtp_jni.cc - JNI boundary for the native MTP Code Predictor.
 *
 * Exposes the fused 16-position frame predictor (one call per acoustic frame,
 * no per-codebook transitions) to Kotlin via NativeOps. The JNI layer is
 * strictly outside the recurrent sequence.
 */
#include <jni.h>

#include "mtp_predictor.h"

namespace {

mtp::MtpPredictor* FromHandle(jlong ctx) {
  return reinterpret_cast<mtp::MtpPredictor*>(ctx);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_krossreg_tts_qwen_NativeOps_nativeMtpCreate(JNIEnv* env, jobject,
                                                     jstring weights_path,
                                                     jint backend,
                                                     jint threads) {
  if (weights_path == nullptr) return 0;
  const char* path = env->GetStringUTFChars(weights_path, nullptr);
  mtp::MtpPredictor* p = mtp::MtpPredictor::Create(path, backend,
                                                   threads < 1 ? 1 : threads);
  env->ReleaseStringUTFChars(weights_path, path);
  return reinterpret_cast<jlong>(p);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_krossreg_tts_qwen_NativeOps_nativeMtpPredictFrame(
    JNIEnv* env, jobject, jlong ctx, jfloatArray hidden, jfloatArray cb0_embed,
    jintArray codes) {
  mtp::MtpPredictor* p = FromHandle(ctx);
  if (!p || hidden == nullptr || cb0_embed == nullptr || codes == nullptr) {
    return -1;
  }
  jfloat* h = env->GetFloatArrayElements(hidden, nullptr);
  jfloat* e = env->GetFloatArrayElements(cb0_embed, nullptr);
  jint* c = env->GetIntArrayElements(codes, nullptr);
  if (!h || !e || !c) {
    if (h) env->ReleaseFloatArrayElements(hidden, h, JNI_ABORT);
    if (e) env->ReleaseFloatArrayElements(cb0_embed, e, JNI_ABORT);
    if (c) env->ReleaseIntArrayElements(codes, c, JNI_ABORT);
    return -1;
  }
  int rc = p->PredictFrame(h, e, c);
  env->ReleaseFloatArrayElements(hidden, h, JNI_ABORT);
  env->ReleaseFloatArrayElements(cb0_embed, e, JNI_ABORT);
  env->ReleaseIntArrayElements(codes, c, 0);
  return rc;
}

extern "C" JNIEXPORT void JNICALL
Java_com_krossreg_tts_qwen_NativeOps_nativeMtpDestroy(JNIEnv*, jobject,
                                                      jlong ctx) {
  delete FromHandle(ctx);
}

// Fills out[22] with the last frame's native timing breakdown:
// [0]=total [1]=quantize [2]=matvec [3]=argmax [4]=attention
// [5]=norm_ffn [6]=thread_sync [7..21]=step_ns[0..14] (all nanoseconds).
extern "C" JNIEXPORT void JNICALL
Java_com_krossreg_tts_qwen_NativeOps_nativeMtpGetTiming(JNIEnv* env, jobject,
                                                        jlong ctx,
                                                        jlongArray out) {
  mtp::MtpPredictor* p = FromHandle(ctx);
  if (!p || out == nullptr) return;
  if (env->GetArrayLength(out) < 22) return;
  jlong buf[22];
  const mtp::MtpTiming& t = p->timing();
  buf[0] = t.total_ns;
  buf[1] = t.quantize_ns;
  buf[2] = t.matvec_ns;
  buf[3] = t.argmax_ns;
  buf[4] = t.attention_ns;
  buf[5] = t.norm_ffn_ns;
  buf[6] = t.thread_sync_ns;
  for (int g = 0; g < mtp::kCodebooks; g++) buf[7 + g] = t.step_ns[g];
  env->SetLongArrayRegion(out, 0, 22, buf);
}
