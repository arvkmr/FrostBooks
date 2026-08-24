package com.krossreg.frostbooksplayer.core.tts

import android.content.Context
import android.content.SharedPreferences
import android.os.Process
import com.krossreg.frostbooksplayer.R

/**
 * Registry and selection point for narration engines, mirroring the pattern
 * introduced on the qwen-tts branch: the choice is persisted under
 * [TtsEngineId.PREFERENCE_KEY] and every consumer resolves the live engine
 * through [active] instead of touching a concrete engine type.
 *
 * Engines are process-wide singletons that stay initialized once used;
 * switching engines stops whichever one is narrating so audio never doubles up.
 */
object TtsEngines {

    /** Whether an engine can run on this device, with a user-presentable reason when not. */
    data class Availability(val available: Boolean, val reason: Int? = null)

    private fun preferences(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(
            context.getString(R.string.preferences_open_books),
            Context.MODE_PRIVATE,
        )

    /** The persisted selection, defaulting to Pocket-TTS for fresh and legacy installs. */
    fun selectedId(context: Context): TtsEngineId = TtsEngineId.fromPreference(
        preferences(context).getString(TtsEngineId.PREFERENCE_KEY, null),
    )

    fun availability(context: Context, engineId: TtsEngineId): Availability = when (engineId) {
        // Bundled with the APK; any missing pieces are downloaded through the
        // app's own confirmation flow at narration time.
        TtsEngineId.POCKET_TTS -> Availability(true)
        // The SDK ships arm64-v8a/x86_64 natives only.
        TtsEngineId.SUPERTONIC3 -> if (Process.is64Bit()) {
            Availability(true)
        } else {
            Availability(false, R.string.tts_engine_unavailable_32bit)
        }
    }

    /**
     * Persists the engine choice and silences whatever is currently narrating
     * so playback never bridges two engines. Returns false (without writing)
     * when [engineId] is unavailable on this device.
     */
    fun select(context: Context, engineId: TtsEngineId): Boolean {
        val appContext = context.applicationContext
        if (!availability(appContext, engineId).available) return false

        if (selectedId(appContext) != engineId) {
            allEngines(appContext).forEach { it.stop() }
        }
        preferences(appContext).edit()
            .putString(TtsEngineId.PREFERENCE_KEY, engineId.preferenceValue)
            .apply()
        return true
    }

    /** The engine narration should run on right now. */
    fun active(context: Context): NarrationEngine = when (selectedId(context)) {
        TtsEngineId.POCKET_TTS -> PocketNarrationEngine.getInstance(context)
        TtsEngineId.SUPERTONIC3 -> SupertonicTtsEngine.getInstance(context)
    }

    /** Explicit Pocket access for surfaces that manage Pocket voices/cloning. */
    fun pocket(context: Context): PocketNarrationEngine =
        PocketNarrationEngine.getInstance(context)

    /**
     * Makes the selected engine ready to synthesize. For Pocket this is a
     * no-op (its asset and voice flows manage readiness themselves); for
     * Supertonic it downloads the model bundle when needed and loads the
     * LiteRT graphs. Progress messages are user-presentable strings.
     */
    suspend fun ensureReady(
        context: Context,
        onProgress: (message: String) -> Unit = {},
    ): Boolean = when (selectedId(context)) {
        TtsEngineId.POCKET_TTS -> true
        TtsEngineId.SUPERTONIC3 -> {
            val engine = active(context)
            if (engine is SupertonicTtsEngine) engine.ensureReady(onProgress) else false
        }
    }

    /** Every registered engine — used for process-wide listeners and stop-everything paths. */
    fun allEngines(context: Context): List<NarrationEngine> = listOf(
        PocketNarrationEngine.getInstance(context),
        SupertonicTtsEngine.getInstance(context),
    )
}
