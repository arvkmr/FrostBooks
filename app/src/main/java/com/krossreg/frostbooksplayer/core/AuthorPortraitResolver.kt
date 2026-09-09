package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.krossreg.frostbooksplayer.core.objects.AuthorGrouping
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

private const val AUTHOR_RESOLVER_TAG = "AuthorPortraitResolver"
private const val AUTHOR_CACHE_VERSION = 2
private const val OPEN_LIBRARY_REQUEST_INTERVAL_MS = 1_000L
private const val AUTHOR_RESOLVER_USER_AGENT =
    "FrostBooks/1.0 (Android; https://github.com/arveenk/KrossBooks)"

/**
 * Persisted by name into the author-portrait cache metadata, so each constant carries an
 * explicit wire name. Without it R8 renames the constants (and can unbox the enum outright),
 * and a cache written by one build cannot be read by the next.
 */
enum class AuthorPortraitProvider {
    @SerializedName("OPEN_LIBRARY") OPEN_LIBRARY,
    @SerializedName("WIKIPEDIA") WIKIPEDIA,
    @SerializedName("IMAGE_SEARCH") IMAGE_SEARCH,
}

data class AuthorPortraitResult(
    val bytes: ByteArray,
    val provider: AuthorPortraitProvider,
    val sourceId: String,
    val sourceUrl: String,
    val confidence: Int,
)

internal data class AuthorPortraitRequest(
    val author: String,
    val knownTitles: List<String>,
)

internal data class AuthorPortraitCandidate(
    val provider: AuthorPortraitProvider,
    val sourceId: String,
    val imageUrl: String,
    val sourceUrl: String,
    val confidence: Int,
)

/** Blocking metadata transport; callers run the resolver on Dispatchers.IO. */
internal fun interface AuthorMetadataTransport {
    fun getJson(url: String): String?
}

/**
 * Resolves a person before returning an image URL. Open Library is preferred because its
 * author IDs connect names, works and portraits. Wikipedia is the authoritative fallback.
 */
internal class AuthorIdentityResolver(
    private val transport: AuthorMetadataTransport,
    private val gson: Gson = Gson(),
) {
    fun resolve(request: AuthorPortraitRequest): AuthorPortraitCandidate? {
        val author = request.author.trim()
        if (author.isEmpty()) return null
        val titles = request.knownTitles
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinctBy(AuthorIdentityMatcher::normalizeTitle)
            .take(20)

        return resolveOpenLibrary(author, titles) ?: resolveWikipediaCandidate(author, titles)
    }

    fun resolveWikipedia(request: AuthorPortraitRequest): AuthorPortraitCandidate? {
        val author = request.author.trim()
        if (author.isEmpty()) return null
        return resolveWikipediaCandidate(
            author,
            request.knownTitles.map(String::trim).filter(String::isNotEmpty),
        )
    }

    private fun resolveOpenLibrary(
        author: String,
        knownTitles: List<String>,
    ): AuthorPortraitCandidate? {
        val response = transport.getJson(
            url(
                "https://openlibrary.org/search/authors.json",
                "q" to author,
                "limit" to "8",
            ),
        )?.let { runCatching { gson.fromJson(it, OpenLibraryAuthorResponse::class.java) }.getOrNull() }
            ?: return null

        val named = response.docs.mapNotNull { document ->
            val nameScore = AuthorIdentityMatcher.authorNameScore(
                requested = author,
                candidate = document.name,
                aliases = document.alternateNames,
            )
            if (nameScore < 80 || document.key.isBlank()) null
            else OpenLibraryScored(document, nameScore)
        }
        if (named.isEmpty()) return null

        named.forEach { scored ->
            if (knownTitles.any { AuthorIdentityMatcher.titlesMatch(it, scored.document.topWork) }) {
                scored.topWorkMatched = true
            }
        }

        val exactCandidates = named.count { it.nameScore >= 95 }
        val alreadyVerified = named.filter { it.topWorkMatched }
        if (alreadyVerified.size == 1) {
            return alreadyVerified.single().toCandidate(confidence = 96)
        }

        // A book search ties locally owned titles back to Open Library author IDs in one
        // request, avoiding a separate works request for every possible namesake.
        if (knownTitles.isNotEmpty()) {
            val books = transport.getJson(
                url(
                    "https://openlibrary.org/search.json",
                    "author" to author,
                    "fields" to "title,author_key",
                    "limit" to "100",
                ),
            )?.let { runCatching { gson.fromJson(it, OpenLibraryBookResponse::class.java) }.getOrNull() }

            books?.docs.orEmpty().forEach { book ->
                if (knownTitles.none { AuthorIdentityMatcher.titlesMatch(it, book.title) }) return@forEach
                val keys = book.authorKeys.map(::cleanOpenLibraryKey).toSet()
                named.filter { cleanOpenLibraryKey(it.document.key) in keys }
                    .forEach { it.matchedWorks.add(AuthorIdentityMatcher.normalizeTitle(book.title)) }
            }
        }

        val ranked = named.sortedByDescending(OpenLibraryScored::totalScore)
        val best = ranked.first()
        val runnerUp = ranked.getOrNull(1)
        if (best.matchedWorks.isNotEmpty()) {
            val margin = best.totalScore() - (runnerUp?.totalScore() ?: 0)
            if (margin >= 20 || runnerUp?.matchedWorks?.size != best.matchedWorks.size) {
                val confidence = (88 + best.matchedWorks.size * 4 + if (best.topWorkMatched) 4 else 0)
                    .coerceAtMost(99)
                return best.toCandidate(confidence)
            }
        }

        // Unique exact records are still useful for authors whose local books do not overlap
        // Open Library's indexed works. Common-name duplicates remain deliberately unresolved.
        if (response.numFoundExact && exactCandidates == 1) {
            return named.single { it.nameScore >= 95 }.toCandidate(confidence = 82)
        }
        return null
    }

    private fun resolveWikipediaCandidate(
        author: String,
        knownTitles: List<String>,
    ): AuthorPortraitCandidate? {
        val response = transport.getJson(
            url(
                "https://en.wikipedia.org/w/api.php",
                "action" to "query",
                "generator" to "search",
                "gsrsearch" to "$author writer",
                "gsrnamespace" to "0",
                "gsrlimit" to "6",
                "prop" to "pageimages|pageterms|extracts",
                "piprop" to "thumbnail|original",
                "pithumbsize" to "1000",
                "wbptterms" to "description",
                "exintro" to "1",
                "explaintext" to "1",
                "format" to "json",
                "formatversion" to "2",
            ),
        )?.let { runCatching { gson.fromJson(it, WikipediaResponse::class.java) }.getOrNull() }
            ?: return null

        val ranked = response.query?.pages.orEmpty().mapNotNull { page ->
            val imageUrl = page.original?.source.orEmpty().ifBlank { page.thumbnail?.source.orEmpty() }
            if (imageUrl.isBlank() || page.title.contains("disambiguation", ignoreCase = true)) {
                return@mapNotNull null
            }
            val nameScore = AuthorIdentityMatcher.authorNameScore(
                requested = author,
                candidate = page.title.substringBefore(" ("),
                aliases = emptyList(),
            )
            if (nameScore < 80) return@mapNotNull null

            val description = page.terms?.descriptions.orEmpty().joinToString(" ")
            val evidence = "$description ${page.extract}"
            if (!AuthorIdentityMatcher.hasWritingOccupation(evidence)) return@mapNotNull null
            val workMatches = knownTitles.count { AuthorIdentityMatcher.titleAppearsInText(it, evidence) }
            val score = nameScore + 45 + workMatches.coerceAtMost(3) * 55
            WikipediaScored(page, imageUrl, workMatches, score)
        }.sortedByDescending { it.score }

        val best = ranked.firstOrNull() ?: return null
        val runnerUp = ranked.getOrNull(1)
        val margin = best.score - (runnerUp?.score ?: 0)
        if (best.workMatches == 0 && margin < 20 && ranked.size > 1) return null

        val confidence = if (best.workMatches > 0) 92 else 84
        return AuthorPortraitCandidate(
            provider = AuthorPortraitProvider.WIKIPEDIA,
            sourceId = best.page.pageId.toString(),
            imageUrl = best.imageUrl,
            sourceUrl = "https://en.wikipedia.org/?curid=${best.page.pageId}",
            confidence = confidence,
        )
    }

    private fun OpenLibraryScored.toCandidate(confidence: Int): AuthorPortraitCandidate {
        val key = cleanOpenLibraryKey(document.key)
        return AuthorPortraitCandidate(
            provider = AuthorPortraitProvider.OPEN_LIBRARY,
            sourceId = key,
            imageUrl = "https://covers.openlibrary.org/a/olid/$key-L.jpg?default=false",
            sourceUrl = "https://openlibrary.org/authors/$key",
            confidence = confidence,
        )
    }

    private fun url(base: String, vararg parameters: Pair<String, String>): String =
        base + parameters.joinToString(prefix = "?", separator = "&") { (key, value) ->
            "${encode(key)}=${encode(value)}"
        }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.toString())
}

/** Android-facing cache, image download and low-confidence image-search fallback. */
internal class AuthorPortraitResolver(
    context: Context,
    private val metadataTransport: AuthorMetadataTransport = HttpAuthorMetadataTransport(),
) {
    private val applicationContext = context.applicationContext
    /**
     * Portraits are part of the library presentation, not disposable network data. Keeping
     * them in filesDir prevents Android's cache cleanup from causing every author tile to
     * repeat its online lookup after an app restart.
     */
    private val cacheDirectory = File(applicationContext.filesDir, "author_portraits").apply { mkdirs() }
    private val gson = Gson()
    private val identityResolver = AuthorIdentityResolver(metadataTransport, gson)
    private val coverApi = CoverApi(applicationContext)

    fun resolve(author: String, knownTitles: List<String>): AuthorPortraitResult? {
        val request = AuthorPortraitRequest(author.trim(), knownTitles)
        if (request.author.isEmpty()) return null
        val cacheKey = AuthorPortraitCacheKey.forRequest(request)
        readCache(cacheKey)?.let { return it }

        var authoritative = identityResolver.resolve(request)
        if (authoritative != null) {
            var bytes = coverApi.downloadImage(authoritative.imageUrl)
            if (bytes == null && authoritative.provider == AuthorPortraitProvider.OPEN_LIBRARY) {
                authoritative = identityResolver.resolveWikipedia(request)
                bytes = authoritative?.let { coverApi.downloadImage(it.imageUrl) }
            }
            if (bytes != null) {
                val verified = requireNotNull(authoritative)
                return AuthorPortraitResult(
                    bytes = bytes,
                    provider = verified.provider,
                    sourceId = verified.sourceId,
                    sourceUrl = verified.sourceUrl,
                    confidence = verified.confidence,
                ).also { saveCache(cacheKey, it) }
            }
            Log.d(AUTHOR_RESOLVER_TAG, "Verified identity had no usable portrait for $author")
        }

        val fallback = coverApi.getAuthorImageBytes(request.author, request.knownTitles) ?: return null
        return AuthorPortraitResult(
            bytes = fallback,
            provider = AuthorPortraitProvider.IMAGE_SEARCH,
            sourceId = AuthorGrouping.normalize(request.author),
            sourceUrl = "",
            confidence = 65,
        ).also { saveCache(cacheKey, it) }
    }

    private fun readCache(key: String): AuthorPortraitResult? {
        val imageFile = File(cacheDirectory, "$key.jpg")
        val metadataFile = File(cacheDirectory, "$key.json")
        if (!imageFile.isFile || !metadataFile.isFile) return null
        return try {
            val metadata = gson.fromJson(metadataFile.readText(), AuthorPortraitCacheMetadata::class.java)
            val bytes = imageFile.readBytes()
            if (bytes.isEmpty()) null else AuthorPortraitResult(
                bytes = bytes,
                provider = metadata.provider,
                sourceId = metadata.sourceId,
                sourceUrl = metadata.sourceUrl,
                confidence = metadata.confidence,
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun saveCache(key: String, result: AuthorPortraitResult) {
        try {
            cacheDirectory.mkdirs()
            writeAtomically(File(cacheDirectory, "$key.jpg"), result.bytes)
            writeAtomically(
                File(cacheDirectory, "$key.json"),
                gson.toJson(
                    AuthorPortraitCacheMetadata(
                        provider = result.provider,
                        sourceId = result.sourceId,
                        sourceUrl = result.sourceUrl,
                        confidence = result.confidence,
                    ),
                ).toByteArray(StandardCharsets.UTF_8),
            )
        } catch (error: Exception) {
            Log.w(AUTHOR_RESOLVER_TAG, "Could not persist author portrait", error)
        }
    }

    private fun writeAtomically(destination: File, contents: ByteArray) {
        val atomicFile = AtomicFile(destination)
        val output: FileOutputStream = atomicFile.startWrite()
        try {
            output.write(contents)
            atomicFile.finishWrite(output)
        } catch (error: Exception) {
            atomicFile.failWrite(output)
            throw error
        }
    }
}

/**
 * A portrait remains valid when an author gains, loses, or reorders books in the library.
 * Known titles are used to disambiguate the first lookup, but must not fragment the
 * persistent cache and force a new network lookup for the same author tile.
 */
internal object AuthorPortraitCacheKey {
    fun forRequest(request: AuthorPortraitRequest): String {
        val identity = AuthorIdentityMatcher.normalizeAuthor(request.author)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$AUTHOR_CACHE_VERSION:$identity".toByteArray(StandardCharsets.UTF_8))
        return "portrait_v${AUTHOR_CACHE_VERSION}_" + digest.take(16).joinToString("") { "%02x".format(it) }
    }
}

internal object AuthorIdentityMatcher {
    private val titleStopWords = setOf(
        "a", "an", "and", "at", "book", "by", "edition", "for", "from", "in", "of", "on",
        "series", "the", "to", "unabridged",
    )
    private val writingOccupation = Regex(
        "\\b(author|biographer|comic book writer|essayist|historian|journalist|novelist|philosopher|playwright|poet|screenwriter|writer)\\b",
        RegexOption.IGNORE_CASE,
    )

    fun authorNameScore(requested: String, candidate: String, aliases: List<String>): Int {
        val requestedNormalized = normalizeAuthor(requested)
        if (requestedNormalized.isEmpty()) return 0
        val names = listOf(candidate) + aliases
        return names.maxOfOrNull { name ->
            val normalized = normalizeAuthor(name)
            when {
                normalized == requestedNormalized -> 100
                normalized.replace(" ", "") == requestedNormalized.replace(" ", "") -> 98
                normalized.split(' ').filter(String::isNotBlank).toSet() ==
                    requestedNormalized.split(' ').filter(String::isNotBlank).toSet() -> 96
                AuthorGrouping.areSimilar(requested, name) -> 86
                else -> 0
            }
        } ?: 0
    }

    fun titlesMatch(first: String, second: String): Boolean {
        val a = titleTokens(first)
        val b = titleTokens(second)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        val shared = a.intersect(b).size.toDouble()
        val containment = shared / minOf(a.size, b.size)
        val union = a.union(b).size.toDouble()
        val jaccard = shared / union
        return containment >= 0.85 && jaccard >= 0.62
    }

    fun titleAppearsInText(title: String, text: String): Boolean {
        val wanted = orderedTitleTokens(title)
        if (wanted.isEmpty()) return false
        if (wanted.size == 1 && wanted.single().length < 4 && wanted.single().none(Char::isDigit)) {
            return false
        }
        val textTokens = normalize(text).split(' ')
            .filter { it.isNotBlank() && it !in titleStopWords }
        if (textTokens.size < wanted.size) return false
        return textTokens.windowed(wanted.size).any { it == wanted }
    }

    fun hasWritingOccupation(text: String): Boolean = writingOccupation.containsMatchIn(text)

    fun normalizeAuthor(value: String): String {
        val reordered = if (',' in value) {
            val parts = value.split(',', limit = 2)
            "${parts[1]} ${parts[0]}"
        } else value
        return normalize(reordered)
    }

    fun normalizeTitle(value: String): String = titleTokens(value).joinToString(" ")

    private fun titleTokens(value: String): Set<String> {
        return orderedTitleTokens(value).toSet()
    }

    private fun orderedTitleTokens(value: String): List<String> {
        val withoutSeriesSuffixes = value
            .replace(Regex("\\[[^]]*]"), " ")
            .replace(Regex("\\([^)]*(?:#|book|series|volume)[^)]*\\)", RegexOption.IGNORE_CASE), " ")
        return normalize(withoutSeriesSuffixes).split(' ')
            .filter { it.isNotBlank() && it !in titleStopWords }
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
}

private class HttpAuthorMetadataTransport : AuthorMetadataTransport {
    private val openLibraryLock = Any()
    private var lastOpenLibraryRequestAt = 0L

    override fun getJson(url: String): String? {
        if (URL(url).host.endsWith("openlibrary.org")) throttleOpenLibrary()
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", AUTHOR_RESOLVER_USER_AGENT)
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Accept-Language", "en-US,en;q=0.8")
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun throttleOpenLibrary() {
        synchronized(openLibraryLock) {
            val now = System.currentTimeMillis()
            val wait = OPEN_LIBRARY_REQUEST_INTERVAL_MS - (now - lastOpenLibraryRequestAt)
            if (wait > 0) Thread.sleep(wait)
            lastOpenLibraryRequestAt = System.currentTimeMillis()
        }
    }
}

// ── Gson-bound payloads ───────────────────────────────────────────────────
//
// Every field below is read reflectively by Gson, so every field carries an explicit
// @SerializedName. Without it R8 renames (or drops) the Kotlin property in the release
// build and Gson silently binds nothing -- the OpenLibrary and Wikipedia lookups then
// return empty results in the shipped app while working perfectly in debug.
// AuthorPortraitDtoWireNameTest pins these names.

internal data class OpenLibraryAuthorResponse(
    @SerializedName("numFoundExact") val numFoundExact: Boolean = false,
    @SerializedName("docs") val docs: List<OpenLibraryAuthorDocument> = emptyList(),
)

internal data class OpenLibraryAuthorDocument(
    @SerializedName("key") val key: String = "",
    @SerializedName("name") val name: String = "",
    @SerializedName("alternate_names") val alternateNames: List<String> = emptyList(),
    @SerializedName("top_work") val topWork: String = "",
)

internal data class OpenLibraryBookResponse(
    @SerializedName("docs") val docs: List<OpenLibraryBookDocument> = emptyList(),
)

internal data class OpenLibraryBookDocument(
    @SerializedName("title") val title: String = "",
    @SerializedName("author_key") val authorKeys: List<String> = emptyList(),
)

internal data class WikipediaResponse(
    @SerializedName("query") val query: WikipediaQuery? = null,
)

internal data class WikipediaQuery(
    @SerializedName("pages") val pages: List<WikipediaPage> = emptyList(),
)

internal data class WikipediaPage(
    @SerializedName("pageid") val pageId: Long = 0,
    @SerializedName("title") val title: String = "",
    @SerializedName("extract") val extract: String = "",
    @SerializedName("thumbnail") val thumbnail: WikipediaImage? = null,
    @SerializedName("original") val original: WikipediaImage? = null,
    @SerializedName("terms") val terms: WikipediaTerms? = null,
)

internal data class WikipediaImage(
    @SerializedName("source") val source: String = "",
)

internal data class WikipediaTerms(
    @SerializedName("description") val description: List<String> = emptyList(),
) {
    val descriptions: List<String> get() = description
}

/** Written next to each cached portrait as `<key>.json`; the names pin that on-disk format. */
internal data class AuthorPortraitCacheMetadata(
    @SerializedName("provider") val provider: AuthorPortraitProvider = AuthorPortraitProvider.IMAGE_SEARCH,
    @SerializedName("sourceId") val sourceId: String = "",
    @SerializedName("sourceUrl") val sourceUrl: String = "",
    @SerializedName("confidence") val confidence: Int = 0,
)

private data class OpenLibraryScored(
    val document: OpenLibraryAuthorDocument,
    val nameScore: Int,
    var topWorkMatched: Boolean = false,
    val matchedWorks: MutableSet<String> = linkedSetOf(),
) {
    fun totalScore(): Int = nameScore + (if (topWorkMatched) 75 else 0) + matchedWorks.size * 80
}

private data class WikipediaScored(
    val page: WikipediaPage,
    val imageUrl: String,
    val workMatches: Int,
    val score: Int,
)

private fun cleanOpenLibraryKey(value: String): String = value.substringAfterLast('/')
