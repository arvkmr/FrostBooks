package com.krossreg.frostbooksplayer.core.voice

object VoiceCatalog {

    const val DEFAULT_VOICE_NAME = "anna"

    private const val TTS_VOICES_BASE = "https://huggingface.co/kyutai/tts-voices/resolve/main"
    private const val POCKET_TTS_BASE = "https://huggingface.co/kyutai/pocket-tts/resolve/add_lang_not_documented"

    val ALL: List<Voice> = listOf(
        // ── English ───────────────────────────────────────────────
        Voice(
            name = "alba", displayName = "Alba", gender = Gender.MALE,
            languageCode = "en", region = "US",
            wavFileName = "alba.wav", wavUrl = "$TTS_VOICES_BASE/alba-mackenna/casual.wav",
            source = "Alba MacKenna (Voice Artist)", isPremium = false
        ),
        Voice(
            name = "anna", displayName = "Anna", gender = Gender.FEMALE,
            languageCode = "en", region = "UK (England)",
            wavFileName = "anna.wav", wavUrl = "$TTS_VOICES_BASE/vctk/p228_023_enhanced.wav",
            source = "VCTK (p228)", isPremium = false
        ),
        Voice(
            name = "azelma", displayName = "Azelma", gender = Gender.FEMALE,
            languageCode = "en", region = "UK (England)",
            wavFileName = "azelma.wav", wavUrl = "$TTS_VOICES_BASE/vctk/p303_023_enhanced.wav",
            source = "VCTK (p303)"
        ),
        Voice(
            name = "bill_boerst", displayName = "Bill", gender = Gender.MALE,
            languageCode = "en", region = "US",
            wavFileName = "bill_boerst.wav", wavUrl = "$TTS_VOICES_BASE/voice-zero/bill_boerst.wav",
            source = "LibriVox (Volunteer)"
        ),
        Voice(
            name = "caro_davy", displayName = "Caro", gender = Gender.FEMALE,
            languageCode = "en", region = "UK",
            wavFileName = "caro_davy.wav", wavUrl = "$TTS_VOICES_BASE/voice-zero/caro_davy.wav",
            source = "LibriVox (Caroline Davy)"
        ),
        Voice(
            name = "charles", displayName = "Charles", gender = Gender.MALE,
            languageCode = "en", region = "UK (England)",
            wavFileName = "charles.wav", wavUrl = "$TTS_VOICES_BASE/vctk/p254_023_enhanced.wav",
            source = "VCTK (p254)"
        ),
        Voice(
            name = "cosette", displayName = "Cosette", gender = Gender.FEMALE,
            languageCode = "en", region = "US",
            wavFileName = "cosette.wav",
            wavUrl = "$TTS_VOICES_BASE/expresso/ex04-ex02_confused_001_channel1_499s.wav",
            source = "Meta Expresso (ex04)"
        ),
        Voice(
            name = "eponine", displayName = "Eponine", gender = Gender.FEMALE,
            languageCode = "en", region = "UK (Scotland)",
            wavFileName = "eponine.wav", wavUrl = "$TTS_VOICES_BASE/vctk/p262_023_enhanced.wav",
            source = "VCTK (p262)"
        ),
        Voice(
            name = "eve", displayName = "Eve", gender = Gender.FEMALE,
            languageCode = "en", region = "UK (England)",
            wavFileName = "eve.wav", wavUrl = "$TTS_VOICES_BASE/vctk/p361_023_enhanced.wav",
            source = "VCTK (p361)"
        ),
        Voice(
            name = "fantine", displayName = "Fantine", gender = Gender.FEMALE,
            languageCode = "en", region = "UK (England)",
            wavFileName = "fantine.wav", wavUrl = "$TTS_VOICES_BASE/vctk/p244_023_enhanced.wav",
            source = "VCTK (p244)"
        ),
        Voice(
            name = "george", displayName = "George", gender = Gender.MALE,
            languageCode = "en", region = "US",
            wavFileName = "george.wav", wavUrl = "$TTS_VOICES_BASE/vctk/p315_023_enhanced.wav",
            source = "VCTK (p315)"
        ),
        Voice(
            name = "jane", displayName = "Jane", gender = Gender.FEMALE,
            languageCode = "en", region = "UK (England)",
            wavFileName = "jane.wav", wavUrl = "$TTS_VOICES_BASE/vctk/p339_023_enhanced.wav",
            source = "VCTK (p339)"
        ),
        Voice(
            name = "javert", displayName = "Javert", gender = Gender.MALE,
            languageCode = "en", region = "US",
            wavFileName = "javert.wav", wavUrl = "$TTS_VOICES_BASE/voice-donations/Butter.wav",
            source = "Kyutai Voice Donations"
        ),
        Voice(
            name = "jean", displayName = "Jean", gender = Gender.MALE,
            languageCode = "en", region = "US",
            wavFileName = "jean.wav", wavUrl = "$TTS_VOICES_BASE/ears/p010/freeform_speech_01_enhanced.wav",
            source = "Meta EARS (p010)"
        ),
        Voice(
            name = "marius", displayName = "Marius", gender = Gender.MALE,
            languageCode = "en", region = "US",
            wavFileName = "marius.wav", wavUrl = "$TTS_VOICES_BASE/voice-donations/Selfie.wav",
            source = "Kyutai Voice Donations"
        ),
        Voice(
            name = "mary", displayName = "Mary", gender = Gender.FEMALE,
            languageCode = "en", region = "UK (England)",
            wavFileName = "mary.wav", wavUrl = "$TTS_VOICES_BASE/vctk/p333_023_enhanced.wav",
            source = "VCTK (p333)"
        ),
        Voice(
            name = "michael", displayName = "Michael", gender = Gender.MALE,
            languageCode = "en", region = "US",
            wavFileName = "michael.wav", wavUrl = "$TTS_VOICES_BASE/vctk/p360_023_enhanced.wav",
            source = "VCTK (p360)"
        ),
        Voice(
            name = "paul", displayName = "Paul", gender = Gender.MALE,
            languageCode = "en", region = "UK (England)",
            wavFileName = "paul.wav", wavUrl = "$TTS_VOICES_BASE/vctk/p259_023_enhanced.wav",
            source = "VCTK (p259)"
        ),
        Voice(
            name = "peter_yearsley", displayName = "Peter", gender = Gender.MALE,
            languageCode = "en", region = "UK (Received Pronunciation)",
            wavFileName = "peter_yearsley.wav",
            wavUrl = "$TTS_VOICES_BASE/voice-zero/peter_yearsley.wav",
            source = "LibriVox (Peter Yearsley)"
        ),
        Voice(
            name = "stuart_bell", displayName = "Stuart", gender = Gender.MALE,
            languageCode = "en", region = "UK",
            wavFileName = "stuart_bell.wav", wavUrl = "$TTS_VOICES_BASE/voice-zero/stuart_bell.wav",
            source = "LibriVox (Volunteer)"
        ),
        Voice(
            name = "vera", displayName = "Vera", gender = Gender.FEMALE,
            languageCode = "en", region = "UK (England)",
            wavFileName = "vera.wav", wavUrl = "$TTS_VOICES_BASE/vctk/p229_023_enhanced.wav",
            source = "VCTK (p229)"
        ),

        // ── Non-English ───────────────────────────────────────────
        Voice(
            name = "giovanni", displayName = "Giovanni", gender = Gender.MALE,
            languageCode = "it", region = "Italian",
            wavFileName = "giovanni.mp3",
            wavUrl = "$POCKET_TTS_BASE/common_voice_it_36520747-enhanced-v2.mp3",
            source = "Mozilla Common Voice", isNonEnglish = true
        ),
        Voice(
            name = "estelle", displayName = "Estelle", gender = Gender.FEMALE,
            languageCode = "fr", region = "French",
            wavFileName = "estelle.wav",
            wavUrl = "$TTS_VOICES_BASE/unmute-prod-website/developpeuse-3.wav",
            source = "Unmute Production Web", isNonEnglish = true
        ),
        Voice(
            name = "juergen", displayName = "Juergen", gender = Gender.MALE,
            languageCode = "de", region = "Germany",
            wavFileName = "juergen.mp3",
            wavUrl = "$POCKET_TTS_BASE/de-DE-juergen.mp3",
            source = "Native Studio German", isNonEnglish = true
        ),
        Voice(
            name = "lola", displayName = "Lola", gender = Gender.FEMALE,
            languageCode = "es", region = "Spanish",
            wavFileName = "lola.mp3",
            wavUrl = "$POCKET_TTS_BASE/common_voice_es_19762977-enhanced-v2.mp3",
            source = "Mozilla Common Voice", isNonEnglish = true
        ),
        Voice(
            name = "rafael", displayName = "Rafael", gender = Gender.MALE,
            languageCode = "pt", region = "Portuguese",
            wavFileName = "rafael.wav",
            wavUrl = "$POCKET_TTS_BASE/g-Vi8PgmSY0-enhanced-v2.wav",
            source = "Public Web / Common Voice", isNonEnglish = true
        ),
     )
    // ── Lookup API ────────────────────────────────────────────────

    private val byName: Map<String, Voice> = ALL.associateBy { it.name }

    operator fun get(name: String): Voice? = byName[name]

    /** Alba and Anna are the only voices available without FrostBooks Premium. */
    fun isFreeVoice(name: String): Boolean = byName[baseName(name)]?.isPremium == false

    fun isPremiumVoice(name: String): Boolean = !isFreeVoice(name)

    private fun baseName(name: String): String = name.removeSuffix(".safetensors")
        .removeSuffix("_very_fast").removeSuffix("_brisk").removeSuffix("_fast").removeSuffix("_normal")

    fun byLanguage(languageCode: String): List<Voice> {
        val code = languageCode.lowercase()
        val voices = ALL.filter { it.languageCode == code }
        // Sort by gender (females first) then by display name.
        return voices.sortedWith(
            compareBy<Voice> { if (it.gender == Gender.FEMALE) 0 else 1 }
                .thenBy { it.displayName }
        )
    }

    fun languageCodes(): Set<String> = ALL.map { it.languageCode }.toSet()

    /**
     * Scans [voicesDir] for safetensors files whose base name is not in the catalog,
     * returning synthetic [Voice] entries for custom/cloned voices.
     */
    fun findCustomVoices(voicesDir: java.io.File): List<Voice> {
        val catalogNames = ALL.map { it.name }.toSet()
        val seen = mutableSetOf<String>()

        return voicesDir.listFiles()
            ?.filter { it.name.endsWith(".safetensors") && it.length() > 0 }
            ?.mapNotNull { file ->
                val base = file.name
                    .removeSuffix(".safetensors")
                    .removeSuffix("_very_fast")
                    .removeSuffix("_brisk")
                    .removeSuffix("_fast")
                    .removeSuffix("_normal")
                if (base in catalogNames || base in seen) null
                else {
                    seen.add(base)
                    Voice(
                        name = base,
                        displayName = Voice.nameToDisplay(base),
                        gender = Gender.UNKNOWN,
                        languageCode = "",
                        region = "Custom",
                        wavFileName = "",
                        wavUrl = "",
                        source = "Cloned",
                        isPremium = true
                    )
                }
            }
            ?.sortedBy { it.displayName }
            ?: emptyList()
    }
}
