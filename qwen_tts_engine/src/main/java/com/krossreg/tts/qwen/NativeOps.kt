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

}
