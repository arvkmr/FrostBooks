package com.krossreg.frostbooksplayer.audiobookshelf.auth

import android.net.Uri
import android.util.Base64
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.krossreg.frostbooksplayer.audiobookshelf.api.*
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsLibraryEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsProfileEntity
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.AudioBookFileEntity
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin
import com.krossreg.frostbooksplayer.core.db.RemoteDownloadState
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class AbsConnectionRequest(
    val baseUrl: String,
    val username: String,
    val password: String,
    val allowCleartext: Boolean = false,
    val customHeaders: Map<String, String> = emptyMap(),
)

data class AbsOpenIdRequest(
    @SerializedName("profileId") val profileId: String,
    @SerializedName("baseUrl") val baseUrl: String,
    @SerializedName("allowCleartext") val allowCleartext: Boolean,
    @SerializedName("verifier") val verifier: String,
    @SerializedName("state") val state: String,
    @SerializedName("authorizationUrl") val authorizationUrl: String,
    @SerializedName("serverVersion") val serverVersion: String,
    @SerializedName("customHeaders") val customHeaders: Map<String, String>,
)

interface AudiobookshelfConnectionRepository {
    suspend fun connectWithPassword(request: AbsConnectionRequest): AbsProfileEntity
    suspend fun beginOpenId(baseUrl: String, customHeaders: Map<String, String> = emptyMap()): AbsOpenIdRequest
    suspend fun completeOpenId(request: AbsOpenIdRequest, callback: Uri): AbsProfileEntity
    suspend fun completePendingOpenId(callback: Uri): AbsProfileEntity
    suspend fun activeProfile(): AbsProfileEntity?
    suspend fun authorizedConfig(): AbsServerConfig
    suspend fun <T> authorized(block: suspend (AbsServerConfig) -> T): T
    suspend fun disconnect()
}

class DefaultAudiobookshelfConnectionRepository(
    private val database: AudioDatabase,
    private val dao: AudiobookshelfDao,
    private val api: AudiobookshelfApi,
    private val credentials: AudiobookshelfCredentialStore,
    private val gson: Gson,
) : AudiobookshelfConnectionRepository {
    private val refreshMutex = Mutex()

    override suspend fun connectWithPassword(request: AbsConnectionRequest): AbsProfileEntity {
        val baseUrl = normalizeAndValidateUrl(request.baseUrl, request.allowCleartext)
        val profileId = profileIdFor(baseUrl)
        val anonymous = AbsServerConfig(profileId, baseUrl, customHeaders = request.customHeaders)
        val status = api.status(anonymous)
        requireSupported(status)
        val response = try {
            api.login(anonymous, request.username, request.password)
        } catch (error: AudiobookshelfHttpException) {
            // The login endpoint answers bad credentials with 400/401; surface that as a
            // readable message instead of a generic HTTP status.
            if (error.statusCode == 400 || error.statusCode == 401) {
                throw IllegalArgumentException("Invalid username or password", error)
            }
            throw error
        }
        val user = response.user ?: throw IllegalArgumentException(response.error ?: "Audiobookshelf login failed")
        val accessToken = user.accessToken ?: user.token ?: throw IllegalArgumentException("Audiobookshelf did not return an access token")
        val authenticated = anonymous.copy(accessToken = accessToken)
        val authorized = runCatching { api.authorize(authenticated) }.getOrElse {
            // The previously working credentials for this profile are still the only
            // valid ones (the new token was never stored); clearing them here would
            // lock a re-connecting user out of a working connection.
            throw IllegalArgumentException("Audiobookshelf authorization failed", it)
        }
        require(authorized.user != null && authorized.error.isNullOrBlank()) {
            authorized.error ?: "Audiobookshelf authorization failed"
        }
        // abs_profiles has a UNIQUE index on `active`, so a second server cannot be
        // connected while another one is. Disconnect the previous profile first —
        // doing it only at upsert time surfaced a raw SQLite error to the user.
        replaceActiveProfile(profileId)
        credentials.saveCredentials(profileId, accessToken, user.refreshToken)
        credentials.saveCustomHeaders(profileId, request.customHeaders)
        val profile = AbsProfileEntity(
            id = profileId,
            baseUrl = baseUrl,
            displayName = request.username.ifBlank { URI(baseUrl).host },
            serverVersion = status.serverVersionOrEmpty(),
            authMode = "PASSWORD",
            allowCleartext = request.allowCleartext,
            customHeaderNamesJson = gson.toJson(request.customHeaders.keys.sorted()),
        )
        dao.upsertProfile(profile)
        return profile
    }

    override suspend fun beginOpenId(baseUrl: String, customHeaders: Map<String, String>): AbsOpenIdRequest {
        val normalized = normalizeAndValidateUrl(baseUrl, allowCleartext = false)
        val profileId = profileIdFor(normalized)
        val config = AbsServerConfig(profileId, normalized, customHeaders = customHeaders)
        val status = api.status(config)
        requireSupported(status)
        require(status.authMethods.isNullOrEmpty() || status.authMethods.any { it.equals("openid", true) }) {
            "This Audiobookshelf server does not advertise OpenID Connect"
        }
        val verifier = randomUrlSafe(64)
        val challenge = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        val redirect = api.openIdStart(config, challenge, OAUTH_REDIRECT)
        val redirectUri = URI(redirect)
        require(redirectUri.scheme.equals("https", true)) { "The OpenID provider must use HTTPS" }
        val state = Uri.parse(redirect).getQueryParameter("state")
            ?: throw IllegalArgumentException("The OpenID provider did not return state")
        return AbsOpenIdRequest(
            profileId = profileId,
            baseUrl = normalized,
            allowCleartext = false,
            verifier = verifier,
            state = state,
            authorizationUrl = redirect,
            serverVersion = status.serverVersionOrEmpty(),
            customHeaders = customHeaders,
        ).also { credentials.savePendingOpenId(gson.toJson(it)) }
    }

    override suspend fun completeOpenId(request: AbsOpenIdRequest, callback: Uri): AbsProfileEntity {
        require(callback.scheme == "frostbooks" && callback.host == "audiobookshelf" && callback.path == "/oauth") {
            "Unexpected OpenID callback"
        }
        callback.getQueryParameter("error")?.let { throw IllegalArgumentException("OpenID failed: $it") }
        val state = callback.getQueryParameter("state")
        require(state == request.state) { "OpenID state validation failed" }
        val code = callback.getQueryParameter("code") ?: throw IllegalArgumentException("OpenID callback did not contain a code")
        val config = AbsServerConfig(request.profileId, request.baseUrl, customHeaders = request.customHeaders)
        val response = api.openIdCallback(config, state, code, request.verifier)
        val user = response.user ?: throw IllegalArgumentException(response.error ?: "OpenID token exchange failed")
        val accessToken = user.accessToken ?: user.token ?: throw IllegalArgumentException("Audiobookshelf did not return an access token")
        val authorized = runCatching { api.authorize(config.copy(accessToken = accessToken)) }.getOrElse {
            // Keep the profile's existing working credentials: the freshly exchanged
            // token was never stored, and clearing here would orphan a connection
            // that was valid before the re-auth attempt.
            credentials.clearPendingOpenId()
            throw IllegalArgumentException("Audiobookshelf authorization failed", it)
        }
        require(authorized.user != null && authorized.error.isNullOrBlank()) {
            authorized.error ?: "Audiobookshelf authorization failed"
        }
        replaceActiveProfile(request.profileId)
        credentials.saveCredentials(request.profileId, accessToken, user.refreshToken)
        credentials.saveCustomHeaders(request.profileId, request.customHeaders)
        val profile = AbsProfileEntity(
            id = request.profileId,
            baseUrl = request.baseUrl,
            displayName = user.username.orEmpty().ifBlank { URI(request.baseUrl).host },
            serverVersion = request.serverVersion,
            authMode = "OPENID",
            customHeaderNamesJson = gson.toJson(request.customHeaders.keys.sorted()),
        )
        dao.upsertProfile(profile)
        credentials.clearPendingOpenId()
        return profile
    }

    /**
     * Frees the single `active` slot before a different profile is connected. Re-auth to
     * the same server (same profileId) keeps its downloaded books and mirrored data.
     */
    private suspend fun replaceActiveProfile(profileId: String) {
        val current = dao.activeProfile() ?: return
        if (current.id != profileId) disconnect()
    }

    override suspend fun completePendingOpenId(callback: Uri): AbsProfileEntity {
        val json = credentials.pendingOpenId() ?: throw IllegalStateException("No OpenID sign-in is pending")
        val pending = gson.fromJson(json, AbsOpenIdRequest::class.java)
        return completeOpenId(pending, callback)
    }

    override suspend fun activeProfile(): AbsProfileEntity? = dao.activeProfile()

    override suspend fun authorizedConfig(): AbsServerConfig {
        val profile = dao.activeProfile() ?: throw IllegalStateException("Audiobookshelf is not connected")
        val stored = credentials.credentials(profile.id) ?: throw IllegalStateException("Audiobookshelf credentials are unavailable")
        return AbsServerConfig(profile.id, profile.baseUrl, stored.accessToken, credentials.customHeaders(profile.id))
    }

    override suspend fun <T> authorized(block: suspend (AbsServerConfig) -> T): T {
        val initial = authorizedConfig()
        return try {
            block(initial)
        } catch (error: AudiobookshelfHttpException) {
            if (error.statusCode != 401) throw error
            val refreshed = refreshMutex.withLock {
                val current = authorizedConfig()
                if (current.accessToken != initial.accessToken) current else refresh(current)
            }
            block(refreshed)
        }
    }

    private suspend fun refresh(config: AbsServerConfig): AbsServerConfig {
        val stored = credentials.credentials(config.profileId)
            ?: throw IllegalStateException("Audiobookshelf credentials are unavailable")
        val refreshToken = stored.refreshToken ?: throw IllegalStateException("Audiobookshelf sign-in has expired")
        val response = api.refresh(config, refreshToken)
        val user = response.user ?: throw IllegalStateException("Audiobookshelf token refresh failed")
        val accessToken = user.accessToken ?: user.token ?: throw IllegalStateException("Audiobookshelf token refresh returned no access token")
        credentials.saveCredentials(config.profileId, accessToken, user.refreshToken ?: refreshToken)
        return config.copy(accessToken = accessToken)
    }

    override suspend fun disconnect() {
        val profile = dao.activeProfile() ?: return
        database.withTransaction {
            database.getAudioBookDao().getRemoteBookIds(profile.id).forEach { audioBookId ->
                val remote = database.getAudioBookDao().getAudioBookSync(audioBookId)
                    ?: return@forEach
                if (remote.book.availability == MediaAvailability.ON_DEVICE) {
                    val itemId = remote.book.remoteItemId.orEmpty()
                    val tracks = dao.tracks(profile.id, itemId)
                    val global = dao.progress(profile.id, itemId)?.currentTimeSeconds ?: 0.0
                    remote.book.origin = MediaOrigin.LOCAL
                    remote.book.downloadState = RemoteDownloadState.NONE
                    remote.book.currentIndex = tracks.indexOfLast { global >= it.startOffsetSeconds }.coerceAtLeast(0)
                    val localFiles = tracks.mapNotNull { track ->
                        track.localDocumentUri?.let { uri ->
                            AudioBookFileEntity(
                                audioBookId = remote.book.audioBookId,
                                index = track.trackIndex,
                                path = uri,
                                name = track.filename,
                                durationInSecs = track.durationSeconds.toFloat(),
                                elapsedSeconds = (global - track.startOffsetSeconds)
                                    .coerceIn(0.0, track.durationSeconds).toFloat(),
                                size = track.size,
                            )
                        }
                    }
                    if (localFiles.size == tracks.size && localFiles.isNotEmpty()) {
                        database.getAudioBookDao().replaceBookMetadataAndFiles(remote.book, localFiles)
                    } else {
                        remote.book.availability = MediaAvailability.UNAVAILABLE
                        database.getAudioBookDao().update(remote.book)
                    }
                } else {
                    database.getAudioBookDao().deleteBookAndFiles(remote.book)
                }
            }
            // Ebooks: downloaded copies detach into local ebooks, cloud-only rows go away.
            // (deleteRemoteOnlyEbooks must run after the detach or it would also remove
            // the rows that were just converted.)
            database.getEbookDao().detachDownloadedRemoteEbooks()
            database.getEbookDao().deleteRemoteOnlyEbooks()
            dao.deleteLinksWithoutCompletedDownloads(profile.id)
            dao.deleteTracksWithoutCompletedDownloads(profile.id)
            dao.deleteChaptersWithoutCompletedDownloads(profile.id)
            dao.deleteGroupingItems(profile.id)
            dao.deleteGroupings(profile.id)
            dao.deleteProgress(profile.id)
            dao.deleteBookmarks(profile.id)
            dao.deleteMutations(profile.id)
            dao.deleteSessions(profile.id)
            dao.deleteIncompleteDownloadParts(profile.id)
            dao.deleteItemsWithoutCompletedDownloads(profile.id)
            dao.deleteLibraries(profile.id)
            val collectionDao = database.getCollectionDao()
            val mirroredCollections = collectionDao.getAllCollectionsSync()
                .filter { it.path.startsWith("audiobookshelf-group://${profile.id}/") }
            val mirroredIds = mirroredCollections.map { it.id }
            if (mirroredIds.isNotEmpty()) {
                database.getAudioBookDao().spillBooksFromCollections(mirroredIds)
                database.getEbookDao().spillEbooksFromCollections(mirroredIds)
                for (collection in mirroredCollections) collectionDao.delete(collection)
            }
            dao.deleteProfile(profile.id)
        }
        credentials.clear(profile.id)
        credentials.clearPendingOpenId()
    }

    private fun normalizeAndValidateUrl(raw: String, allowCleartext: Boolean): String {
        val entered = raw.trim().trimEnd('/')
        val value = if (SCHEME_PATTERN.containsMatchIn(entered)) {
            entered
        } else {
            "${if (allowCleartext) "http" else "https"}://$entered"
        }
        val uri = runCatching { URI(value) }.getOrNull() ?: throw IllegalArgumentException("Enter a valid server URL")
        require(uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null) { "Enter a valid server URL" }
        require(uri.scheme.equals("https", true) || (uri.scheme.equals("http", true) && allowCleartext)) {
            "HTTPS is required. HTTP can only be enabled explicitly for a trusted local server."
        }
        return value
    }

    private fun requireSupported(status: AbsStatusDto) {
        require(status.isInit != null && status.language != null) {
            "The server did not identify itself as Audiobookshelf"
        }
        require(status.isInit) { "The Audiobookshelf server is not initialized" }
        require(compareVersions(status.serverVersionOrEmpty(), MINIMUM_VERSION) >= 0) {
            "Audiobookshelf $MINIMUM_VERSION or newer is required (server is ${status.serverVersionOrEmpty().ifBlank { "unknown" }})"
        }
    }

    private fun compareVersions(left: String, right: String): Int {
        val a = left.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val b = right.split('.').map { it.toIntOrNull() ?: 0 }
        for (index in 0 until maxOf(a.size, b.size)) {
            val result = (a.getOrNull(index) ?: 0).compareTo(b.getOrNull(index) ?: 0)
            if (result != 0) return result
        }
        return 0
    }

    private fun randomUrlSafe(size: Int): String {
        val bytes = ByteArray(size)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun profileIdFor(baseUrl: String): String = UUID.nameUUIDFromBytes(
        "audiobookshelf:$baseUrl".toByteArray(Charsets.UTF_8),
    ).toString()

    companion object {
        const val MINIMUM_VERSION = "2.26.0"
        const val OAUTH_REDIRECT = "frostbooks://audiobookshelf/oauth"
        private val SCHEME_PATTERN = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")
    }
}
