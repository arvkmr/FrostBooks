package com.krossreg.frostbooksplayer.audiobookshelf.upload

import java.nio.charset.StandardCharsets

internal data class AbsLocalUploadMetadata(
    val audioBookId: Long,
    val title: String,
    val author: String,
    val narrator: String,
    val publishedYear: String,
    val genres: String,
    val series: String,
)

/** Builds a scanner-compatible OPF sidecar from every metadata field FrostBooks stores locally. */
internal fun buildAbsMetadataOpf(metadata: AbsLocalUploadMetadata): ByteArray {
    val sequence = Regex("""(?i)^Book\s+(\d+)\s+-\s+""")
        .find(metadata.title)
        ?.groupValues
        ?.getOrNull(1)
        ?.toIntOrNull()
        ?.toString()
    val genres = metadata.genres
        .split(Regex("""\s*(?://|/|;)\s*"""))
        .map(String::trim)
        .filter(String::isNotBlank)
        .distinct()
    val xml = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?>""")
        append('\n')
        append(
            """<package xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf" unique-identifier="FrostBooksId" version="2.0">""",
        )
        append("\n  <metadata>\n")
        append("    <dc:identifier id=\"FrostBooksId\">urn:frostbooks:${metadata.audioBookId}</dc:identifier>\n")
        append("    <dc:title>${metadata.title.xmlEscaped()}</dc:title>\n")
        metadata.author.takeIf(String::isNotBlank)?.let {
            append("    <dc:creator opf:role=\"aut\">${it.xmlEscaped()}</dc:creator>\n")
        }
        metadata.narrator.takeIf(String::isNotBlank)?.let {
            append("    <dc:creator opf:role=\"nrt\">${it.xmlEscaped()}</dc:creator>\n")
        }
        metadata.publishedYear.takeIf(String::isNotBlank)?.let {
            append("    <dc:date>${it.xmlEscaped()}</dc:date>\n")
        }
        genres.forEach { append("    <dc:subject>${it.xmlEscaped()}</dc:subject>\n") }
        metadata.series.takeIf(String::isNotBlank)?.let {
            append("    <meta name=\"calibre:series\" content=\"${it.xmlEscaped()}\" />\n")
            sequence?.let { value ->
                append("    <meta name=\"calibre:series_index\" content=\"$value\" />\n")
            }
        }
        append("  </metadata>\n</package>\n")
    }
    return xml.toByteArray(StandardCharsets.UTF_8)
}

private fun String.xmlEscaped(): String = buildString(length) {
    this@xmlEscaped.forEach { character ->
        append(
            when (character) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> "&quot;"
                '\'' -> "&apos;"
                else -> character
            },
        )
    }
}
