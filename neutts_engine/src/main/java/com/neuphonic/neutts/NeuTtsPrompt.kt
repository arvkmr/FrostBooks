package com.neuphonic.neutts

import android.content.Context
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.Normalizer

internal data class NeuTtsSpeakerReference(
    val transcript: String,
    val codes: IntArray,
)

internal object NeuTtsText {
    fun normalize(text: String): String = Normalizer.normalize(
        text
            .replace('‘', '\'')
            .replace('’', '\'')
            .replace('“', '"')
            .replace('”', '"'),
        Normalizer.Form.NFKC,
    )

    fun prompt(
        reference: NeuTtsSpeakerReference,
        input: String,
        emotion: NeuTtsEmotion,
    ): String {
        val refText = normalize(reference.transcript).trim()
        val inputText = normalize(input).trim()
        require(inputText.isNotEmpty()) { "Text cannot be empty" }
        val conditionedText = emotion.promptToken?.let { "$refText$it$inputText" }
            ?: "$refText $inputText"
        val speechCodes = buildString(reference.codes.size * 18) {
            reference.codes.forEach { append("<|speech_").append(it).append("|>") }
        }
        return "<|TEXT_PROMPT_START|>$conditionedText<|TEXT_PROMPT_END|>" +
            "<|SPEECH_GENERATION_START|>$speechCodes"
    }

    fun speechIndex(piece: String): Int? {
        if (!piece.startsWith("<|speech_") || !piece.endsWith("|>")) return null
        return piece.substring(9, piece.length - 2).toIntOrNull()?.takeIf { it >= 0 }
    }
}

internal class NeuTtsReferenceStore(private val context: Context) {
    private val cache = mutableMapOf<Pair<NeuTtsSpeaker, NeuTtsReferenceProfile>, NeuTtsSpeakerReference>()

    val nativeLibraryDir: String
        get() = context.applicationInfo.nativeLibraryDir

    @Synchronized
    fun get(
        speaker: NeuTtsSpeaker,
        profile: NeuTtsReferenceProfile = NeuTtsReferenceProfile.FULL,
    ): NeuTtsSpeakerReference = cache.getOrPut(speaker to profile) {
        val manifestText = context.assets.open("neutts_refs/manifest.json")
            .bufferedReader().use { it.readText() }
        val root = JSONObject(manifestText)
        val entries = root.getJSONArray("speakers")
        val entry = (0 until entries.length())
            .asSequence()
            .map { entries.getJSONObject(it) }
            .firstOrNull { it.getString("id") == speaker.assetId }
            ?: throw NeuTtsFailure.CorruptAssets("Missing reference for ${speaker.displayName}")

        val selected = if (profile == NeuTtsReferenceProfile.SHORT) {
            entry.optJSONObject("short") ?: entry
        } else {
            entry
        }
        val fileName = selected.getString("file")
        val bytes = context.assets.open("neutts_refs/$fileName").use { it.readBytes() }
        val expectedCount = selected.getInt("codeCount")
        if (bytes.size != expectedCount * Int.SIZE_BYTES) {
            throw NeuTtsFailure.CorruptAssets("Invalid $fileName length")
        }
        val actualHash = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
        if (!actualHash.equals(selected.getString("sha256"), ignoreCase = true)) {
            throw NeuTtsFailure.CorruptAssets("Invalid $fileName checksum")
        }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val codes = IntArray(expectedCount) { buffer.int }
        NeuTtsSpeakerReference(selected.getString("transcript"), codes)
    }
}
