package com.krossreg.frostbooksplayer.core.listenread

import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.ListenReadDao
import com.krossreg.frostbooksplayer.core.db.ListenReadTranscriptEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
class ListenReadRepository(
    private val dao: ListenReadDao,
) {
    fun observeLinkedEbookId(audioBookId: Long): Flow<Int?> =
        dao.observeLinkedEbookId(audioBookId)

    suspend fun linkedEbook(audioBookId: Long): EbookEntity? = dao.getLinkedEbook(audioBookId)

    suspend fun setLink(audioBookId: Long, ebookRowId: Int) {
        dao.setLink(audioBookId, ebookRowId)
        // Linking clears all alignments for the book; a recorded worker plan must
        // not keep suppressing the reschedule that rebuilds them.
        ListenReadCoordinator.invalidateScheduledPlanFor(audioBookId)
    }

    suspend fun removeLink(audioBookId: Long) {
        dao.deleteLink(audioBookId)
        ListenReadCoordinator.invalidateScheduledPlanFor(audioBookId)
    }

    fun observeChapterState(audioBookId: Long, chapterIndex: Int): Flow<ListenReadProgress> =
        dao.observeChapterState(audioBookId, chapterIndex).map { state ->
            if (state == null) {
                ListenReadProgress(ListenReadChapterStatus.PENDING)
            } else {
                ListenReadProgress(
                    status = runCatching { ListenReadChapterStatus.valueOf(state.state) }
                        .getOrDefault(ListenReadChapterStatus.FAILED),
                    message = state.lastError,
                )
            }
        }.distinctUntilChanged()

    fun observeAlignments(
        audioBookId: Long,
        chapterIndex: Int,
        ebookRowId: Int,
    ): Flow<List<ListenReadAlignment>> = dao
        .observeAlignedTranscripts(audioBookId, chapterIndex, ebookRowId)
        .map { segments -> segments.mapNotNull { entity -> entity.toAlignment() } }
        .distinctUntilChanged()

    suspend fun deleteForAudiobook(audioBookId: Long) {
        dao.deleteForAudiobook(audioBookId)
        ListenReadCoordinator.invalidateScheduledPlanFor(audioBookId)
    }

    suspend fun unlinkEbook(ebookRowId: Int) {
        val linkedAudioBooks = dao.audioBookIdsForEbook(ebookRowId)
        dao.unlinkEbook(ebookRowId)
        linkedAudioBooks.forEach(ListenReadCoordinator::invalidateScheduledPlanFor)
    }

    private fun ListenReadTranscriptEntity.toAlignment(): ListenReadAlignment? {
        // Context can align tiny ASR artifacts such as "and", but they carry too
        // little timing information to move the visible highlight reliably.
        if (!ListenReadSentenceRefiner.hasUsableTranscript(transcript)) return null
        val ebook = alignedEbookRowId ?: return null
        val chapter = ebookChapterIndex ?: return null
        val start = paragraphStart ?: return null
        val end = paragraphEnd ?: return null
        val score = matchScore ?: return null
        return ListenReadAlignment(
            audioBookId,
            audioChapterIndex,
            segmentStartMs,
            segmentEndMs,
            ebook,
            chapter,
            start,
            end,
            score,
            transcript,
            confidence,
        )
    }
}
