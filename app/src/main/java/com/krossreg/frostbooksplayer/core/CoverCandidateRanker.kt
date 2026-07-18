package com.krossreg.frostbooksplayer.core

import java.net.URI
import java.text.Normalizer
import java.util.Locale

/** The identity information available locally for validating an image-search result. */
internal sealed interface CoverSearchRequest {
    data class Author(val name: String, val knownTitles: List<String> = emptyList()) : CoverSearchRequest
    data class Book(val title: String, val author: String) : CoverSearchRequest
    data class Generic(val query: String) : CoverSearchRequest
}

/**
 * Ranks image-search results by identity, source reputation and usable dimensions.
 *
 * DuckDuckGo returns both an image URL and the page that contained it. The page is
 * important: without it, a Goodreads author profile and a random Pinterest thumbnail
 * are indistinguishable and the first result is often the wrong person or a book cover.
 */
internal object CoverCandidateRanker {
    private const val MIN_AUTHOR_SCORE = 90
    private const val MIN_BOOK_SCORE = 70
    private const val MIN_GENERIC_SCORE = 20

    private val placeholders = listOf(
        "nophoto", "no-photo", "no_photo", "placeholder", "default-avatar",
        "default_avatar", "blank-profile", "missing-image",
    )
    private val socialHosts = listOf(
        "pinterest.", "facebook.", "instagram.", "tiktok.", "x.com", "twitter.",
        "linkedin.",
    )
    private val publisherHosts = listOf(
        "penguinrandomhouse.", "harpercollins.", "macmillan.",
        "simonandschuster.", "hachettebookgroup.", "scholastic.",
    )
    private val titleStopWords = setOf(
        "a", "an", "and", "at", "by", "for", "from", "in", "of", "on", "the", "to",
    )

    fun rank(
        candidates: List<CoverApi.Cover>,
        request: CoverSearchRequest,
    ): List<CoverApi.Cover> {
        return candidates.asSequence()
            .filter { it.url.isNotBlank() || it.thumbnailUrl.isNotBlank() }
            .mapNotNull { candidate -> score(candidate, request)?.let { candidate to it } }
            .filter { (_, score) -> score >= minimumScore(request) }
            .distinctBy { (candidate, _) -> candidate.url.ifBlank { candidate.thumbnailUrl } }
            .sortedWith(
                compareByDescending<Pair<CoverApi.Cover, Int>> { it.second }
                    .thenByDescending { (candidate, _) -> candidate.width.toLong() * candidate.height },
            )
            .map { it.first }
            .toList()
    }

    internal fun score(candidate: CoverApi.Cover, request: CoverSearchRequest): Int? {
        val rawMetadata = listOf(
            candidate.title,
            candidate.source,
            candidate.sourceUrl,
            candidate.url,
            candidate.thumbnailUrl,
        ).joinToString(" ")
        val metadata = normalize(rawMetadata)
        val rawLower = rawMetadata.lowercase(Locale.ROOT)
        if (placeholders.any(rawLower::contains)) return null

        val sourceHost = host(candidate.sourceUrl)
        if (socialHosts.any(sourceHost::contains)) return null

        return when (request) {
            is CoverSearchRequest.Author -> scoreAuthor(candidate, request, metadata, rawLower, sourceHost)
            is CoverSearchRequest.Book -> scoreBook(candidate, request, metadata, rawLower, sourceHost)
            is CoverSearchRequest.Generic -> scoreGeneric(candidate, request.query, metadata, sourceHost)
        }
    }

    private fun scoreAuthor(
        candidate: CoverApi.Cover,
        request: CoverSearchRequest.Author,
        metadata: String,
        rawLower: String,
        sourceHost: String,
    ): Int? {
        if (isBookPage(rawLower) || "/books/" in candidate.url.lowercase(Locale.ROOT)) return null

        val authorTokens = canonicalAuthorTokens(request.name)
        if (authorTokens.isEmpty()) return null
        val metadataTokens = metadata.split(' ').filter(String::isNotBlank).toSet()
        val meaningful = authorTokens.filter { it.length > 1 }
        val identityTokens = meaningful.ifEmpty { authorTokens }
        val familyName = identityTokens.last()
        if (familyName !in metadataTokens) return null

        // For ordinary two-part names, a surname-only namesake is not safe enough.
        if (identityTokens.size > 1 && identityTokens.first() !in metadataTokens) return null

        val coverage = coverage(authorTokens, metadataTokens)
        var score = when {
            coverage == 1.0 -> 100
            coverage >= 0.66 -> 75
            coverage >= 0.5 -> 50
            else -> 30
        }

        score += when {
            isGoodreadsAuthor(candidate, rawLower, sourceHost) -> 190
            isWikipedia(candidate, sourceHost) -> 145
            publisherHosts.any(sourceHost::contains) -> 105
            sourceHost.replace("-", "").contains(familyName.replace("-", "")) -> 70
            else -> 15
        }
        score += request.knownTitles.count {
            AuthorIdentityMatcher.titleAppearsInText(it, rawLower)
        }.coerceAtMost(2) * 45
        score += portraitShapeScore(candidate)
        return score
    }

    private fun scoreBook(
        candidate: CoverApi.Cover,
        request: CoverSearchRequest.Book,
        metadata: String,
        rawLower: String,
        sourceHost: String,
    ): Int? {
        if (isAuthorPage(rawLower) || "/authors/" in candidate.url.lowercase(Locale.ROOT)) return null
        if (isProfileImage(candidate) || isTinyImage(candidate)) return null

        val metadataTokens = metadata.split(' ').filter(String::isNotBlank).toSet()
        val titleTokens = tokens(request.title).filter { it !in titleStopWords }
        if (titleTokens.isEmpty()) return null
        val titleCoverage = coverage(titleTokens, metadataTokens)
        if (titleCoverage < 0.5) return null

        val trustedBookSource = isGoodreadsBook(candidate, rawLower, sourceHost) ||
            isOpenLibrary(rawLower, sourceHost) || isGoogleBooks(rawLower, sourceHost)
        val authorTokens = canonicalAuthorTokens(request.author).filter { it.length > 1 }
        val authorCoverage = coverage(authorTokens, metadataTokens)
        if (authorTokens.isNotEmpty() && authorCoverage == 0.0 && !trustedBookSource) return null

        var score = when {
            titleCoverage == 1.0 -> 120
            titleCoverage >= 0.75 -> 85
            else -> 50
        }
        score += when {
            authorTokens.isEmpty() -> 0
            authorCoverage == 1.0 -> 70
            authorCoverage >= 0.5 -> 40
            else -> -20 // Exact trusted book pages sometimes omit the author in their result title.
        }
        score += when {
            isGoodreadsBook(candidate, rawLower, sourceHost) -> 190
            isOpenLibrary(rawLower, sourceHost) -> 155
            isGoogleBooks(rawLower, sourceHost) -> 135
            publisherHosts.any(sourceHost::contains) -> 105
            sourceHost.contains("amazon.") || sourceHost.contains("audible.") -> 55
            else -> 10
        }
        score += bookShapeScore(candidate)
        return score
    }

    private fun scoreGeneric(
        candidate: CoverApi.Cover,
        query: String,
        metadata: String,
        sourceHost: String,
    ): Int? {
        val queryTokens = tokens(query).filter { it !in titleStopWords }
        val metadataTokens = metadata.split(' ').filter(String::isNotBlank).toSet()
        val match = coverage(queryTokens, metadataTokens)
        if (queryTokens.isNotEmpty() && match < 0.35) return null
        var score = (match * 100).toInt()
        score += when {
            sourceHost.contains("goodreads.") || sourceHost.endsWith("goodreads.com") -> 80
            isOpenLibrary(metadata, sourceHost) -> 65
            isGoogleBooks(metadata, sourceHost) -> 55
            else -> 0
        }
        score += bookShapeScore(candidate)
        return score
    }

    private fun portraitShapeScore(candidate: CoverApi.Cover): Int {
        if (candidate.width <= 0 || candidate.height <= 0) return 0
        if (candidate.width < 80 || candidate.height < 80) return -80
        val ratio = candidate.width.toDouble() / candidate.height
        return when {
            ratio in 0.55..1.05 -> 35
            ratio in 1.05..1.25 -> 15
            ratio > 1.6 -> -55
            else -> -10
        } + resolutionScore(candidate)
    }

    private fun bookShapeScore(candidate: CoverApi.Cover): Int {
        if (candidate.width <= 0 || candidate.height <= 0) return 0
        if (candidate.width < 80 || candidate.height < 100) return -80
        val ratio = candidate.width.toDouble() / candidate.height
        return when {
            ratio in 0.55..0.82 -> 35
            ratio in 0.45..1.0 -> 15
            ratio > 1.25 -> -50
            else -> -15
        } + resolutionScore(candidate)
    }

    private fun resolutionScore(candidate: CoverApi.Cover): Int {
        val longestEdge = maxOf(candidate.width, candidate.height)
        return when {
            longestEdge >= 1000 -> 20
            longestEdge >= 500 -> 12
            longestEdge >= 250 -> 5
            else -> 0
        }
    }

    private fun isGoodreadsAuthor(candidate: CoverApi.Cover, raw: String, sourceHost: String): Boolean {
        val image = candidate.url.lowercase(Locale.ROOT)
        return (isGoodreads(sourceHost, candidate.source) && isAuthorPage(raw)) ||
            (("gr-assets.com" in image || "goodreads.com" in image) && "/authors/" in image)
    }

    private fun isGoodreadsBook(candidate: CoverApi.Cover, raw: String, sourceHost: String): Boolean {
        val image = candidate.url.lowercase(Locale.ROOT)
        return (isGoodreads(sourceHost, candidate.source) && isBookPage(raw)) ||
            (("gr-assets.com" in image || "goodreads.com" in image) && "/books/" in image)
    }

    private fun isGoodreads(sourceHost: String, source: String): Boolean =
        sourceHost.endsWith("goodreads.com") || sourceHost.contains(".goodreads.com") ||
            source.equals("Goodreads", ignoreCase = true)

    /** Goodreads book pages occasionally surface a user avatar as an image-search result. */
    private fun isProfileImage(candidate: CoverApi.Cover): Boolean {
        val urls = "${candidate.url} ${candidate.thumbnailUrl}".lowercase(Locale.ROOT)
        return listOf(
            "/users/", "%2fusers%2f", "/user/", "%2fuser%2f",
            "/avatars/", "%2favatars%2f", "/profile/", "%2fprofile%2f",
        ).any(urls::contains)
    }

    /** Reject image-search thumbnails that cannot provide usable book-cover artwork. */
    private fun isTinyImage(candidate: CoverApi.Cover): Boolean {
        if (candidate.width in 1..99 || candidate.height in 1..99) return true
        val urls = "${candidate.url} ${candidate.thumbnailUrl}".lowercase(Locale.ROOT)
        return Regex("[?&](?:w|width)=([1-9][0-9]?)(&|$)")
            .containsMatchIn(urls)
    }

    private fun isWikipedia(candidate: CoverApi.Cover, sourceHost: String): Boolean =
        sourceHost.contains("wikipedia.org") || sourceHost.contains("wikimedia.org") ||
            candidate.source.contains("Wikipedia", ignoreCase = true)

    private fun isOpenLibrary(raw: String, sourceHost: String): Boolean =
        sourceHost.contains("openlibrary.org") || "open library" in raw

    private fun isGoogleBooks(raw: String, sourceHost: String): Boolean =
        sourceHost.contains("books.google.") || sourceHost == "books.google.com" || "google books" in raw

    private fun isAuthorPage(raw: String): Boolean =
        "/author/" in raw || "/authors/" in raw || " author profile" in raw

    private fun isBookPage(raw: String): Boolean =
        "/book/show/" in raw || "/book/" in raw || "/books/" in raw || " book cover" in raw

    private fun minimumScore(request: CoverSearchRequest): Int = when (request) {
        is CoverSearchRequest.Author -> MIN_AUTHOR_SCORE
        is CoverSearchRequest.Book -> MIN_BOOK_SCORE
        is CoverSearchRequest.Generic -> MIN_GENERIC_SCORE
    }

    private fun coverage(needles: List<String>, haystack: Set<String>): Double {
        if (needles.isEmpty()) return 0.0
        return needles.count(haystack::contains).toDouble() / needles.size
    }

    private fun canonicalAuthorTokens(author: String): List<String> {
        val canonical = if (',' in author) {
            val parts = author.split(',', limit = 2)
            "${parts[1]} ${parts[0]}"
        } else {
            author
        }
        return tokens(canonical)
    }

    private fun tokens(value: String): List<String> =
        normalize(value).split(' ').filter(String::isNotBlank).distinct()

    private fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}+"), "")
        .lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()

    private fun host(url: String): String = runCatching {
        URI(url).host.orEmpty().lowercase(Locale.ROOT).removePrefix("www.")
    }.getOrDefault("")
}
