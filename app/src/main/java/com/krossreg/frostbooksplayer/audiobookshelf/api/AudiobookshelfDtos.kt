package com.krossreg.frostbooksplayer.audiobookshelf.api

import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName

data class AbsServerConfig(
    val profileId: String,
    val baseUrl: String,
    val accessToken: String? = null,
    val customHeaders: Map<String, String> = emptyMap(),
)

data class AbsStatusDto(
    val isInit: Boolean? = null,
    val language: String? = null,
    val serverVersion: String = "",
    val authMethods: List<String>? = null,
    val authFormData: JsonObject? = null,
)

data class AbsUserDto(
    val id: String = "",
    val username: String = "",
    val token: String? = null,
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val bookmarks: List<AbsBookmarkDto>? = null,
)

data class AbsAuthResponseDto(
    val user: AbsUserDto? = null,
    val error: String? = null,
)

data class AbsLibraryDto(
    val id: String,
    val name: String,
    val mediaType: String,
    val displayOrder: Int = 0,
    val folders: List<AbsLibraryFolderDto>? = null,
)

data class AbsLibraryFolderDto(
    val id: String,
    val fullPath: String? = null,
    val path: String? = null,
) {
    val displayName: String
        get() = (fullPath ?: path).orEmpty()
            .trimEnd('/', '\\')
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .ifBlank { "Library folder" }
}

data class AbsLibrariesResponseDto(val libraries: List<AbsLibraryDto>? = null)

data class AbsLibraryItemsResponseDto(
    val results: List<AbsLibraryItemDto>? = null,
    val total: Int = 0,
    val limit: Int = 0,
    val page: Int = 0,
)

data class AbsLibraryItemDto(
    val id: String,
    val libraryId: String,
    val mediaType: String = "book",
    val media: AbsMediaDto? = null,
    val progress: AbsProgressDto? = null,
    val addedAt: Long = 0L,
    val updatedAt: Long = 0L,
)

data class AbsMediaDto(
    val metadata: AbsMetadataDto? = null,
    val duration: Double = 0.0,
    val tracks: List<AbsTrackDto>? = null,
    val audioFiles: List<AbsAudioFileDto>? = null,
    val chapters: List<AbsChapterDto>? = null,
    val ebookFile: AbsFileDto? = null,
    val numTracks: Int = 0,
    val numAudioFiles: Int = 0,
)

data class AbsMetadataDto(
    val title: String = "",
    val subtitle: String? = null,
    val authorName: String? = null,
    val narratorName: String? = null,
    val authors: List<AbsNamedDto>? = null,
    val narrators: List<String>? = null,
    val description: String? = null,
    val publishedYear: String? = null,
    val genres: List<String>? = null,
    val series: List<AbsSeriesSequenceDto>? = null,
)

data class AbsNamedDto(val id: String? = null, val name: String = "")
data class AbsSeriesSequenceDto(val id: String? = null, val name: String = "", val sequence: String? = null)

data class AbsTrackDto(
    val index: Int = 0,
    val startOffset: Double = 0.0,
    val duration: Double = 0.0,
    val title: String? = null,
    val contentUrl: String? = null,
    val mimeType: String? = null,
    val metadata: AbsTrackMetadataDto? = null,
)

data class AbsTrackMetadataDto(val filename: String? = null, val ext: String? = null)

data class AbsAudioFileDto(
    val index: Int = 0,
    val ino: String = "",
    val metadata: AbsFileMetadataDto? = null,
    val duration: Double = 0.0,
    val size: Long = 0L,
    val mimeType: String? = null,
)

data class AbsFileDto(
    val ino: String = "",
    val metadata: AbsFileMetadataDto? = null,
    val size: Long = 0L,
    val mimeType: String? = null,
)

data class AbsFileMetadataDto(
    val filename: String? = null,
    val ext: String? = null,
    val path: String? = null,
)

data class AbsChapterDto(
    val id: Int? = null,
    val start: Double = 0.0,
    val end: Double = 0.0,
    val title: String = "",
)

data class AbsProgressDto(
    val currentTime: Double = 0.0,
    val duration: Double = 0.0,
    val ebookProgress: Double? = null,
    val isFinished: Boolean = false,
    val lastUpdate: Long = 0L,
)

data class AbsBookmarkDto(
    val libraryItemId: String = "",
    val title: String = "",
    val time: Double = 0.0,
    val createdAt: Long = 0L,
)

data class AbsPlaybackSessionDto(
    val id: String = "",
    val sessionId: String = id,
    val mediaPlayer: String = "",
    val displayTitle: String = "",
    val duration: Double = 0.0,
    val currentTime: Double = 0.0,
    val playMethod: Int = 0,
    val audioTracks: List<AbsTrackDto>? = null,
    val chapters: List<AbsChapterDto>? = null,
)

data class AbsPlayRequestDto(
    val mediaPlayer: String = "FrostBooks",
    val forceDirectPlay: Boolean = false,
    val forceTranscode: Boolean = false,
    val supportedMimeTypes: List<String> = emptyList(),
    val deviceInfo: AbsDeviceInfoDto,
)

data class AbsDeviceInfoDto(
    val clientName: String = "FrostBooks",
    val clientVersion: String,
    val deviceId: String,
    val deviceName: String,
    val manufacturer: String,
    val model: String,
    val sdkVersion: Int,
)

data class AbsSessionSyncDto(
    val currentTime: Double,
    val timeListened: Long,
    val duration: Double,
)

data class AbsProgressUpdateDto(
    val currentTime: Double? = null,
    val duration: Double? = null,
    val ebookProgress: Double? = null,
    val isFinished: Boolean? = null,
)

data class AbsBookmarkMutationDto(val title: String, val time: Double)

data class AbsGroupingPageDto(val results: List<AbsGroupingDto>? = null)

data class AbsGroupingDto(
    val id: String,
    val libraryId: String = "",
    val name: String,
    val description: String? = null,
    val updatedAt: Long = 0L,
    val books: List<AbsLibraryItemDto>? = null,
)

class AudiobookshelfHttpException(
    val statusCode: Int,
    message: String,
) : java.io.IOException(message)
