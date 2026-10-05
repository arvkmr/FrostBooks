package com.krossreg.frostbooksplayer.audiobookshelf.api

import com.google.gson.Gson
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.Buffer
import okio.source
import java.io.IOException
import java.io.Closeable
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

interface AudiobookshelfApi {
    suspend fun status(config: AbsServerConfig): AbsStatusDto
    suspend fun login(config: AbsServerConfig, username: String, password: String): AbsAuthResponseDto
    suspend fun authorize(config: AbsServerConfig): AbsAuthResponseDto
    suspend fun refresh(config: AbsServerConfig, refreshToken: String): AbsAuthResponseDto
    suspend fun openIdStart(config: AbsServerConfig, challenge: String, redirectUri: String): String
    suspend fun openIdCallback(config: AbsServerConfig, state: String, code: String, verifier: String): AbsAuthResponseDto
    suspend fun libraries(config: AbsServerConfig): AbsLibrariesResponseDto
    suspend fun libraryItems(config: AbsServerConfig, libraryId: String, page: Int, limit: Int): AbsLibraryItemsResponseDto
    suspend fun expandedItem(config: AbsServerConfig, itemId: String, includeProgress: Boolean = true): AbsLibraryItemDto
    suspend fun librarySeries(config: AbsServerConfig, libraryId: String): AbsGroupingPageDto
    suspend fun libraryCollections(config: AbsServerConfig, libraryId: String): AbsGroupingPageDto
    suspend fun startPlayback(config: AbsServerConfig, itemId: String, request: AbsPlayRequestDto): AbsPlaybackSessionDto
    suspend fun syncSession(config: AbsServerConfig, sessionId: String, sync: AbsSessionSyncDto)
    suspend fun syncLocalSession(config: AbsServerConfig, session: AbsLocalSessionDto)
    suspend fun closeSession(config: AbsServerConfig, sessionId: String)
    suspend fun progress(config: AbsServerConfig, itemId: String): AbsProgressDto?
    suspend fun updateProgress(config: AbsServerConfig, itemId: String, update: AbsProgressUpdateDto)
    suspend fun createBookmark(config: AbsServerConfig, itemId: String, bookmark: AbsBookmarkMutationDto)
    suspend fun updateBookmark(config: AbsServerConfig, itemId: String, bookmark: AbsBookmarkMutationDto)
    suspend fun deleteBookmark(config: AbsServerConfig, itemId: String, timeSeconds: Double)
    suspend fun upload(config: AbsServerConfig, upload: AbsUploadRequest)
    suspend fun bytes(config: AbsServerConfig, path: String, rangeStart: Long? = null): AbsBytesResponse
    suspend fun stream(config: AbsServerConfig, path: String, rangeStart: Long? = null): AbsStreamResponse

    /** Absolute URL for a relative API path, preserving reverse-proxy path prefixes. */
    fun url(config: AbsServerConfig, relative: String): HttpUrl
}

data class AbsBytesResponse(
    val bytes: ByteArray,
    val contentLength: Long?,
    val contentRange: String?,
    val statusCode: Int,
)

class AbsStreamResponse internal constructor(private val response: Response) : Closeable {
    val input: InputStream = response.body?.byteStream() ?: throw IOException("Audiobookshelf returned an empty download")
    val contentLength: Long? = response.body?.contentLength()?.takeIf { it >= 0L }
    val contentRange: String? = response.header("Content-Range")
    val statusCode: Int = response.code
    override fun close() = response.close()
}

class OkHttpAudiobookshelfApi(
    private val client: OkHttpClient,
    private val gson: Gson,
) : AudiobookshelfApi {
    override suspend fun status(config: AbsServerConfig): AbsStatusDto = get(config, "status")

    override suspend fun login(config: AbsServerConfig, username: String, password: String): AbsAuthResponseDto =
        post(config, "login", mapOf("username" to username, "password" to password), mapOf("x-return-tokens" to "true"))

    override suspend fun authorize(config: AbsServerConfig): AbsAuthResponseDto = post(config, "api/authorize", emptyMap<String, String>())

    override suspend fun refresh(config: AbsServerConfig, refreshToken: String): AbsAuthResponseDto =
        post(config.copy(accessToken = null), "auth/refresh", emptyMap<String, String>(), mapOf("x-refresh-token" to refreshToken))

    override suspend fun openIdStart(config: AbsServerConfig, challenge: String, redirectUri: String): String {
        val url = url(config, "auth/openid").newBuilder()
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("redirect_uri", redirectUri)
            // Audiobookshelf's OpenID bridge recognizes the official native-client id. The
            // callback URI still belongs to FrostBooks and is validated before token exchange.
            .addQueryParameter("client_id", "Audiobookshelf-App")
            .addQueryParameter("response_type", "code")
            .build()
        val response = execute(config, Request.Builder().url(url).get(), allowRedirectResponse = true)
        return withContext(Dispatchers.IO) {
            response.use {
                if (it.code !in 300..399) throw AudiobookshelfHttpException(it.code, "OpenID discovery returned ${it.code}")
                it.header("Location") ?: throw IOException("OpenID response did not include a redirect")
            }
        }
    }

    override suspend fun openIdCallback(
        config: AbsServerConfig,
        state: String,
        code: String,
        verifier: String,
    ): AbsAuthResponseDto {
        val url = url(config, "auth/openid/callback").newBuilder()
            .addQueryParameter("state", state)
            .addQueryParameter("code", code)
            .addQueryParameter("code_verifier", verifier)
            .build()
        return getUrl(config, url)
    }

    override suspend fun libraries(config: AbsServerConfig): AbsLibrariesResponseDto = get(config, "api/libraries?include=stats")

    override suspend fun libraryItems(config: AbsServerConfig, libraryId: String, page: Int, limit: Int): AbsLibraryItemsResponseDto =
        get(config, "api/libraries/$libraryId/items?limit=$limit&page=$page&minified=1&include=progress")

    override suspend fun expandedItem(config: AbsServerConfig, itemId: String, includeProgress: Boolean): AbsLibraryItemDto =
        get(config, "api/items/$itemId?expanded=1${if (includeProgress) "&include=progress" else ""}")

    override suspend fun librarySeries(config: AbsServerConfig, libraryId: String): AbsGroupingPageDto =
        get(config, "api/libraries/$libraryId/series?minified=1&sort=name&limit=10000")

    override suspend fun libraryCollections(config: AbsServerConfig, libraryId: String): AbsGroupingPageDto =
        get(config, "api/libraries/$libraryId/collections?minified=1&sort=name&limit=1000")

    override suspend fun startPlayback(config: AbsServerConfig, itemId: String, request: AbsPlayRequestDto): AbsPlaybackSessionDto =
        post(config, "api/items/$itemId/play", request)

    override suspend fun syncSession(config: AbsServerConfig, sessionId: String, sync: AbsSessionSyncDto) {
        post<Unit>(config, "api/session/$sessionId/sync", sync)
    }

    override suspend fun syncLocalSession(config: AbsServerConfig, session: AbsLocalSessionDto) {
        post<Unit>(config, "api/session/local", session)
    }

    override suspend fun closeSession(config: AbsServerConfig, sessionId: String) {
        post<Unit>(config, "api/session/$sessionId/close", emptyMap<String, String>())
    }

    override suspend fun progress(config: AbsServerConfig, itemId: String): AbsProgressDto? =
        try { get(config, "api/me/progress/$itemId") } catch (error: AudiobookshelfHttpException) {
            if (error.statusCode == 404) null else throw error
        }

    override suspend fun updateProgress(config: AbsServerConfig, itemId: String, update: AbsProgressUpdateDto) {
        patch<Unit>(config, "api/me/progress/$itemId", update)
    }

    override suspend fun createBookmark(config: AbsServerConfig, itemId: String, bookmark: AbsBookmarkMutationDto) {
        post<Unit>(config, "api/me/item/$itemId/bookmark", bookmark)
    }

    override suspend fun updateBookmark(config: AbsServerConfig, itemId: String, bookmark: AbsBookmarkMutationDto) {
        patch<Unit>(config, "api/me/item/$itemId/bookmark", bookmark)
    }

    override suspend fun deleteBookmark(config: AbsServerConfig, itemId: String, timeSeconds: Double) {
        val time = if (timeSeconds % 1.0 == 0.0) timeSeconds.toLong().toString() else timeSeconds.toString()
        request<Unit>(config, Request.Builder().url(url(config, "api/me/item/$itemId/bookmark/$time")).delete())
    }

    override suspend fun upload(config: AbsServerConfig, upload: AbsUploadRequest) {
        val totalBytes = upload.files
            .map { it.contentLength }
            .takeIf { lengths -> lengths.all { it != null && it >= 0L } }
            ?.sumOf { it!! }
            ?: -1L
        val uploadedBytes = AtomicLong(0L)
        upload.onProgress?.invoke(0L, totalBytes)
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("title", upload.title)
            .addFormDataPart("author", upload.author)
            .addFormDataPart("series", upload.series)
            .addFormDataPart("library", upload.libraryId)
            .addFormDataPart("folder", upload.folderId)
        upload.files.forEachIndexed { index, file ->
            multipart.addFormDataPart(
                index.toString(),
                file.filename,
                StreamingRequestBody(file) { byteCount ->
                    upload.onProgress?.invoke(uploadedBytes.addAndGet(byteCount), totalBytes)
                },
            )
        }
        request<Unit>(config, Request.Builder().url(url(config, "api/upload")).post(multipart.build()))
    }

    override suspend fun bytes(config: AbsServerConfig, path: String, rangeStart: Long?): AbsBytesResponse {
        return withContext(Dispatchers.IO) {
            stream(config, path, rangeStart).use {
                AbsBytesResponse(
                    bytes = it.input.readBytes(),
                    contentLength = it.contentLength,
                    contentRange = it.contentRange,
                    statusCode = it.statusCode,
                )
            }
        }
    }

    override suspend fun stream(config: AbsServerConfig, path: String, rangeStart: Long?): AbsStreamResponse {
        val builder = Request.Builder().url(url(config, path)).get()
        if (rangeStart != null && rangeStart > 0L) builder.header("Range", "bytes=$rangeStart-")
        val response = execute(config, builder)
        if (!response.isSuccessful) {
            val error = httpError(response)
            response.close()
            throw error
        }
        return AbsStreamResponse(response)
    }

    private suspend inline fun <reified T> get(config: AbsServerConfig, path: String): T =
        request(config, Request.Builder().url(url(config, path)).get())

    private suspend inline fun <reified T> getUrl(config: AbsServerConfig, url: HttpUrl): T =
        request(config, Request.Builder().url(url).get())

    private suspend inline fun <reified T> post(
        config: AbsServerConfig,
        path: String,
        payload: Any,
        extraHeaders: Map<String, String> = emptyMap(),
    ): T {
        val body = gson.toJson(payload).toRequestBody(JSON)
        val builder = Request.Builder().url(url(config, path)).post(body)
        extraHeaders.forEach(builder::header)
        return request(config, builder)
    }

    private suspend inline fun <reified T> patch(config: AbsServerConfig, path: String, payload: Any): T =
        request(config, Request.Builder().url(url(config, path)).patch(gson.toJson(payload).toRequestBody(JSON)))

    private suspend inline fun <reified T> request(config: AbsServerConfig, builder: Request.Builder): T {
        val response = execute(config, builder)
        return withContext(Dispatchers.IO) {
            response.use {
                if (!it.isSuccessful) throw httpError(it)
                if (T::class == Unit::class) {
                    Unit as T
                } else {
                    val body = it.body?.string().orEmpty()
                    if (body.isBlank()) throw IOException("Audiobookshelf returned an empty response")
                    gson.fromJson(body, T::class.java)
                }
            }
        }
    }

    private suspend fun execute(
        config: AbsServerConfig,
        builder: Request.Builder,
        allowRedirectResponse: Boolean = false,
    ): Response {
        val expectedOrigin = origin(url(config, ""))
        val requestUrl = builder.build().url
        if (origin(requestUrl) != expectedOrigin) throw IOException("Refusing request outside the configured Audiobookshelf origin")
        config.customHeaders
            .filterKeys { it.lowercase() !in RESERVED_HEADERS }
            .forEach(builder::header)
        config.accessToken?.takeIf(String::isNotBlank)?.let { builder.header("Authorization", "Bearer $it") }
        val response = client.newCall(builder.build()).await()
        if (!allowRedirectResponse && response.code in 300..399) {
            val location = response.header("Location")
            response.close()
            val redirect = location?.let { requestUrl.resolve(it) }
                ?: throw IOException("Audiobookshelf returned a redirect without a location")
            if (origin(redirect) != expectedOrigin) throw IOException("Refusing cross-origin Audiobookshelf redirect")
            throw IOException("Unexpected Audiobookshelf redirect")
        }
        return response
    }

    override fun url(config: AbsServerConfig, relative: String): HttpUrl {
        val base = config.baseUrl.trimEnd('/').toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid Audiobookshelf server URL")
        val path = relative.substringBefore('?').trimStart('/')
        val query = relative.substringAfter('?', "")
        val builder = base.newBuilder().query(null).fragment(null)
        if (path.isNotEmpty()) builder.addPathSegments(path)
        if (query.isNotEmpty()) {
            query.split('&').filter(String::isNotBlank).forEach { part ->
                val name = part.substringBefore('=')
                val value = part.substringAfter('=', "")
                builder.addEncodedQueryParameter(name, value)
            }
        }
        return builder.build()
    }

    private fun origin(url: HttpUrl): String = "${url.scheme}://${url.host}:${url.port}"

    private fun httpError(response: Response): AudiobookshelfHttpException {
        val safeMessage = when (response.code) {
            401 -> "Audiobookshelf authentication expired"
            403 -> "Audiobookshelf denied this request"
            404 -> "Audiobookshelf resource was not found"
            else -> "Audiobookshelf request failed (${response.code})"
        }
        return AudiobookshelfHttpException(response.code, safeMessage)
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response)
            }
        })
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val RESERVED_HEADERS = setOf("authorization", "x-refresh-token", "x-return-tokens", "host", "cookie")
    }
}

data class AbsUploadRequest(
    val title: String,
    val author: String = "",
    val series: String = "",
    val libraryId: String,
    val folderId: String,
    val files: List<AbsUploadFile>,
    val onProgress: ((uploadedBytes: Long, totalBytes: Long) -> Unit)? = null,
)

class AbsUploadFile(
    val filename: String,
    val contentType: String?,
    val contentLength: Long?,
    val openStream: () -> InputStream,
)

private class StreamingRequestBody(
    private val file: AbsUploadFile,
    private val onBytesWritten: (Long) -> Unit,
) : RequestBody() {
    override fun contentType() = file.contentType?.toMediaTypeOrNull()

    override fun contentLength(): Long = file.contentLength?.takeIf { it >= 0L } ?: -1L

    override fun writeTo(sink: BufferedSink) {
        file.openStream().use { input ->
            input.source().use { source ->
                val buffer = Buffer()
                while (true) {
                    val read = source.read(buffer, UPLOAD_BUFFER_SIZE)
                    if (read == -1L) break
                    sink.write(buffer, read)
                    onBytesWritten(read)
                }
            }
        }
    }

    private companion object {
        const val UPLOAD_BUFFER_SIZE = 64L * 1024L
    }
}
