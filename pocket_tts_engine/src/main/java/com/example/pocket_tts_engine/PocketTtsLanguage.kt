package com.example.pocket_tts_engine

enum class PocketTtsLanguage(val code: String, val modelPath: String) {
    ENGLISH("en", "english_2026-04"),
    GERMAN("de", "german"),
    SPANISH("es", "spanish"),
    PORTUGUESE("pt", "portuguese"),
    ITALIAN("it", "italian");

    companion object {
        fun fromCode(code: String): PocketTtsLanguage {
            return values().find { it.code == code.lowercase() } ?: ENGLISH
        }
    }
}
