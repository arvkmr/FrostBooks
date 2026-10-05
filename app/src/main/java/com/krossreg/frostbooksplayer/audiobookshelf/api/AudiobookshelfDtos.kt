package com.krossreg.frostbooksplayer.audiobookshelf.api

import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName

// Every field that crosses the wire (or is persisted as JSON, e.g. the pending
// OpenID request) carries an explicit @SerializedName. Release builds minify with
// R8; without these annotations Gson would parse obfuscated keys into nothing and
// send obfuscated keys the server rejects.
//
// Gson also bypasses constructors, so non-null fields can still hold null when a
// server response omits a key. Wire-facing fields are therefore nullable or
// defaulted with values that tolerate a null read.

data class AbsServerConfig(
    val profileId: String,
    val baseUrl: String,
    val accessToken: String? = null,
    val customHeaders: Map<String, String> = emptyMap(),
)

data class AbsStatusDto(
    @SerializedName("isInit") val isInit: Boolean? = null,
    @SerializedName("language") val language: String? = null,
    @SerializedName("serverVersion") val serverVersion: String? = null,
    @SerializedName("authMethods") val authMethods: List<String>? = null,
    @SerializedName("authFormData") val authFormData: JsonObject? = null,
) {
    fun serverVersionOrEmpty(): String = serverVersion.orEmpty()
}

data class AbsUserDto(
    @SerializedName("id") val id: String? = null,
    @SerializedName("username") val username: String? = null,
    @SerializedName("token") val token: String? = null,
    @SerializedName("accessToken") val accessToken: String? = null,
    @SerializedName("refreshToken") val refreshToken: String? = null,
    @SerializedName("bookmarks") val bookmarks: List<AbsBookmarkDto>? = null,
)

data class AbsAuthResponseDto(
    @SerializedName("user") val user: AbsUserDto? = null,
    @SerializedName("error") val error: String? = null,
)

data class AbsLibraryDto(
    @SerializedName("id") val id: String,
    @SerializedName("name") val name: String,
    @SerializedName("mediaType") val mediaType: String,
    @SerializedName("displayOrder") val displayOrder: Int = 0,
    @SerializedName("folders") val folders: List<AbsLibraryFolderDto>? = null,
)

data class AbsLibraryFolderDto(
    @SerializedName("id") val id: String,
    @SerializedName("fullPath") val fullPath: String? = null,
    @SerializedName("path") val path: String? = null,
) {
    val displayName: String
        get() = (fullPath ?: path).orEmpty()
            .trimEnd('/', '\\')
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .ifBlank { "Library folder" }
}

data class AbsLibrariesResponseDto(
    @SerializedName("libraries") val libraries: List<AbsLibraryDto>? = null,
)

data class AbsLibraryItemsResponseDto(
    @SerializedName("results") val results: List<AbsLibraryItemDto>? = null,
    @SerializedName("total") val total: Int = 0,
    @SerializedName("limit") val limit: Int = 0,
    @SerializedName("page") val page: Int = 0,
)

data class AbsLibraryItemDto(
    @SerializedName("id") val id: String,
    @SerializedName("libraryId") val libraryId: String,
    @SerializedName("mediaType") val mediaType: String? = null,
    @SerializedName("media") val media: AbsMediaDto? = null,
    @SerializedName("progress") val progress: AbsProgressDto? = null,
    @SerializedName("addedAt") val addedAt: Long = 0L,
    @SerializedName("updatedAt") val updatedAt: Long = 0L,
)

data class AbsMediaDto(
    @SerializedName("metadata") val metadata: AbsMetadataDto? = null,
    @SerializedName("duration") val duration: Double = 0.0,
    @SerializedName("tracks") val tracks: List<AbsTrackDto>? = null,
    @SerializedName("audioFiles") val audioFiles: List<AbsAudioFileDto>? = null,
    @SerializedName("chapters") val chapters: List<AbsChapterDto>? = null,
    @SerializedName("ebookFile") val ebookFile: AbsFileDto? = null,
    @SerializedName("numTracks") val numTracks: Int = 0,
    @SerializedName("numAudioFiles") val numAudioFiles: Int = 0,
)

data class AbsMetadataDto(
    @SerializedName("title") val title: String? = null,
    @SerializedName("subtitle") val subtitle: String? = null,
    @SerializedName("authorName") val authorName: String? = null,
    @SerializedName("narratorName") val narratorName: String? = null,
    @SerializedName("authors") val authors: List<AbsNamedDto>? = null,
    @SerializedName("narrators") val narrators: List<String>? = null,
    @SerializedName("description") val description: String? = null,
    @SerializedName("publishedYear") val publishedYear: String? = null,
    @SerializedName("genres") val genres: List<String>? = null,
    @SerializedName("series") val series: List<AbsSeriesSequenceDto>? = null,
    // The only edition identifiers the server attaches to book metadata; audio-file
    // payloads expose no ISRC. Reading sync resolves exact editions from these.
    @SerializedName("isbn") val isbn: String? = null,
    @SerializedName("asin") val asin: String? = null,
) {
    fun titleOrEmpty(): String = title.orEmpty()
}

data class AbsNamedDto(
    @SerializedName("id") val id: String? = null,
    @SerializedName("name") val name: String? = null,
) {
    fun nameOrEmpty(): String = name.orEmpty()
}

data class AbsSeriesSequenceDto(
    @SerializedName("id") val id: String? = null,
    @SerializedName("name") val name: String? = null,
    @SerializedName("sequence") val sequence: String? = null,
) {
    fun nameOrEmpty(): String = name.orEmpty()
}

data class AbsTrackDto(
    @SerializedName("index") val index: Int = 0,
    @SerializedName("startOffset") val startOffset: Double = 0.0,
    @SerializedName("duration") val duration: Double = 0.0,
    @SerializedName("title") val title: String? = null,
    @SerializedName("contentUrl") val contentUrl: String? = null,
    @SerializedName("mimeType") val mimeType: String? = null,
    @SerializedName("metadata") val metadata: AbsTrackMetadataDto? = null,
)

data class AbsTrackMetadataDto(
    @SerializedName("filename") val filename: String? = null,
    @SerializedName("ext") val ext: String? = null,
)

data class AbsAudioFileDto(
    @SerializedName("index") val index: Int = 0,
    @SerializedName("ino") val ino: String? = null,
    @SerializedName("metadata") val metadata: AbsFileMetadataDto? = null,
    @SerializedName("duration") val duration: Double = 0.0,
    @SerializedName("size") val size: Long = 0L,
    @SerializedName("mimeType") val mimeType: String? = null,
) {
    fun inoOrEmpty(): String = ino.orEmpty()
}

data class AbsFileDto(
    @SerializedName("ino") val ino: String? = null,
    @SerializedName("metadata") val metadata: AbsFileMetadataDto? = null,
    @SerializedName("size") val size: Long = 0L,
    @SerializedName("mimeType") val mimeType: String? = null,
) {
    fun inoOrEmpty(): String = ino.orEmpty()
}

data class AbsFileMetadataDto(
    @SerializedName("filename") val filename: String? = null,
    @SerializedName("ext") val ext: String? = null,
    @SerializedName("path") val path: String? = null,
)

data class AbsChapterDto(
    @SerializedName("id") val id: Int? = null,
    @SerializedName("start") val start: Double = 0.0,
    @SerializedName("end") val end: Double = 0.0,
    @SerializedName("title") val title: String? = null,
) {
    fun titleOrEmpty(): String = title.orEmpty()
}

data class AbsProgressDto(
    @SerializedName("currentTime") val currentTime: Double = 0.0,
    @SerializedName("duration") val duration: Double = 0.0,
    @SerializedName("ebookProgress") val ebookProgress: Double? = null,
    @SerializedName("isFinished") val isFinished: Boolean = false,
    @SerializedName("lastUpdate") val lastUpdate: Long = 0L,
)

data class AbsBookmarkDto(
    @SerializedName("libraryItemId") val libraryItemId: String? = null,
    @SerializedName("title") val title: String? = null,
    @SerializedName("time") val time: Double = 0.0,
    @SerializedName("createdAt") val createdAt: Long = 0L,
) {
    fun libraryItemIdOrEmpty(): String = libraryItemId.orEmpty()
    fun titleOrEmpty(): String = title.orEmpty()
}

data class AbsPlaybackSessionDto(
    @SerializedName("id") val id: String = "",
    @SerializedName("sessionId") val sessionId: String = "",
    @SerializedName("mediaPlayer") val mediaPlayer: String? = null,
    @SerializedName("displayTitle") val displayTitle: String? = null,
    @SerializedName("duration") val duration: Double = 0.0,
    @SerializedName("currentTime") val currentTime: Double = 0.0,
    @SerializedName("playMethod") val playMethod: Int = 0,
    @SerializedName("audioTracks") val audioTracks: List<AbsTrackDto>? = null,
    @SerializedName("chapters") val chapters: List<AbsChapterDto>? = null,
)

data class AbsPlayRequestDto(
    @SerializedName("mediaPlayer") val mediaPlayer: String = "FrostBooks",
    @SerializedName("forceDirectPlay") val forceDirectPlay: Boolean = false,
    @SerializedName("forceTranscode") val forceTranscode: Boolean = false,
    @SerializedName("supportedMimeTypes") val supportedMimeTypes: List<String> = emptyList(),
    @SerializedName("deviceInfo") val deviceInfo: AbsDeviceInfoDto,
)

data class AbsDeviceInfoDto(
    @SerializedName("clientName") val clientName: String = "FrostBooks",
    @SerializedName("clientVersion") val clientVersion: String,
    @SerializedName("deviceId") val deviceId: String,
    @SerializedName("deviceName") val deviceName: String,
    @SerializedName("manufacturer") val manufacturer: String,
    @SerializedName("model") val model: String,
    @SerializedName("sdkVersion") val sdkVersion: Int,
)

data class AbsSessionSyncDto(
    @SerializedName("currentTime") val currentTime: Double,
    @SerializedName("timeListened") val timeListened: Long,
    @SerializedName("duration") val duration: Double,
)

/**
 * A playback session produced from a downloaded Audiobookshelf copy. Audiobookshelf's
 * local-session endpoint both updates media progress and records listening time, and emits
 * the same live progress event as a streamed session.
 */
data class AbsLocalSessionDto(
    @SerializedName("id") val id: String,
    @SerializedName("libraryItemId") val libraryItemId: String,
    @SerializedName("mediaType") val mediaType: String = "book",
    @SerializedName("displayTitle") val displayTitle: String,
    @SerializedName("displayAuthor") val displayAuthor: String,
    @SerializedName("duration") val duration: Double,
    @SerializedName("playMethod") val playMethod: Int = 3,
    @SerializedName("mediaPlayer") val mediaPlayer: String = "FrostBooks",
    @SerializedName("deviceInfo") val deviceInfo: AbsDeviceInfoDto,
    @SerializedName("timeListening") val timeListening: Long,
    @SerializedName("startTime") val startTime: Double,
    @SerializedName("currentTime") val currentTime: Double,
    @SerializedName("startedAt") val startedAt: Long,
    @SerializedName("updatedAt") val updatedAt: Long,
)

data class AbsProgressUpdateDto(
    @SerializedName("currentTime") val currentTime: Double? = null,
    @SerializedName("duration") val duration: Double? = null,
    @SerializedName("ebookProgress") val ebookProgress: Double? = null,
    @SerializedName("isFinished") val isFinished: Boolean? = null,
)

data class AbsBookmarkMutationDto(
    @SerializedName("title") val title: String,
    @SerializedName("time") val time: Double,
)

data class AbsGroupingPageDto(
    @SerializedName("results") val results: List<AbsGroupingDto>? = null,
)

data class AbsGroupingDto(
    @SerializedName("id") val id: String,
    @SerializedName("libraryId") val libraryId: String = "",
    @SerializedName("name") val name: String,
    @SerializedName("description") val description: String? = null,
    @SerializedName("updatedAt") val updatedAt: Long = 0L,
    @SerializedName("books") val books: List<AbsLibraryItemDto>? = null,
)

class AudiobookshelfHttpException(
    val statusCode: Int,
    message: String,
) : java.io.IOException(message)
