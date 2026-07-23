package com.krossreg.emotion

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap

data class RobertaEncoding(val inputIds: LongArray, val attentionMask: LongArray)

class RobertaTokenizer private constructor(
    private val vocabulary: Map<String, Int>,
    private val mergeRanks: Map<String, Int>,
) {
    private val bpeCache = object : LinkedHashMap<String, List<String>>(4_096, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean = size > 4_096
    }

    fun encode(text: String, maxLength: Int = MAX_SEQUENCE_LENGTH): RobertaEncoding {
        require(maxLength >= 2)
        val content = contentIds(text)
        val available = maxLength - 2
        val selected = if (content.size <= available) {
            content
        } else {
            val head = (available + 1) / 2
            content.take(head) + content.takeLast(available - head)
        }
        return wrap(selected)
    }

    fun encodeContext(
        before: String,
        after: String,
        maxLength: Int = MAX_SEQUENCE_LENGTH,
    ): RobertaEncoding {
        require(maxLength >= 2)
        val available = maxLength - 2
        val beforeIds = contentIds(before)
        val afterIds = contentIds(after)
        var beforeBudget = available / 2
        var afterBudget = available - beforeBudget
        val unusedBefore = (beforeBudget - beforeIds.size).coerceAtLeast(0)
        val unusedAfter = (afterBudget - afterIds.size).coerceAtLeast(0)
        beforeBudget += unusedAfter
        afterBudget += unusedBefore
        val selected = beforeIds.takeLast(beforeBudget) + afterIds.take(afterBudget)
        return wrap(selected)
    }

    private fun contentIds(text: String): List<Long> {
        val content = mutableListOf<Long>()
        PRE_TOKEN_PATTERN.findAll(text).forEach { match ->
            val transformed = buildString {
                match.value.toByteArray(StandardCharsets.UTF_8).forEach { byte ->
                    append(BYTE_ENCODER[byte.toInt() and 0xff])
                }
            }
            bpe(transformed).forEach { piece ->
                content += (vocabulary[piece] ?: UNK_ID).toLong()
            }
        }

        return content
    }

    private fun wrap(selected: List<Long>): RobertaEncoding {
        val ids = LongArray(selected.size + 2)
        ids[0] = BOS_ID.toLong()
        selected.forEachIndexed { index, id -> ids[index + 1] = id }
        ids[ids.lastIndex] = EOS_ID.toLong()
        return RobertaEncoding(ids, LongArray(ids.size) { 1L })
    }

    fun encodeBatch(texts: List<String>, maxLength: Int = MAX_SEQUENCE_LENGTH): Pair<Array<LongArray>, Array<LongArray>> {
        require(texts.isNotEmpty())
        return pad(texts.map { encode(it, maxLength) })
    }

    fun pad(encoded: List<RobertaEncoding>): Pair<Array<LongArray>, Array<LongArray>> {
        require(encoded.isNotEmpty())
        val width = encoded.maxOf { it.inputIds.size }
        val ids = Array(encoded.size) { LongArray(width) { PAD_ID.toLong() } }
        val masks = Array(encoded.size) { LongArray(width) }
        encoded.forEachIndexed { row, encoding ->
            encoding.inputIds.copyInto(ids[row])
            encoding.attentionMask.copyInto(masks[row])
        }
        return ids to masks
    }

    @Synchronized
    private fun bpe(token: String): List<String> {
        bpeCache[token]?.let { return it }
        if (token.length <= 1) return listOf(token).also { bpeCache[token] = it }
        var word = token.map { it.toString() }
        while (word.size > 1) {
            var bestIndex = -1
            var bestRank = Int.MAX_VALUE
            for (index in 0 until word.lastIndex) {
                val rank = mergeRanks[pairKey(word[index], word[index + 1])] ?: continue
                if (rank < bestRank) {
                    bestRank = rank
                    bestIndex = index
                }
            }
            if (bestIndex < 0) break
            val merged = ArrayList<String>(word.size - 1)
            var index = 0
            while (index < word.size) {
                if (index == bestIndex) {
                    merged += word[index] + word[index + 1]
                    index += 2
                } else {
                    merged += word[index++]
                }
            }
            word = merged
        }
        return word.also { bpeCache[token] = it }
    }

    companion object {
        const val MAX_SEQUENCE_LENGTH = 128
        const val BOS_ID = 0
        const val PAD_ID = 1
        const val EOS_ID = 2
        const val UNK_ID = 3

        private val PRE_TOKEN_PATTERN = Regex(
            "'(?:s|t|re|ve|m|ll|d)| ?\\p{L}+| ?\\p{N}+| ?[^\\s\\p{L}\\p{N}]+|\\s+(?!\\S)|\\s+",
        )
        private val BYTE_ENCODER: CharArray = buildByteEncoder()

        fun fromFiles(vocabFile: File, mergesFile: File): RobertaTokenizer {
            val type = object : TypeToken<Map<String, Int>>() {}.type
            val vocabulary: Map<String, Int> = vocabFile.reader(Charsets.UTF_8).use { Gson().fromJson(it, type) }
            val mergeRanks = LinkedHashMap<String, Int>(50_000)
            mergesFile.useLines(Charsets.UTF_8) { lines ->
                lines.filter { it.isNotBlank() && !it.startsWith("#") }.forEachIndexed { rank, line ->
                    val separator = line.indexOf(' ')
                    require(separator > 0 && separator < line.lastIndex) { "Malformed BPE merge at rank $rank" }
                    mergeRanks[pairKey(line.substring(0, separator), line.substring(separator + 1))] = rank
                }
            }
            require(vocabulary["<s>"] == BOS_ID && vocabulary["<pad>"] == PAD_ID && vocabulary["</s>"] == EOS_ID)
            return RobertaTokenizer(vocabulary, mergeRanks)
        }

        private fun pairKey(first: String, second: String) = "$first\u0000$second"

        private fun buildByteEncoder(): CharArray {
            val direct = (33..126) + (161..172) + (174..255)
            val chars = CharArray(256)
            direct.forEach { chars[it] = it.toChar() }
            var extra = 0
            for (byte in 0..255) {
                if (chars[byte].code == 0) chars[byte] = (256 + extra++).toChar()
            }
            return chars
        }
    }
}
