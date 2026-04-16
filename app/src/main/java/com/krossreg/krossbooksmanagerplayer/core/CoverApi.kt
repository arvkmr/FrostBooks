package com.krossreg.krossbooksmanagerplayer.core

import android.util.Log
import com.google.gson.Gson
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets


private const val TAG = "CoverApi"
private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x86) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

class CoverApi {

    internal data class SearchQuery(val bookName: String, val author: String? = null) {
        fun toSearchString(): String {
            return if (author != null && author.isNotBlank()) "$bookName by $author" else bookName.trim()
        }
    }

    data class Cover(
        val id: String,
        val url: String,
        val thumbnailUrl: String = "",
    )

    internal data class ImageSearchResult(
        val width: Int?,
        val height: Any?,
        val image: String?,
        val thumbnail: String?,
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
                try {
                    var idx = jsonString.indexOf("[")
                    if (idx < 0) return emptyList()

                    val gson = Gson()

                    // Find the JSON array boundary by tracking brace/paren depth
                    var bracketDepth = 0
                    var parenDepth = 0
                    val resultStrings = mutableListOf<String>()
                    var currentString = StringBuilder()
                    var startedArray = false

                    for (i in idx until jsonString.length) {
                        val ch = jsonString[i]

                        when (ch) {
                            '[' -> ++parenDepth
                            ']' -> --parenDepth
                            '{' -> {
                                bracketDepth++
                                if (bracketDepth == 2 && !currentString.isEmpty()) {
                                    resultStrings.add(currentString.toString())
                                    currentString.clear()
                                }
                                startedArray = true
                            }

                            '}' -> --bracketDepth
                        }

                        // Stop when we've exited the array context
                        if (parenDepth <= 3 && bracketDepth == 0) break
                        try {
                            currentString.append(ch)
                        } catch (_: Exception) {}
                    }

                    return resultStrings.mapNotNull { parseSingleImageResult(it.trim()) }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse search JSON", e)
                    // Fallback: try Gson directly on the first array found
                    return tryFallbackParse(jsonString)
                }
            }

            private fun tryFallbackParse(jsonString: String): List<ImageSearchResult> {
                return try {
                    val start = jsonString.indexOf("[")
                    if (start < 0) return emptyList()
                    var depth = 0
                    var arrayEnd = start
                    for (i in start until jsonString.length) {
                        when (jsonString[i]) {
                            '[' -> ++depth
                            ']' -> --depth
                        }
                        if (depth == 0) {
                            arrayEnd = i + 1
                            break
                        }
                    }
                    val gson = Gson()
                    val jsonArray = gson.fromJson(jsonString.substring(start, arrayEnd), java.lang.reflect.TypeVariable::class.java)
                    emptyList<ImageSearchResult>()
                } catch (e: Exception) {
                    Log.w(TAG, "Fallback parse also failed", e)
                    emptyList()
                }
            }

            private fun parseSingleImageResult(jsonString: String): ImageSearchResult? {
                if (jsonString.isBlank()) return null
                return try {
                    val widthRegex = """"width":(\d+)""".toRegex()
                    val heightRegex = """"height":([^\s,}]+)""".toRegex()
                    val imageRegex = """"image":"([^"]+)"""".toRegex()
                    val thumbnailRegex = """"thumbnail":"([^"]+)"""".toRegex()

                    val width = widthRegex.find(jsonString)?.groupValues?.get(1)?.toIntOrNull()
                    val heightStr = heightRegex.find(jsonString)?.groupValues?.get(1) ?: "0"
                    var height: Any? = 0
                    if (heightStr == "\"\"") {
                        height = ""
                    } else {
                        try {
                            height = heightStr.toInt()
                        } catch (_: Exception) {
                            // Handle non-numeric values like empty strings or special values
                        }
                    }
                    val image = imageRegex.find(jsonString)?.groupValues?.get(1)
                    val thumbnail = thumbnailRegex.find(jsonString)?.groupValues?.get(1)

                    ImageSearchResult(width, height, image, thumbnail)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse single image result", e)
                    null
                }
            }

            private fun createCoverFromResult(imageResult: ImageSearchResult, index: Int): Cover {
                val url = extractFullImageUrl(imageResult.image ?: "")
                val thumbnailUrl = extractThumbnailUrl(imageResult.thumbnail ?: "")
                Log.d(TAG, "Cover -> url=$url")
                return Cover(
                    id = "${imageResult.width ?: 0}x${heightOrDefault(imageResult.height)}_${index}_${System.currentTimeMillis()}",
                    url = url,
                    thumbnailUrl = thumbnailUrl,
                )
            }

            private fun heightOrDefault(height: Any?): Int {
                return when (height) {
                    is Int -> height
                    is String -> 0
                    else -> 0
                }
            }

            private fun extractFullImageUrl(imageUrl: String): String {
                val encodedStart = "%3A"
                if (imageUrl.contains(encodedStart)) {
                    return imageUrl.substringBefore(encodedStart) + ":"
                }
                val colonIndex = imageUrl.lastIndexOf(":")
                if (colonIndex > 5 && imageUrl.contains("/s")) {
                    var safeEnd = imageUrl.indexOf("/")
                    if (safeEnd < 0 || safeEnd == imageUrl.length - 1) {
                        safeEnd = imageUrl.indexOf(",")
                    }
                    return "${imageUrl.substring(0, maxOf(colonIndex + 3, colonIndex + 4))}${imageUrl.substring(safeEnd)}"
                }
                return imageUrl
            }

            private fun extractThumbnailUrl(thumbnail: String): String {
                val thumbPrefixes = listOf("/iepg/", "/tban")
                for (prefix in thumbPrefixes) {
                    if (!thumbnail.contains(prefix)) continue
                    val idx = thumbnail.indexOf(prefix, 50)
                    return "${prefix}${thumbnail.substring(idx + prefix.length).substringBefore("&")}"
                }
                return thumbnail
            }
        }
    }

    private fun performRequest(url: String): String? {
        var connection: HttpURLConnection? = null
        try {
            val urlObj = URL(url)
            connection = urlObj.openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.connectTimeout = 15000
            connection.readTimeout = 15000

            val responseCode = connection.responseCode
            if (responseCode != HttpURLConnection.HTTP_OK && responseCode != HttpURLConnection.HTTP_MOVED_TEMP) {
                Log.w(TAG, "HTTP error: $responseCode for $url")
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
            Log.e(TAG, "Request failed for $url", e)
            return null
        } finally {
            connection?.disconnect()
        }
    }

    private fun extractVqd(html: String): String? {
        val pattern = """vqd=([\d-]+)&""".toRegex()
        return pattern.find(html)?.groupValues?.get(1)
    }

    fun search(queryString: String, vqdToken: String): SearchResponse {
        val encodedQuery = URLEncoder.encode(queryString, StandardCharsets.UTF_8.toString())
        val searchUrl = "https://duckduckgo.com/i.js?q=$encodedQuery&vqd=$vqdToken"

        Log.d(TAG, "Searching covers for: $queryString (vqd=$vqdToken)")

        val response = performRequest(searchUrl) ?: return SearchResponse(emptyList(), null)

        return SearchResponse.fromJson(response)
    }

    fun searchCover(queryString: String): SearchResponse {
        val encodedQuery = URLEncoder.encode(queryString, StandardCharsets.UTF_8.toString())
        val authHtml = performRequest("https://duckduckgo.com/?q=$encodedQuery") ?: run {
            Log.w(TAG, "Failed to get vqd token for query: $queryString")
            return SearchResponse(emptyList(), null)
        }

        val vqdToken = extractVqd(authHtml)
        if (vqdToken.isNullOrEmpty()) {
            Log.w(TAG, "Could not extract vqd token from DuckDuckGo response")
            return SearchResponse(emptyList(), null)
        }

        Log.d(TAG, "Got vqd token: $vqdToken for query: $queryString")
        return search(queryString, vqdToken)
    }

    fun searchByBook(bookName: String, author: String? = null): SearchResponse {
        val query = SearchQuery(bookName, author).toSearchString()
        return searchCover(query)
    }
}
