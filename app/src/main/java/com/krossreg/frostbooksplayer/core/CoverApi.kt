package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.utils.ImageUtils
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

private const val TAG = "CoverApi"
private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x86) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/123.0.0.0 Safari/537.36"
private const val CACHE_VERSION = 2

class CoverApi(private val context: Context) {

    private val cacheDir = File(context.cacheDir, "web_covers")

    init {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
    }

    internal data class SearchQuery(val bookName: String, val author: String? = null) {
        fun toSearchString(): String {
            return if (!author.isNullOrBlank()) "$bookName by $author cover art" else "$bookName cover art".trim()
        }
    }

    data class Cover(
        val id: String,
        val url: String,
        val thumbnailUrl: String = "",
        val sourceUrl: String = "",
        val title: String = "",
        val source: String = "",
        val width: Int = 0,
        val height: Int = 0,
    )

    internal data class ImageSearchResult(
        val width: Int?,
        val height: Int?,
        val image: String?,
        val thumbnail: String?,
        val sourceUrl: String?,
        val title: String?,
        val source: String?,
    )

    data class SearchResponse(
        val covers: List<Cover>,
        val nextPageKey: String? = null,
    ) {
        companion object {
            fun fromJson(jsonString: String): SearchResponse {
                val imageResults = parseImageResults(jsonString)
                val nextRegex = """"next":"([^"]+)"""".toRegex()
                val nextMatch = nextRegex.find(jsonString)
                var nextKey: String? = null
                if (nextMatch != null) {
                    nextKey = nextMatch.groupValues[1]
                }

                val covers = imageResults.mapIndexed { index, result -> createCoverFromResult(result, index) }
                return SearchResponse(covers, nextKey)
            }

            private fun parseImageResults(jsonString: String): List<ImageSearchResult> {
                return try {
                    val gson = Gson()
                    val responseMap = gson.fromJson(jsonString, Map::class.java)
                    val resultsList = responseMap["results"] as? List<*> ?: emptyList<Any>()
                    
                    resultsList.mapNotNull { rawResult ->
                        val res = rawResult as? Map<*, *> ?: return@mapNotNull null
                        ImageSearchResult(
                            width = (res["width"] as? Number)?.toInt(),
                            height = (res["height"] as? Number)?.toInt(),
                            image = res["image"] as? String,
                            thumbnail = res["thumbnail"] as? String,
                            sourceUrl = res["url"] as? String,
                            title = res["title"] as? String,
                            source = res["source"] as? String,
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse JSON with Gson: ${e.message}", e)
                    emptyList()
                }
            }

            private fun createCoverFromResult(imageResult: ImageSearchResult, index: Int): Cover {
                val url = imageResult.image ?: ""
                val thumbnailUrl = imageResult.thumbnail ?: ""
                return Cover(
                    id = "${url.hashCode()}_$index",
                    url = url,
                    thumbnailUrl = thumbnailUrl,
                    sourceUrl = imageResult.sourceUrl.orEmpty(),
                    title = imageResult.title.orEmpty(),
                    source = imageResult.source.orEmpty(),
                    width = imageResult.width ?: 0,
                    height = imageResult.height ?: 0,
                )
            }
        }
    }

    /**
     * Main entry point to get image bytes for a query.
     * Checks local cache first.
     */
    fun getImageBytes(query: String, isPortrait: Boolean = false): ByteArray? {
        return if (isPortrait) {
            getAuthorImageBytes(query)
        } else {
            getRankedImageBytes(
                cacheIdentity = "generic:$query",
                searchQuery = query,
                request = CoverSearchRequest.Generic(query),
            )
        }
    }

    /** Searches for an author photo, preferring an exact author profile on a trusted site. */
    fun getAuthorImageBytes(author: String, knownTitles: List<String> = emptyList()): ByteArray? {
        val cleanedAuthor = author.trim()
        if (cleanedAuthor.isEmpty()) return null
        val identityTitles = knownTitles.map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .sortedByDescending { AuthorIdentityMatcher.normalizeTitle(it).length }
            .take(2)
        val searchQuery = buildString {
            append('"').append(cleanedAuthor).append("\" author portrait Goodreads Wikipedia")
            identityTitles.firstOrNull()?.let { append(" \"").append(it).append('"') }
        }
        return getRankedImageBytes(
            cacheIdentity = "author:$cleanedAuthor:${identityTitles.joinToString("|")}",
            searchQuery = searchQuery,
            request = CoverSearchRequest.Author(cleanedAuthor, identityTitles),
        )
    }

    /** Searches with title and author kept separate so similarly named books can be rejected. */
    fun getBookCoverImageBytes(
        bookName: String,
        author: String? = null,
        forceRefresh: Boolean = false,
    ): ByteArray? {
        val cleanedTitle = bookName.trim()
        val cleanedAuthor = author?.trim().orEmpty()
        if (cleanedTitle.isEmpty()) return null
        val searchQuery = buildString {
            append('"').append(cleanedTitle).append("\" book cover Goodreads Open Library")
            if (cleanedAuthor.isNotEmpty()) append(" \"").append(cleanedAuthor).append('"')
        }
        return getRankedImageBytes(
            cacheIdentity = "book:$cleanedTitle:$cleanedAuthor",
            searchQuery = searchQuery,
            request = CoverSearchRequest.Book(cleanedTitle, cleanedAuthor),
            forceRefresh = forceRefresh,
        )
    }

    private fun getRankedImageBytes(
        cacheIdentity: String,
        searchQuery: String,
        request: CoverSearchRequest,
        forceRefresh: Boolean = false,
    ): ByteArray? {
        val cacheFile = File(cacheDir, getSafeFileName(cacheIdentity))

        if (!forceRefresh && cacheFile.exists()) {
            try {
                return cacheFile.readBytes()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read cached image for: $cacheIdentity", e)
            }
        }

        val candidates = searchForImages(searchQuery, request)
        for (candidate in candidates.take(8)) {
            val urls = listOf(candidate.url, candidate.thumbnailUrl)
                .filter { it.startsWith("https://") || it.startsWith("http://") }
                .distinct()
            for (url in urls) {
                val imageBytes = downloadImage(url) ?: continue
                saveToCache(cacheIdentity, imageBytes)
                return imageBytes
            }
        }

        Log.w(TAG, "No downloadable image found for: $searchQuery")
        return null
    }

    private fun getSafeFileName(query: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$CACHE_VERSION:$query".toByteArray(StandardCharsets.UTF_8))
            .take(16)
            .joinToString("") { "%02x".format(it) }
        return "cover_v${CACHE_VERSION}_$digest.jpg"
    }

    private fun saveToCache(query: String, data: ByteArray) {
        try {
            val cacheFile = File(cacheDir, getSafeFileName(query))
            cacheFile.writeBytes(data)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to cache image for: $query", e)
        }
    }

    private fun searchForImages(
        queryString: String,
        request: CoverSearchRequest,
    ): List<Cover> {
        return try {
            val ranked = CoverCandidateRanker.rank(searchCover(queryString).covers, request)
            if (ranked.isEmpty()) {
                Log.w(TAG, "No relevant image results for query: $queryString")
            } else {
                val best = ranked.first()
                Log.d(TAG, "Best image for $queryString: ${best.url} from ${best.sourceUrl}")
            }
            ranked
        } catch (e: Exception) {
            Log.e(TAG, "Failed to search image for: $queryString", e)
            emptyList()
        }
    }

    internal fun downloadImage(url: String): ByteArray? {
        var connection: HttpURLConnection? = null
        try {
            val urlObj = URL(url)
            connection = urlObj.openConnection() as HttpURLConnection
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            
            val inputStream = connection.inputStream
            val bytes = inputStream.readBytes()
            
            // Validate it's an image
            // Search providers can return poster-sized originals. The app stores cover art,
            // so decoding beyond this size only increases peak memory and cache size.
            val bitmap = ImageUtils.decodeSampledBitmapFromBytes(bytes, 1600, 1600) ?: return null
            
            val outputStream = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 85, outputStream)
            return outputStream.toByteArray()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to download image: $url", e)
        } finally {
            connection?.disconnect()
        }
        return null
    }

    private fun performRequest(url: String, referer: String? = null): String? {
        var connection: HttpURLConnection? = null
        try {
            val urlObj = URL(url)
            connection = urlObj.openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            connection.setRequestProperty("Accept-Language", "en-US,en;q=0.5")
            connection.setRequestProperty("Referer", referer ?: "https://duckduckgo.com/")
            connection.setRequestProperty("Upgrade-Insecure-Requests", "1")
            connection.setRequestProperty("Sec-Fetch-Dest", "document")
            connection.setRequestProperty("Sec-Fetch-Mode", "navigate")
            connection.setRequestProperty("Sec-Fetch-Site", "same-origin")
            connection.connectTimeout = 15000
            connection.readTimeout = 15000

            val responseCode = connection.responseCode
            if (responseCode != HttpURLConnection.HTTP_OK && responseCode != HttpURLConnection.HTTP_MOVED_TEMP) {
                return null
            }

            val reader = BufferedReader(InputStreamReader(connection.inputStream, StandardCharsets.UTF_8))
            val response = StringBuilder()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                response.append(line).append("\n")
            }
            return response.toString()
        } catch (e: Exception) {
            return null
        } finally {
            connection?.disconnect()
        }
    }

    private fun extractVqd(html: String): String? {
        val patterns = listOf(
            """vqd=['"]([^'"]+)['"]""".toRegex(),
            """vqd=([^&'"]+)""".toRegex(),
            """vqd: ['"]([^'"]+)['"]""".toRegex()
        )
        for (pattern in patterns) {
            val match = pattern.find(html)
            if (match != null) return match.groupValues[1]
        }
        return null
    }

    private fun performSearchRequest(url: String, referer: String): String? {
        var connection: HttpURLConnection? = null
        try {
            val urlObj = URL(url)
            connection = urlObj.openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", "application/json, text/javascript, */*; q=0.01")
            connection.setRequestProperty("Accept-Language", "en-US,en;q=0.5")
            connection.setRequestProperty("Referer", referer)
            connection.setRequestProperty("X-Requested-With", "XMLHttpRequest")
            connection.setRequestProperty("Sec-Fetch-Dest", "empty")
            connection.setRequestProperty("Sec-Fetch-Mode", "cors")
            connection.setRequestProperty("Sec-Fetch-Site", "same-origin")
            connection.connectTimeout = 15000
            connection.readTimeout = 15000

            val responseCode = connection.responseCode
            if (responseCode != HttpURLConnection.HTTP_OK) {
                return null
            }

            val reader = BufferedReader(InputStreamReader(connection.inputStream, StandardCharsets.UTF_8))
            val response = StringBuilder()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                response.append(line).append("\n")
            }
            return response.toString()
        } catch (e: Exception) {
            return null
        } finally {
            connection?.disconnect()
        }
    }

    fun search(queryString: String, vqdToken: String): SearchResponse {
        val encodedQuery = URLEncoder.encode(queryString, StandardCharsets.UTF_8.toString())
        val searchUrl = "https://duckduckgo.com/i.js?l=wt-wt&o=json&q=$encodedQuery&vqd=$vqdToken&f=,,,&p=1"
        val referer = "https://duckduckgo.com/?q=$encodedQuery&iax=images&iar=images"
        val response = performSearchRequest(searchUrl, referer) ?: return SearchResponse(emptyList(), null)
        return SearchResponse.fromJson(response)
    }

    fun searchCover(queryString: String): SearchResponse {
        val encodedQuery = URLEncoder.encode(queryString, StandardCharsets.UTF_8.toString())
        val initialUrl = "https://duckduckgo.com/?q=$encodedQuery&iax=images&iar=images"
        val authHtml = performRequest(initialUrl) ?: return SearchResponse(emptyList(), null)
        val vqdToken = extractVqd(authHtml) ?: return SearchResponse(emptyList(), null)
        return search(queryString, vqdToken)
    }

    fun searchByBook(bookName: String, author: String? = null): SearchResponse {
        val query = SearchQuery(bookName, author).toSearchString()
        return searchCover(query)
    }
}
