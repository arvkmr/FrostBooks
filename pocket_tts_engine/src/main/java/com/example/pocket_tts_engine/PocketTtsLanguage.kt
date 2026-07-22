package com.example.pocket_tts_engine

enum class PocketTtsLanguage(val code: String, val modelPath: String) {
    ENGLISH("en", "english_2026-04"),
    FRENCH("fr", "french_24l"),
    GERMAN("de", "german_24l"),
    ITALIAN("it", "italian_24l"),
    PORTUGUESE("pt", "portuguese_24l"),
    SPANISH("es", "spanish_24l");

    companion object {
        fun fromCode(code: String): PocketTtsLanguage {
            val baseCode = code.lowercase().substringBefore('-').substringBefore('_')
            return entries.find { it.code == baseCode } ?: ENGLISH
        }
    }
}
