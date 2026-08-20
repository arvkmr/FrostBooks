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

package com.krossreg.tts.qwen

import java.nio.FloatBuffer
import java.nio.ByteBuffer

/** Small native kernels for host operations that are inefficient in Kotlin. */
object NativeOps {
    init {
        System.loadLibrary("qwen3_tts_ops")
    }

    /** Computes logits = heads[headIndex] @ hidden using an ARM NEON matvec. */
    external fun mtpHeadLogits(
        heads: FloatBuffer,
        headIndex: Int,
        hidden: FloatArray,
        logits: FloatArray,
    )

    /** Fuses active-head GEMV, top-50 selection, softmax, and sampling. */
    external fun mtpHeadSample(
        heads: FloatBuffer,
        headIndex: Int,
        hidden: FloatArray,
        temperature: Float,
        randomUnit: Double,
    ): Int

    /** INT8-weight equivalent with dynamic per-hidden-vector quantization. */
    external fun mtpHeadLogitsInt8(
        heads: ByteBuffer,
        scales: FloatBuffer,
        headIndex: Int,
        hidden: FloatArray,
        logits: FloatArray,
    )

    /** Fused INT8 GEMV, top-50 selection, softmax, and sampling. */
    external fun mtpHeadSampleInt8(
        heads: ByteBuffer,
        scales: FloatBuffer,
        headIndex: Int,
        hidden: FloatArray,
        temperature: Float,
        randomUnit: Double,
    ): Int

    /**
     * Native MTP Code Predictor (replaces the fused TFLite frame graph).
     * One native call runs the whole 16-position recurrent frame.
     * backend: 0=fp32 (reference), 1=q4 (INT4), 3=i8 (INT8, production),
     * 4=i8 SDOT. threads: 1 = sequential; 2 = persistent-worker SDOT matvec
     * row split (bit-identical outputs; worker lives for the whole session).
     */
    external fun nativeMtpCreate(weightsPath: String, backend: Int, threads: Int): Long

    /** Runs one acoustic frame; writes 15 residual codes into [codes]. */
    external fun nativeMtpPredictFrame(
        ctx: Long,
        hidden: FloatArray,
        cb0Embed: FloatArray,
        codes: IntArray,
    ): Int

    external fun nativeMtpDestroy(ctx: Long)

    /**
     * Diagnostic CPU pinning of the caller and/or persistent worker thread
     * (negative disables that side). Returns false when the affinity call
     * failed or is unsupported (non-Linux).
     */
    external fun nativeMtpSetAffinity(ctx: Long, mainCpu: Int, workerCpu: Int): Boolean

    /**
     * Fills [out] (46 longs) with the last frame's native timing:
     * [0]=total [1]=quantize [2]=matvec [3]=argmax [4]=attention
     * [5]=norm_ffn [6]=thread_sync [7..21]=step[0..14], all nanoseconds;
     * [22..37]=j2 split diagnostics (regions, main/worker compute, wait,
     * rows, per-thread kernel dispatch, CPU placement, span overlaps);
     * [38..45]=per-thread scheduler state (nice, policy, affinity mask,
     * sampled cpu frequency). Split slots are zero in j1 mode.
     */
    external fun nativeMtpGetTiming(ctx: Long, out: LongArray)

}
