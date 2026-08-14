package com.krossreg.frostbooksplayer.core.listenread

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run on both arm64 and x86_64 targets to catch ORT/STL packaging regressions. */
@RunWith(AndroidJUnit4::class)
class NativeRuntimeSmokeTest {
    @Test
    fun pocketTtsAndSoniqoLoadAgainstSharedOnnxRuntime() {
        assumeTrue(Process.is64Bit())

        System.loadLibrary("onnxruntime")
        System.loadLibrary("pocket_tts_engine")
        System.loadLibrary("speech_android")

        assertTrue(true)
    }
}
