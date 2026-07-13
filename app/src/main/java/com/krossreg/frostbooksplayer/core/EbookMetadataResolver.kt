package com.krossreg.frostbooksplayer.core

import org.jsoup.Jsoup

/** Metadata hints recovered from an EPUB XHTML content document. */
data class EpubDocumentHints(
    val documentHref: String,
    val title: String?,
    val author: String?,
    val coverHref: String?
)

data class ResolvedEbookMetadata(
    val title: String,
    val author: String
)

/**
 * Ranks EPUB metadata instead of blindly trusting the package document.
 *
 * Real-world EPUBs sometimes contain an ISBN, UUID, or placeholder in dc:title/
 * dc:creator while retaining the correct values in an XHTML title page. Keeping
 * this policy Android-free makes the failure modes easy to regression-test.
 */
object EbookMetadataResolver {
    private val numericIdentifier = Regex("^[0-9][0-9 ._-]{7,19}$")
    private val isbnIdentifier = Regex("^(?:urn:)?isbn(?:-1[03])?\\s*:?\\s*[0-9x ._-]{8,24}$", RegexOption.IGNORE_CASE)
    private val uuid = Regex("^[{(]?[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}[)}]?$", RegexOption.IGNORE_CASE)
    private val byline = Regex("^by\\s+(.{2,100})$", RegexOption.IGNORE_CASE)

    private val placeholderTitles = setOf(
        "unknown", "unknown title", "untitled", "no title", "title", "ebook"
    )
    private val placeholderAuthors = setOf(
        "unknown", "unknown unknown", "unknown author", "anonymous", "n/a", "none", "author"
    )

    fun resolve(
        fileName: String,
        packageTitle: String?,
        packageAuthors: List<String>,
        documentHints: List<EpubDocumentHints>
    ): ResolvedEbookMetadata {
        val fileTitle = fileName.substringBeforeLast('.', fileName).trim()
            .ifBlank { "Unknown title" }

        val title = sequenceOf(packageTitle)
            .plus(documentHints.asSequence().map { it.title })
            .filterNotNull()
            .map(String::trim)
            .firstOrNull { !isLowQualityTitle(it) }
            ?: fileTitle

        val author = packageAuthors.asSequence()
            .plus(documentHints.asSequence().mapNotNull { it.author })
            .map(String::trim)
            .firstOrNull { !isPlaceholderAuthor(it) }
            ?: "Unknown"

        return ResolvedEbookMetadata(title, author)
    }

    fun extractDocumentHints(documentHref: String, html: String): EpubDocumentHints {
        val document = Jsoup.parse(html)
        val metadata = document.select("meta").associate { element ->
            val key = (element.attr("name").ifBlank { element.attr("property") })
                .trim().lowercase()
            key to element.attr("content").trim()
        }

        val looksLikeTitlePage = documentHref.substringAfterLast('/').let { name ->
            name.contains("title", ignoreCase = true) ||
                name.contains("cover", ignoreCase = true) ||
                name.contains("front", ignoreCase = true)
        }
        val bodyTitle = if (looksLikeTitlePage) {
            document.selectFirst("body h1, body h2")?.text()?.trim()
        } else {
            null
        }

        val title = listOfNotNull(
            metadata["dc.title"],
            metadata["dc:title"],
            metadata["dcterms.title"],
            metadata["og:title"],
            document.title().trim().takeIf(String::isNotBlank),
            bodyTitle
        ).firstOrNull { !isLowQualityTitle(it) }

        val metadataAuthor = listOf(
            "author", "dc.creator", "dc:creator", "dcterms.creator",
            "schema:author", "book:author", "og:author"
        ).asSequence()
            .mapNotNull(metadata::get)
            .firstOrNull { !isPlaceholderAuthor(it) }

        val visibleByline = document.select("body p, body h1, body h2, body h3")
            .asSequence()
            .map { it.text().trim() }
            .mapNotNull { byline.matchEntire(it)?.groupValues?.getOrNull(1)?.trim() }
            .firstOrNull { !isPlaceholderAuthor(it) }

        val coverHref = document.selectFirst("link[rel~=cover][href]")?.attr("href")
            ?.trim()?.takeIf(String::isNotBlank)
            ?: document.selectFirst("body img[src]")?.attr("src")
                ?.trim()?.takeIf(String::isNotBlank)

        return EpubDocumentHints(
            documentHref = documentHref,
            title = title,
            author = metadataAuthor ?: visibleByline,
            coverHref = coverHref
        )
    }

    fun isLowQualityTitle(value: String?): Boolean {
        val title = value?.trim().orEmpty()
        if (title.isBlank() || title.lowercase() in placeholderTitles) return true
        if (uuid.matches(title) || isbnIdentifier.matches(title)) return true

        // ISBNs and other bare numeric publication identifiers are not useful
        // bookshelf titles. Require at least eight digits to avoid rejecting titles
        // such as "1984" or "2001: A Space Odyssey".
        val digits = title.filter(Char::isDigit)
        return digits.length >= 8 && numericIdentifier.matches(title)
    }

    fun isPlaceholderAuthor(value: String?): Boolean {
        val author = value?.trim().orEmpty()
        return author.isBlank() || author.lowercase() in placeholderAuthors
    }

    /** Resolves an image href relative to the XHTML document inside the EPUB ZIP. */
    fun resolveResourceHref(documentHref: String, referencedHref: String): String {
        val reference = referencedHref.substringBefore('#').substringBefore('?')
            .replace('\\', '/').trim()
        if (reference.isBlank() || reference.startsWith("data:", ignoreCase = true)) return reference

        val combined = if (reference.startsWith('/')) {
            reference.removePrefix("/")
        } else {
            val directory = documentHref.replace('\\', '/').substringBeforeLast('/', "")
            if (directory.isBlank()) reference else "$directory/$reference"
        }

        val normalized = ArrayDeque<String>()
        combined.split('/').forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> if (normalized.isNotEmpty()) normalized.removeLast()
                else -> normalized.addLast(segment)
            }
        }
        return normalized.joinToString("/")
    }
}
