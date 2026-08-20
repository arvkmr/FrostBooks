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

// Fills out[46] with the last frame's native timing breakdown:
// [0]=total [1]=quantize [2]=matvec [3]=argmax [4]=attention
// [5]=norm_ffn [6]=thread_sync [7..21]=step_ns[0..14] (all nanoseconds)
// [22..37]=MtpSplitDiag: regions, main_ns, worker_ns, wait_ns, rows_main,
// rows_worker, quant_main, quant_worker, sdot_rows_main, sdot_rows_worker,
// scalar_rows, main_cpu, worker_cpu, cpu_moves_main, cpu_moves_worker,
// overlaps [38..45]=main_nice, worker_nice, main_policy, worker_policy,
// main_affinity, worker_affinity, main_freq_khz, worker_freq_khz
// (see mtp_predictor.h; zeros in j1).
extern "C" JNIEXPORT void JNICALL
Java_com_krossreg_tts_qwen_NativeOps_nativeMtpGetTiming(JNIEnv* env, jobject,
                                                        jlong ctx,
                                                        jlongArray out) {
  mtp::MtpPredictor* p = FromHandle(ctx);
  if (!p || out == nullptr) return;
  if (env->GetArrayLength(out) < 46) return;
  jlong buf[46];
  const mtp::MtpTiming& t = p->timing();
  buf[0] = t.total_ns;
  buf[1] = t.quantize_ns;
  buf[2] = t.matvec_ns;
  buf[3] = t.argmax_ns;
  buf[4] = t.attention_ns;
  buf[5] = t.norm_ffn_ns;
  buf[6] = t.thread_sync_ns;
  for (int g = 0; g < mtp::kCodebooks; g++) buf[7 + g] = t.step_ns[g];
  const mtp::MtpSplitDiag& s = t.split;
  buf[22] = s.regions;
  buf[23] = s.main_ns;
  buf[24] = s.worker_ns;
  buf[25] = s.wait_ns;
  buf[26] = s.rows_main;
  buf[27] = s.rows_worker;
  buf[28] = s.quant_main;
  buf[29] = s.quant_worker;
  buf[30] = s.sdot_rows_main;
  buf[31] = s.sdot_rows_worker;
  buf[32] = s.scalar_rows;
  buf[33] = s.main_cpu;
  buf[34] = s.worker_cpu;
  buf[35] = s.cpu_moves_main;
  buf[36] = s.cpu_moves_worker;
  buf[37] = s.overlaps;
  buf[38] = s.main_nice;
  buf[39] = s.worker_nice;
  buf[40] = s.main_policy;
  buf[41] = s.worker_policy;
  buf[42] = (jlong)s.main_affinity;
  buf[43] = (jlong)s.worker_affinity;
  buf[44] = s.main_freq_khz;
  buf[45] = s.worker_freq_khz;
  env->SetLongArrayRegion(out, 0, 46, buf);
}

// Diagnostic pinning of the caller/worker threads to specific CPUs
// (negative disables that side). Returns false on failure.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_krossreg_tts_qwen_NativeOps_nativeMtpSetAffinity(JNIEnv*, jobject,
                                                          jlong ctx,
                                                          jint mainCpu,
                                                          jint workerCpu) {
  mtp::MtpPredictor* p = FromHandle(ctx);
  if (!p) return JNI_FALSE;
  return p->SetAffinity(mainCpu, workerCpu) ? JNI_TRUE : JNI_FALSE;
}
