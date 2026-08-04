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

import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal object QwenSpeakerEncoder {
    const val SAMPLE_RATE = 24_000
    const val REQUIRED_SAMPLES = SAMPLE_RATE * 3
    private const val MINIMUM_SAMPLES = SAMPLE_RATE
    private const val MEL_BINS = 128
    private const val FFT_SIZE = 1024
    private const val HOP_SIZE = 256
    private const val REFLECT_PADDING = (FFT_SIZE - HOP_SIZE) / 2
    const val MEL_FRAMES = 281

    fun encode(modelFile: File, sourceWav: File): FloatArray {
        val samples = readPcm16Mono24Khz(sourceWav)
        val mel = melSpectrogram(fitToThreeSeconds(samples))
        val options = CompiledModel.Options(Accelerator.CPU).apply {
            cpuOptions = CompiledModel.CpuOptions(2, null, null)
        }
        val model = CompiledModel.create(modelFile.absolutePath, options)
        val inputs = model.createInputBuffers()
        val outputs = model.createOutputBuffers()
        try {
            inputs.single().writeFloat(mel)
            model.run(inputs, outputs)
            return outputs.single().readFloat().also {
                require(it.size == 1024) {
                    "speaker encoder returned ${it.size} values instead of 1024"
                }
                require(it.all(Float::isFinite)) {
                    "speaker encoder returned non-finite values"
                }
            }
        } finally {
            inputs.forEach { it.close() }
            outputs.forEach { it.close() }
            model.close()
        }
    }

    internal fun readPcm16Mono24Khz(file: File): FloatArray {
        val bytes = file.readBytes()
        require(bytes.size >= 44) { "WAV is too small" }
        require(String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") {
            "not a RIFF/WAVE file"
        }

        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var format = -1
        var channels = -1
        var sampleRate = -1
        var bits = -1
        var dataOffset = -1
        var dataSize = -1
        while (offset + 8 <= bytes.size) {
            val chunk = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = buffer.getInt(offset + 4).coerceAtLeast(0)
            val content = offset + 8
            if (content + size > bytes.size) break
            when (chunk) {
                "fmt " -> if (size >= 16) {
                    format = buffer.getShort(content).toInt() and 0xffff
                    channels = buffer.getShort(content + 2).toInt() and 0xffff
                    sampleRate = buffer.getInt(content + 4)
                    bits = buffer.getShort(content + 14).toInt() and 0xffff
                }
                "data" -> {
                    dataOffset = content
                    dataSize = size
                    break
                }
            }
            offset = content + size + (size and 1)
        }
        require(format == 1 && channels == 1 && sampleRate == SAMPLE_RATE && bits == 16) {
            "Qwen voice WAV must be 24 kHz mono PCM16 " +
                "(format=$format channels=$channels rate=$sampleRate bits=$bits)"
        }
        require(dataOffset >= 0 && dataSize >= MINIMUM_SAMPLES * 2) {
            "Qwen voice WAV must contain at least one second of speech"
        }
        val count = min(dataSize / 2, (bytes.size - dataOffset) / 2)
        return FloatArray(count) { index ->
            buffer.getShort(dataOffset + index * 2) / 32768f
        }
    }

    internal fun fitToThreeSeconds(input: FloatArray): FloatArray {
        require(input.size >= MINIMUM_SAMPLES)
        if (input.size >= REQUIRED_SAMPLES) return input.copyOf(REQUIRED_SAMPLES)
        val out = FloatArray(REQUIRED_SAMPLES)
        input.copyInto(out)
        val last = input.lastIndex
        for (i in input.size until out.size) {
            val phase = i % (last * 2)
            val source = if (phase <= last) phase else last * 2 - phase
            out[i] = input[source]
        }
        return out
    }

    /**
     * Reproduces Qwen3-TTS' librosa-Slaney/Hann mel frontend. The returned
     * array is laid out as [1, 281, 128], matching the converted ECAPA graph.
     */
    internal fun melSpectrogram(samples: FloatArray): FloatArray {
        require(samples.size == REQUIRED_SAMPLES)
        val filters = slaneyFilters()
        val window = FloatArray(FFT_SIZE) { n ->
            (0.5 - 0.5 * cos(2.0 * PI * n / FFT_SIZE)).toFloat()
        }
        val output = FloatArray(MEL_FRAMES * MEL_BINS)
        val real = DoubleArray(FFT_SIZE)
        val imag = DoubleArray(FFT_SIZE)
        val magnitude = DoubleArray(FFT_SIZE / 2 + 1)

        for (frame in 0 until MEL_FRAMES) {
            val paddedStart = frame * HOP_SIZE
            for (i in 0 until FFT_SIZE) {
                val sourceIndex = reflectIndex(
                    paddedStart + i - REFLECT_PADDING,
                    samples.size,
                )
                real[i] = (samples[sourceIndex] * window[i]).toDouble()
                imag[i] = 0.0
            }
            fft(real, imag)
            for (bin in magnitude.indices) {
                magnitude[bin] = sqrt(real[bin] * real[bin] +
                    imag[bin] * imag[bin] + 1e-9)
            }
            for (mel in 0 until MEL_BINS) {
                var sum = 0.0
                val filter = filters[mel]
                for (bin in magnitude.indices) sum += filter[bin] * magnitude[bin]
                output[frame * MEL_BINS + mel] = ln(max(sum, 1e-5)).toFloat()
            }
        }
        return output
    }

    private fun reflectIndex(index: Int, size: Int): Int {
        var value = index
        while (value < 0 || value >= size) {
            value = if (value < 0) -value else 2 * size - 2 - value
        }
        return value
    }

    private fun fft(real: DoubleArray, imag: DoubleArray) {
        var j = 0
        for (i in 1 until FFT_SIZE) {
            var bit = FFT_SIZE shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val realValue = real[i]
                real[i] = real[j]
                real[j] = realValue
                val imagValue = imag[i]
                imag[i] = imag[j]
                imag[j] = imagValue
            }
        }
        var length = 2
        while (length <= FFT_SIZE) {
            val angle = -2.0 * PI / length
            val wLenReal = cos(angle)
            val wLenImag = sin(angle)
            var start = 0
            while (start < FFT_SIZE) {
                var wReal = 1.0
                var wImag = 0.0
                for (offset in 0 until length / 2) {
                    val even = start + offset
                    val odd = even + length / 2
                    val oddReal = real[odd] * wReal - imag[odd] * wImag
                    val oddImag = real[odd] * wImag + imag[odd] * wReal
                    val evenReal = real[even]
                    val evenImag = imag[even]
                    real[even] = evenReal + oddReal
                    imag[even] = evenImag + oddImag
                    real[odd] = evenReal - oddReal
                    imag[odd] = evenImag - oddImag
                    val nextReal = wReal * wLenReal - wImag * wLenImag
                    wImag = wReal * wLenImag + wImag * wLenReal
                    wReal = nextReal
                }
                start += length
            }
            length = length shl 1
        }
    }

    private fun slaneyFilters(): Array<DoubleArray> {
        val points = DoubleArray(MEL_BINS + 2) { index ->
            melToHz(
                hzToMel(0.0) +
                    (hzToMel(SAMPLE_RATE / 2.0) - hzToMel(0.0)) *
                    index / (MEL_BINS + 1),
            )
        }
        val frequencies = DoubleArray(FFT_SIZE / 2 + 1) { bin ->
            bin.toDouble() * SAMPLE_RATE / FFT_SIZE
        }
        return Array(MEL_BINS) { mel ->
            val lower = points[mel]
            val center = points[mel + 1]
            val upper = points[mel + 2]
            val normalization = 2.0 / (upper - lower)
            DoubleArray(frequencies.size) { bin ->
                val frequency = frequencies[bin]
                max(
                    0.0,
                    min(
                        (frequency - lower) / (center - lower),
                        (upper - frequency) / (upper - center),
                    ),
                ) * normalization
            }
        }
    }

    private fun hzToMel(hz: Double): Double {
        val linearSpacing = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = minLogHz / linearSpacing
        val logStep = ln(6.4) / 27.0
        return if (hz < minLogHz) hz / linearSpacing
        else minLogMel + ln(hz / minLogHz) / logStep
    }

    private fun melToHz(mel: Double): Double {
        val linearSpacing = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = minLogHz / linearSpacing
        val logStep = ln(6.4) / 27.0
        return if (mel < minLogMel) mel * linearSpacing
        else minLogHz * kotlin.math.exp(logStep * (mel - minLogMel))
    }
}
