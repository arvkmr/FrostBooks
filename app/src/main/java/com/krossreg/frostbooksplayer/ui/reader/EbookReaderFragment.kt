package com.krossreg.frostbooksplayer.ui.reader

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.app.AlertDialog
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.krossreg.frostbooksplayer.widget.WidgetUpdater
import com.google.android.material.snackbar.Snackbar
import androidx.core.graphics.toColorInt
import androidx.core.text.PrecomputedTextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import com.example.pocket_tts_engine.PocketTtsListener
import com.example.pocket_tts_engine.PocketTtsManager
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.BuildConfig
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.EpubParser
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import com.krossreg.frostbooksplayer.core.voice.VoiceManager
import com.krossreg.frostbooksplayer.core.voice.VoiceSpeedVariants
import com.krossreg.frostbooksplayer.utils.DeviceUtils
import com.krossreg.frostbooksplayer.utils.ImageUtils
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.ActivityTypes
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.listenread.ListenReadAlignment
import com.krossreg.frostbooksplayer.core.listenread.ListenReadChapterStatus
import com.krossreg.frostbooksplayer.core.listenread.ListenReadConfig
import com.krossreg.frostbooksplayer.core.listenread.ListenReadCoordinator
import com.krossreg.frostbooksplayer.core.listenread.ListenReadRepository
import com.krossreg.frostbooksplayer.core.listenread.ListenReadPlaybackPosition
import com.krossreg.frostbooksplayer.core.listenread.AudioBookPlayerTransport
import com.krossreg.frostbooksplayer.core.listenread.ListenReadReaderControls
import com.krossreg.frostbooksplayer.core.listenread.ListenReadRefinedRange
import com.krossreg.frostbooksplayer.core.listenread.ListenReadSentenceRefiner
import com.krossreg.frostbooksplayer.core.listenread.ListenReadSentenceTimeline
import com.krossreg.frostbooksplayer.core.listenread.ListenReadTextSlice
import com.krossreg.frostbooksplayer.core.listenread.ListenReadTimedSentence
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.objects.PlayListener
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.core.objects.StateListener
import com.krossreg.frostbooksplayer.core.statistics.ActivityTracker
import com.krossreg.frostbooksplayer.ui.TtsCoreDownloadConfirmation
import com.krossreg.frostbooksplayer.ui.TtsPreparationDialog
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collectLatest
import javax.inject.Inject
import com.krossreg.frostbooksplayer.core.storage.StorageSpace

private const val LISTEN_READ_SEEK_RESET_MS = 8_000L
private const val LISTEN_READ_LOG_TAG = "ListenRead"
private const val LISTEN_READ_LOOKUP_LOG_INTERVAL_MS = 5_000L
private const val LISTEN_READ_LOG_EXCERPT_CHARS = 180

/** Playback this far beyond the last aligned segment means coverage is missing. */
private const val LISTEN_READ_COVERAGE_STALE_MS = 30_000L
private const val LISTEN_READ_RESCHEDULE_INTERVAL_MS = 20_000L

/** Head-room left free so the speech-model download cannot fill the last of the user's storage. */
private const val LISTEN_READ_STORAGE_HEADROOM_BYTES = 64L * 1024 * 1024
private const val BYTES_PER_MB = 1024L * 1024L

@AndroidEntryPoint
class EbookReaderFragment : Fragment(), ReaderSettingsListener, ChapterSelectionListener {

    private var ebookId: Int = -1
    private var listenReadAudioBookId: Long = ListenReadConfig.NO_AUDIOBOOK_ID
    private val isListenReadMode: Boolean
        // Audiobookshelf ids are signed hashes and may be negative; absence is the sentinel.
        get() = listenReadAudioBookId != ListenReadConfig.NO_AUDIOBOOK_ID
    @Inject lateinit var listenReadRepository: ListenReadRepository
    @Inject lateinit var listenReadCoordinator: ListenReadCoordinator
    private val viewModel: EbookReaderViewModel by viewModels()
    private var ttsManager: PocketTtsManager? = null
    private var isTtsPlaying = false
    private var ttsNarrationActive = false
    private var ttsStartJob: Job? = null
    private val activityTracker by lazy { ActivityTracker.get(requireContext().applicationContext) }
    private var readingIdleJob: Job? = null
    private var readerIsResumed = false
    private var readerContentReady = false
    private var latestBookProgress: Float? = null
    private var syncAlignments: List<ListenReadAlignment> = emptyList()
    private var syncAlignmentJob: Job? = null
    private var syncStatusJob: Job? = null
    private var syncChapterIndex: Int = -1
    private var lastSyncAlignment: ListenReadAlignment? = null
    private var lastSyncPositionMs: Long? = null
    private var lastSyncUpdateElapsedMs: Long? = null
    private var lastSyncLookupLogKey: String? = null
    private var lastAlignmentSetLogSignature: String? = null
    private var lastStaleRescheduleElapsedMs = 0L
    private var syncRefinementCache: SyncRefinementCache? = null
    private var syncSentenceTimelineCache: SyncSentenceTimelineCache? = null
    private var lastDisplayedSyncSentenceStart: Int? = null
    private var lastDisplayedSyncEbookChapterIndex: Int? = null
    private val listenReadControls: ListenReadReaderControls by lazy {
        ListenReadReaderControls(AudioBookPlayerTransport(PlayerInstance.getInstance()))
    }

    private var pendingTtsHighlight: EbookReaderViewModel.SentenceOffset? = null
    private var pendingSyncAlignment: ListenReadAlignment? = null
    private var pendingTtsChapterLoadIndex: Int? = null
    private var contentRenderGeneration: Int = 0

    private lateinit var readerTextView: TextView
    private lateinit var readerContentLayout: LinearLayout
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var playTtsButton: ImageButton
    private lateinit var readerContainer: View
    private lateinit var scrollView: NestedScrollView
    private lateinit var progressBar: ProgressBar
    private lateinit var chapterProgressText: TextView
    private lateinit var syncStatusText: TextView
    private lateinit var bottomMask: View
    private var navInsetsBottom: Int = 0
    private var pendingSelectedChapterIndex: Int? = null
    private var isInitialChapterReady: Boolean = false

    private var highlightColor: Int = "#ADD8E6".toColorInt()

    private data class TextViewRange(val textView: TextView, val startInChapter: Int, val endInChapter: Int)
    private data class HighlightTarget(
        val range: TextViewRange,
        val resolved: ResolvedHighlightRange,
        val distanceFromPrediction: Int
    )
    private data class SyncDisplayRange(
        val start: Int,
        val end: Int,
        val refinementScore: Float?,
        val sentenceIndex: Int? = null,
        val sentenceCount: Int? = null,
        val audioStartMs: Long? = null,
        val transcriptAnchor: Boolean? = null,
    )
    private data class SyncRefinementCache(
        val alignment: ListenReadAlignment,
        val renderGeneration: Int,
        val refined: ListenReadRefinedRange?,
    )
    private data class SyncSentenceTimelineCache(
        val alignments: List<ListenReadAlignment>,
        val ebookChapterIndex: Int,
        val renderGeneration: Int,
        val timeline: List<ListenReadTimedSentence>,
    )
    private data class ChapterBoundary(
        val index: Int,
        val container: View,
        val ranges: List<TextViewRange>
    )
    private val loadedChapters = mutableListOf<ChapterBoundary>()

    private val ttsPlayerListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady) {
                if (!isTtsPlaying) startTts()
            } else {
                if (isTtsPlaying) viewModel.recordPausedProgress(latestBookProgress)
                if (isTtsPlaying || ttsStartJob?.isActive == true) stopTts()
            }
        }

        override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
            if (PlayerInstance.getTtsPlayer().isCasting) {
                lifecycleScope.launch(Dispatchers.Main) {
                    viewModel.consumeNextNarrationSentence()?.let(::highlightAndScrollToSentence)
                }
            }
        }
    }

    private val audiobookStateListener = StateListener { state ->
        if (view != null) {
            playTtsButton.setImageResource(
                if (state == State.PLAYING) R.drawable.ic_pause else R.drawable.ic_btn_play,
            )
        }
    }

    private val audiobookPlayListener = object : PlayListener {
        override fun onProgressUpdate(
            file: AudioFile,
            book: AudioBook,
            elapsedTime: Float,
            duration: Float,
            totalElapsedTime: Float,
            totalDuration: Float,
        ) {
            if (book.audioBookId != listenReadAudioBookId) return
            val chapterIndex = book.audioFileList.indexOfFirst {
                it.path == file.path && it.startTimeMs == file.startTimeMs
            }
            if (chapterIndex < 0) return
            if (chapterIndex != syncChapterIndex) observeSyncChapter(chapterIndex)
            val positionMs = (elapsedTime * 1_000L).toLong()
            val priorPositionMs = lastSyncPositionMs
            val nowElapsedMs = SystemClock.elapsedRealtime()
            val player = PlayerInstance.getInstance()
            if (ListenReadPlaybackPosition.isPlaybackDiscontinuity(
                    previousPositionMs = priorPositionMs,
                    currentPositionMs = positionMs,
                    previousUpdateElapsedMs = lastSyncUpdateElapsedMs,
                    currentUpdateElapsedMs = nowElapsedMs,
                    playbackSpeed = player.getPlaybackSpeed(),
                    isPlaying = player.isPlaying(),
                    thresholdMs = LISTEN_READ_SEEK_RESET_MS,
                )
            ) {
                Log.i(LISTEN_READ_LOG_TAG, "playback discontinuity chapter=$chapterIndex from=$priorPositionMs to=$positionMs")
                lastSyncAlignment = null
                lastDisplayedSyncSentenceStart = null
                lastDisplayedSyncEbookChapterIndex = null
                scheduleListenReadChapter(chapterIndex, positionMs)
            }
            lastSyncPositionMs = positionMs
            lastSyncUpdateElapsedMs = nowElapsedMs
            showAlignmentAt(positionMs)
            maybeRescheduleWhenCoverageMissing(chapterIndex, positionMs)
        }

        override fun onBookStarted(file: AudioFile, book: AudioBook) {
            if (book.audioBookId != listenReadAudioBookId) return
            val chapterIndex = book.audioFileList.indexOfFirst {
                it.path == file.path && it.startTimeMs == file.startTimeMs
            }
            if (chapterIndex >= 0) {
                lastSyncAlignment = null
                lastDisplayedSyncSentenceStart = null
                lastDisplayedSyncEbookChapterIndex = null
                lastSyncPositionMs = null
                lastSyncUpdateElapsedMs = null
                observeSyncChapter(chapterIndex)
                scheduleListenReadChapter(
                    chapterIndex,
                    (file.elapsedSeconds.coerceAtLeast(0f) * 1_000L).toLong(),
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ebookId = arguments?.getInt("ebook_id") ?: -1
        listenReadAudioBookId =
            arguments?.getLong("listen_read_audiobook_id", ListenReadConfig.NO_AUDIOBOOK_ID)
                ?: ListenReadConfig.NO_AUDIOBOOK_ID
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.ebook_reader_fragment, container, false)
    }

    @OptIn(UnstableApi::class)
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupViews(view)

        // Re-attach to TTS if it's already playing in the background
        if (!isListenReadMode) {
            ttsManager = PocketTtsManager.getInstance(requireContext())
            val ttsPlayer = PlayerInstance.getTtsPlayer()
            if (ttsManager?.isNarrating() == true && ttsPlayer.isReaderNarrationFor(ebookId)) {
                ttsNarrationActive = true
                isTtsPlaying = ttsManager?.isPlaying() ?: false
                playTtsButton.setImageResource(if (isTtsPlaying) R.drawable.ic_pause else R.drawable.ic_btn_play)
                attachTtsListener()
            }
        }

        setupWindowInsets()
        viewModel.loadEbook(ebookId, markAsCurrentBook = !isListenReadMode)
        // Refresh the widget so it immediately reflects the opened ebook as the
        // most-recently-active item. Without this the widget stays frozen on the
        // last audiobook until the next audiobook/TTS play-state change.
        // Brief delay gives the DB lastActivity write time to land.
        if (!isListenReadMode) {
            viewLifecycleOwner.lifecycleScope.launch {
                delay(300)
                try { WidgetUpdater.pushPlayingState(requireContext().applicationContext) }
                catch (_: Exception) {}
            }
        }
        setupViewModelObservers()
        setupListeners()
        applyReaderSettings()
        setImmersiveMode(true)
        setupInfiniteScroll()
        if (!isListenReadMode) {
            PlayerInstance.getTtsPlayer().addListener(ttsPlayerListener)
        } else {
            // Transcription may only run while this reader is on screen; the
            // session flag also gates player-side schedule attempts.
            listenReadCoordinator.beginReaderSession(listenReadAudioBookId)
            setupListenReadMode()
        }
    }

    private fun setupViews(view: View) {
        readerTextView = view.findViewById(R.id.reader_text_view)
        readerContentLayout = view.findViewById(R.id.reader_content_layout)
        topBar = view.findViewById(R.id.reader_top_bar)
        bottomBar = view.findViewById(R.id.reader_bottom_bar)
        playTtsButton = view.findViewById(R.id.btn_play_tts)
        readerContainer = view.findViewById(R.id.reader_container)
        scrollView = view.findViewById(R.id.reader_scroll_view)
        progressBar = view.findViewById(R.id.reader_progress_bar)
        chapterProgressText = view.findViewById(R.id.reader_chapter_progress_text)
        syncStatusText = view.findViewById(R.id.reader_sync_status_text)
        bottomMask = view.findViewById(R.id.reader_bottom_mask)
    }

    private fun setupWindowInsets() {
        val density = resources.displayMetrics.density
        val padding16dp = (16 * density).toInt()
        val padding12dp = (12 * density).toInt()

        ViewCompat.setOnApplyWindowInsetsListener(readerContainer) { _, insets ->
            val navInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val statusInsets = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            navInsetsBottom = navInsets.bottom

            // The reader draws edge-to-edge, so keep the top controls clear of the
            // status bar. Collapses to the base 12dp in immersive mode, where the
            // status bar is hidden and its inset is 0.
            topBar.setPadding(padding12dp, padding12dp + statusInsets.top, padding12dp, padding12dp)

            // Apply padding to bottom bar
            bottomBar.setPadding(padding16dp, padding16dp, padding16dp, padding16dp + navInsets.bottom)

            // Adjust scrollView bottom padding so content isn't covered by system nav bar
            // We use padding on the scrollView itself, assuming clipToPadding=true (default)
            scrollView.setPadding(0, 0, 0, navInsets.bottom)
            scrollView.post { updateBottomMask(scrollView.scrollY) }
            
            insets
        }
    }

    private fun setupViewModelObservers() {
        viewModel.prependContent.observe(viewLifecycleOwner) { event ->
            if (event != null) {
                val newContent = event.content
                val prependedIndex = event.chapterIndex

                lifecycleScope.launch {
                    val (container, ranges) = renderChapter(newContent, prependedIndex)
                    val chapter = attachChapter(prependedIndex, container, ranges)

                    container.post {
                        if (loadedChapters.firstOrNull() == chapter && container.height > 0) {
                            // On E-ink, any scroll jump is jarring. 
                            // We try to make this as 'quiet' as possible.
                            scrollView.scrollBy(0, container.height)
                        }
                        isLoadingPrevious = false
                        pendingSyncAlignment?.let { requestSyncChapter(it.ebookChapterIndex) }
                        updateBottomMask(scrollView.scrollY)
                        maintainSeamlessScrollWindow("prependAttached")
                    }
                }
                viewModel.consumePrependContent()
            }
        }

        viewModel.ebook.observe(viewLifecycleOwner) { ebook ->
            ebook?.let {
                if (viewModel.chapters.value == null) {
                    loadEbookContent(it)
                }
            }
        }

        viewModel.currentChapterIndex.observe(viewLifecycleOwner) { index ->
            val chapters = viewModel.chapters.value
            if (chapters != null && index in chapters.indices) {
                view?.findViewById<TextView>(R.id.reader_book_title_top)?.text = chapters[index].title
                chapterProgressText.text = "Chapter ${index + 1} of ${chapters.size}"
            }
        }

        viewModel.newParagraphs.observe(viewLifecycleOwner) { event ->
            if (ttsNarrationActive && event != null) {
                val ttsPlayer = PlayerInstance.getTtsPlayer()
                if (
                    event.sentences.isNotEmpty() &&
                    ttsPlayer.claimReaderNarrationChapter(ebookId, event.chapterIndex)
                ) {
                    Log.d("EbookReaderFrag", "Enqueuing new chapter ${event.chapterIndex}. Sentences: ${event.sentences.size}")

                    val sharedPrefs = requireContext().getSharedPreferences(
                        getString(R.string.preferences_open_books),
                        Context.MODE_PRIVATE
                    )
                    val temp = sharedPrefs.getFloat("tts_temperature", 0.7f)
                    val lsdSteps = sharedPrefs.getInt("tts_lsd_steps", 1)

                    viewModel.appendNarrationSentences(event.sentences)
                    ttsManager?.enqueue(
                        event.sentences.map { it.text },
                        temp,
                        lsdSteps,
                        keepChannelOpen = true
                    )
                } else {
                    Log.d("EbookReaderFrag", "Skipping chapter ${event.chapterIndex}; it is empty, already queued, or belongs to another narration session")
                }

                finishNarrationAtLastChapter(event.chapterIndex)
                if (event.sentences.isEmpty()) {
                    viewModel.ensureChapterAfterForNarration(event.chapterIndex)
                }
            }
            if (event != null) viewModel.consumeNewParagraphs()
        }

        viewModel.content.observe(viewLifecycleOwner) { chapterContent ->
            val content = chapterContent.content
            val currentIndex = chapterContent.chapterIndex
            val activeSentence = if (ttsNarrationActive) {
                viewModel.activeNarrationSentence()
            } else {
                null
            }

            // A retained content value can belong to the chapter that originally
            // anchored the scrolling window even though TTS has since advanced.
            // Rebuild around the active sentence before rendering so rotation can
            // never label the old chapter's text with the new chapter's index.
            if (activeSentence != null && activeSentence.chapterIndex != currentIndex) {
                pendingTtsHighlight = activeSentence
                requestTtsChapter(activeSentence.chapterIndex)
                return@observe
            }

            if (activeSentence != null) {
                pendingTtsHighlight = activeSentence
            }
            val renderGeneration = ++contentRenderGeneration
            isInitialChapterReady = false
            readerContentReady = false
            stopSilentReading()
            val lastChapterIndex = (viewModel.chapters.value?.size ?: 0) - 1
            // loadChapter() preloads available neighbors after publishing the
            // main content. Keep each guard active until that side is attached.
            isLoadingPrevious = currentIndex > 0
            isLoadingNext = currentIndex < lastChapterIndex
            // Clear synchronously before rendering suspends. Append/prepend
            // callbacks are allowed to finish in any order, but must never be
            // removed by a late completion of this chapter's render.
            loadedChapters.clear()
            readerContentLayout.removeAllViews()
            
            lifecycleScope.launch {
                val (container, ranges) = renderChapter(content, currentIndex)
                if (renderGeneration != contentRenderGeneration) return@launch
                if (pendingTtsChapterLoadIndex == currentIndex) {
                    pendingTtsChapterLoadIndex = null
                }
                val chapter = attachChapter(currentIndex, container, ranges)

                // Do not grow the surrounding chapter window until this chapter
                // has reached its first draw. Filling several short chapters in
                // the same message-loop turn can leave NestedScrollView displaying
                // an unpainted frame until a touch forces invalidation.
                container.doOnPreDraw {
                    val ebook = viewModel.ebook.value
                    val wasExplicitlySelected = pendingSelectedChapterIndex == currentIndex
                    val targetCharOffset = if (
                        !wasExplicitlySelected &&
                        ebook?.lastReadChapter == currentIndex
                    ) {
                        ebook.lastReadPosition
                    } else {
                        0
                    }

                    if (targetCharOffset == 0) {
                        scrollView.scrollTo(0, 0)
                    } else {
                        val tvRange = chapter.ranges.find {
                            it.startInChapter <= targetCharOffset && it.endInChapter > targetCharOffset
                        } ?: chapter.ranges.firstOrNull()

                        if (tvRange != null) {
                            val layout = tvRange.textView.layout
                            if (layout != null) {
                                val relOffset = (targetCharOffset - tvRange.startInChapter).coerceAtLeast(0)
                                val line = layout.getLineForOffset(
                                    relOffset.coerceAtMost(tvRange.textView.text.length)
                                )
                                val lineTop = layout.getLineTop(line)
                                scrollView.scrollTo(0, container.top + tvRange.textView.top + lineTop)
                            }
                        } else {
                            scrollView.scrollTo(0, 0)
                        }
                    }
                    if (wasExplicitlySelected) {
                        pendingSelectedChapterIndex = null
                        viewModel.preloadAdjacentChapters(currentIndex)
                    }

                    isInitialChapterReady = true
                    readerContentReady = true
                    markReadingInteraction()
                    // Posting from pre-draw lets this frame paint before the
                    // window starts extending across additional short chapters.
                    scrollView.post {
                        readerContentLayout.requestLayout()
                        readerContentLayout.invalidate()
                        scrollView.invalidate()
                        updateBottomMask(scrollView.scrollY)
                        maintainSeamlessScrollWindow("chapterAttached")
                    }
                }
            }
        }
    }

    private suspend fun renderChapter(content: String, chapterIndex: Int): Pair<View, List<TextViewRange>> = withContext(Dispatchers.Main) {
        val chapterContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            tag = chapterIndex
            setOnClickListener { toggleControls() }
        }

        val ranges = mutableListOf<TextViewRange>()
        var currentOffsetInChapter = 0

        val parts = content.split(Regex("\\[IMAGE:.*?\\]"))
        val matches = Regex("\\[IMAGE:(.*?)\\]").findAll(content).toList()

        for (i in parts.indices) {
            val textPart = parts[i]
            if (textPart.isNotEmpty()) {
                val textView = createReaderTextView(textPart)
                chapterContainer.addView(textView)

                val range = TextViewRange(textView, currentOffsetInChapter, currentOffsetInChapter + textPart.length)
                ranges.add(range)
                currentOffsetInChapter += textPart.length
                readerTextView = textView
            }

            if (i < matches.size) {
                val imageHref = matches[i].groupValues[1]
                val imageView = ImageView(requireContext()).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 32, 0, 32) }
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                chapterContainer.addView(imageView)

                lifecycleScope.launch(Dispatchers.IO) {
                    val ebook = viewModel.ebook.value ?: return@launch
                    val imageData = EpubParser.getImage(requireContext(), Uri.parse(ebook.path), imageHref)
                    if (imageData != null) {
                        val metrics = resources.displayMetrics
                        val bitmap = ImageUtils.decodeSampledBitmapFromBytes(
                            imageData,
                            metrics.widthPixels,
                            metrics.heightPixels * 2,
                        )
                        withContext(Dispatchers.Main) {
                            if (isAdded) imageView.setImageBitmap(bitmap)
                        }
                    }
                }
                currentOffsetInChapter += matches[i].value.length
            }
        }
        Pair(chapterContainer, ranges)
    }

    /**
     * Keep rendered chapters ordered by chapter index even when asynchronous
     * precomputation completes out of order. Their text ranges are local, so no
     * layout-derived global offset is required.
     */
    private fun attachChapter(
        chapterIndex: Int,
        container: View,
        ranges: List<TextViewRange>
    ): ChapterBoundary {
        val existingIndex = loadedChapters.indexOfFirst { it.index == chapterIndex }
        if (existingIndex >= 0) {
            readerContentLayout.removeView(loadedChapters[existingIndex].container)
            loadedChapters.removeAt(existingIndex)
        }

        val insertAt = loadedChapters.indexOfFirst { it.index > chapterIndex }
            .let { if (it == -1) loadedChapters.size else it }
        val chapter = ChapterBoundary(chapterIndex, container, ranges)
        loadedChapters.add(insertAt, chapter)
        readerContentLayout.addView(container, insertAt)
        applyPendingHighlightIfReady()
        return chapter
    }

    private fun applyPendingHighlightIfReady() {
        pendingTtsHighlight?.let { highlightAndScrollToSentence(it) }
        (pendingSyncAlignment ?: lastSyncAlignment)
            ?.let { alignment ->
                if (loadedChapters.any { it.index == alignment.ebookChapterIndex }) {
                    if (!isAlignmentHighlighted(alignment)) highlightAndScrollToAlignment(alignment)
                } else {
                    requestSyncChapter(alignment.ebookChapterIndex)
                }
            }
    }

    private suspend fun createReaderTextView(text: String): TextView = withContext(Dispatchers.Main) {
        val textView = TextView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setText(text, TextView.BufferType.SPANNABLE)
            setOnClickListener { toggleControls() }
        }
        applyIndividualTextViewSettings(textView)
        textView
    }

    private suspend fun applyIndividualTextViewSettings(textView: TextView) {
        val sharedPrefs = requireContext().getSharedPreferences("reader_prefs", Context.MODE_PRIVATE)
        val fontSize = sharedPrefs.getFloat("font_size", 21f)
        val lineSpacing = sharedPrefs.getFloat("line_spacing", 1.2f)
        val theme = sharedPrefs.getString("reader_theme", "light")

        withContext(Dispatchers.Main) {
            textView.textSize = fontSize
            textView.setLineSpacing(0f, lineSpacing)

            when (theme) {
                "sepia" -> textView.setTextColor("#5B4636".toColorInt())
                "dark" -> textView.setTextColor("#E0E0E0".toColorInt())
                else -> textView.setTextColor("#0F1E53".toColorInt())
            }
        }

        val params = withContext(Dispatchers.Main) { TextViewCompat.getTextMetricsParams(textView) }
        val precomputedText = withContext(Dispatchers.Default) {
            PrecomputedTextCompat.create(textView.text, params)
        }
        withContext(Dispatchers.Main) {
            TextViewCompat.setPrecomputedText(textView, precomputedText)
        }
    }

    private var isLoadingPrevious = false
    private var isLoadingNext = false

    private fun setupListeners() {
        scrollView.setOnClickListener {
            markReadingInteraction()
            toggleControls()
        }
        readerContentLayout.setOnClickListener {
            markReadingInteraction()
            toggleControls()
        }
        scrollView.setOnTouchListener { _, event ->
            if (
                event.actionMasked == MotionEvent.ACTION_DOWN ||
                event.actionMasked == MotionEvent.ACTION_MOVE ||
                event.actionMasked == MotionEvent.ACTION_UP
            ) {
                markReadingInteraction()
            }
            false
        }

        view?.findViewById<View>(R.id.btn_reader_back)?.setOnClickListener {
            markReadingInteraction()
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }

        playTtsButton.setOnClickListener {
            if (isListenReadMode) {
                listenReadControls.togglePlayPause()
            } else {
                toggleTts()
            }
        }

        // Reader cast control is temporarily disabled.

        view?.findViewById<View>(R.id.btn_prev_chapter)?.setOnClickListener {
            if (isListenReadMode) {
                lastSyncAlignment = null
                lastDisplayedSyncSentenceStart = null
                lastDisplayedSyncEbookChapterIndex = null
                listenReadControls.previousChapter()
            } else {
                markReadingInteraction()
                viewModel.loadChapter((viewModel.currentChapterIndex.value ?: 0) - 1)
            }
        }

        view?.findViewById<View>(R.id.btn_next_chapter)?.setOnClickListener {
            if (isListenReadMode) {
                lastSyncAlignment = null
                lastDisplayedSyncSentenceStart = null
                lastDisplayedSyncEbookChapterIndex = null
                listenReadControls.nextChapter()
            } else {
                markReadingInteraction()
                viewModel.loadChapter((viewModel.currentChapterIndex.value ?: 0) + 1)
            }
        }

        view?.findViewById<View>(R.id.btn_reader_chapters)?.setOnClickListener {
            markReadingInteraction()
            ChaptersBottomSheet().show(childFragmentManager, "Chapters")
        }

        view?.findViewById<View>(R.id.btn_reader_settings)?.setOnClickListener {
            markReadingInteraction()
            ReaderSettingsBottomSheet().show(childFragmentManager, "ReaderSettings")
        }

        scrollView.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { v, _, scrollY, _, _ ->
            val child = v.getChildAt(0)
            val viewportHeight = v.height - v.paddingTop - v.paddingBottom
            val maxScroll = (child.height - viewportHeight).coerceAtLeast(0)

            if (maxScroll > 0) {
                var currentChapterBoundary: ChapterBoundary? = null
                var currentContainer: View? = null

                for (i in 0 until readerContentLayout.childCount) {
                    val container = readerContentLayout.getChildAt(i)
                    if (container.top <= scrollY + (v.height / 3)) {

                        currentContainer = container
                    }
                }

                if (currentContainer != null) {
                    val chapterIndex = currentContainer.tag as Int
                    currentChapterBoundary = loadedChapters.find { it.index == chapterIndex }

                    val chapterHeight = currentContainer.height
                    val scrollOffsetInChapter = (scrollY - currentContainer.top).coerceAtLeast(0)

                    val chapterProgress = if (chapterHeight > v.height) {
                        scrollOffsetInChapter.toFloat() / (chapterHeight - v.height)
                    } else 1.0f

                    progressBar.progress = (chapterProgress.coerceIn(0f, 1f) * 100).toInt()

                    val chapters = viewModel.chapters.value
                    val totalChapters = chapters?.size ?: 1
                    val bookProgress = (chapterIndex + chapterProgress.coerceIn(0f, 1f)) / totalChapters
                    latestBookProgress = bookProgress

                    var topTv: TextView? = null
                    var topTvStartInChapter = 0

                    currentChapterBoundary?.let { b ->
                        for (range in b.ranges) {
                            val tvAbsTop = range.textView.top + currentContainer.top
                            if (tvAbsTop <= scrollY + 50) {
                                topTv = range.textView
                                topTvStartInChapter = range.startInChapter
                            }
                        }
                    }

                    topTv?.let { tv ->
                        val layout = tv.layout
                        if (layout != null) {
                            val relY = (scrollY - (tv.top + currentContainer.top)).coerceAtLeast(0)
                            val line = layout.getLineForVertical(relY)
                            val charOffsetInTv = layout.getLineStart(line)
                            val chapterRelativeOffset = (topTvStartInChapter + charOffsetInTv).coerceAtLeast(0)
                            viewModel.updateProgress(
                                bookProgress,
                                chapterRelativeOffset,
                                chapterIndex,
                                markAsCurrentBook = !isListenReadMode,
                            )
                        }
                    }
                }

            }

            // Run even when maxScroll == 0. A short chapter must extend the
            // rendered window without requiring several up/down gestures.
            maintainSeamlessScrollWindow("scrollListener")
            updateBottomMask(scrollY)
        })
    }

    /**
     * Extends either edge independently and repeats after each attachment. This
     * fills a tablet-sized viewport across multiple short chapters and begins
     * loading before the reader reaches an exact chapter boundary.
     */
    private fun maintainSeamlessScrollWindow(tag: String) {
        if (loadedChapters.isEmpty()) return

        val viewportHeight = scrollView.height - scrollView.paddingTop - scrollView.paddingBottom
        val lastChapterIndex = viewModel.chapters.value?.lastIndex ?: return
        val preloadThreshold = maxOf(
            (64 * resources.displayMetrics.density).toInt(),
            viewportHeight / 3
        )
        val request = ReaderWindowPolicy.decide(
            scrollY = scrollView.scrollY,
            contentHeight = readerContentLayout.height,
            viewportHeight = viewportHeight,
            preloadThreshold = preloadThreshold,
            lowestLoadedChapter = loadedChapters.first().index,
            highestLoadedChapter = loadedChapters.last().index,
            lastChapterIndex = lastChapterIndex,
            isInitialChapterReady = isInitialChapterReady,
            isLoadingPrevious = isLoadingPrevious,
            isLoadingNext = isLoadingNext
        )

        if (request.previous) {
            isLoadingPrevious = true
            viewModel.prevChapter(prepend = true)
        }
        if (request.next) {
            isLoadingNext = true
            viewModel.nextChapter(append = true, tag = tag)
        }
    }

    private fun updateBottomMask(scrollY: Int) {
        val vh = scrollView.height - scrollView.paddingTop - scrollView.paddingBottom
        val bottomY = scrollY + vh
        val extraMask = getPartialTextLineMaskHeight(bottomY)
        
        val params = bottomMask.layoutParams
        params.height = navInsetsBottom + extraMask
        bottomMask.layoutParams = params
    }

    /**
     * Returns only the height of a text line that is cut by the usable viewport's
     * bottom edge. A chapter can also contain a large image. Treating that image as
     * a line makes the bottom mask stretch from the image's top to the bottom of the
     * screen, which can cover nearly the entire reader on a tablet.
     */
    private fun getPartialTextLineMaskHeight(viewportBottomY: Int): Int {
        val probeY = viewportBottomY - 1
        if (probeY < 0) return 0

        for (chapter in loadedChapters) {
            val container = chapter.container as? LinearLayout ?: continue
            val chapterTop = container.top
            if (probeY < chapterTop || probeY >= container.bottom) continue

            for (i in 0 until container.childCount) {
                val child = container.getChildAt(i)
                if (child !is TextView) continue

                val childTop = chapterTop + child.top
                val childBottom = childTop + child.height
                if (probeY < childTop || probeY >= childBottom) continue

                val layout = child.layout ?: return 0
                val relativeY = (probeY - childTop).coerceIn(0, child.height - 1)
                val line = layout.getLineForVertical(relativeY)
                val lineTop = childTop + layout.getLineTop(line)
                val lineBottom = childTop + layout.getLineBottom(line)

                return if (lineTop < viewportBottomY && lineBottom > viewportBottomY) {
                    viewportBottomY - lineTop
                } else {
                    0
                }
            }
        }

        return 0
    }

    private fun setupInfiniteScroll() {
        viewModel.appendContent.observe(viewLifecycleOwner) { event ->
            if (event != null) {
                val newContent = event.content
                val nextIndex = event.chapterIndex

                lifecycleScope.launch {
                    val (container, ranges) = renderChapter(newContent, nextIndex)
                    attachChapter(nextIndex, container, ranges)

                    container.post {
                        isLoadingNext = false
                        pendingSyncAlignment?.let { requestSyncChapter(it.ebookChapterIndex) }
                        updateBottomMask(scrollView.scrollY)
                        maintainSeamlessScrollWindow("appendAttached")
                    }
                    viewModel.consumeAppendContent()
                }
            }
        }
    }

    private fun toggleControls() {
        val show = !topBar.isVisible
        topBar.isVisible = show
        bottomBar.isVisible = show
        if (show) {
            ViewCompat.requestApplyInsets(requireView())
        }
        setImmersiveMode(!show)
    }

    private fun setImmersiveMode(immersive: Boolean) {
        val window = requireActivity().window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val controller = window.insetsController
            if (immersive) {
                controller?.hide(WindowInsets.Type.statusBars())
                controller?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                controller?.show(WindowInsets.Type.statusBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (immersive) {
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_FULLSCREEN
            } else {
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            }
        }
    }

    private fun loadEbookContent(ebook: EbookEntity) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val uri = Uri.parse(ebook.path)
                if (ebook.path.lowercase().endsWith(".epub")) {
                    val chapters = EpubParser.parseEpubMetadata(requireContext(), uri)
                    withContext(Dispatchers.Main) {
                        if (chapters.isEmpty()) {
                            Toast.makeText(requireContext(), R.string.error_loading_content, Toast.LENGTH_LONG).show()
                        } else {
                            viewModel.setChapters(chapters, ebook.lastReadChapter, ebook.lastReadPosition, uri, requireContext().applicationContext)
                        }
                    }
                } else {
                    val content = requireContext().contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: "Error"
                    withContext(Dispatchers.Main) { viewModel.setContent(content) }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { Toast.makeText(requireContext(), R.string.error_loading_content, Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun toggleTts() {
        if (ttsNarrationActive || isTtsPlaying || ttsStartJob?.isActive == true) {
            stopTts()
            markReadingInteraction()
        } else {
            stopSilentReading()
            startTts()
        }
    }

    private fun finishNarrationAtLastChapter(chapterIndex: Int) {
        val lastChapterIndex = viewModel.chapters.value?.lastIndex ?: return
        if (chapterIndex == lastChapterIndex && !PlayerInstance.getTtsPlayer().isCasting) {
            ttsManager?.finishNarration()
        }
    }

    @OptIn(UnstableApi::class)
    private fun startTts() {
        if (isTtsPlaying || ttsStartJob?.isActive == true) return
        stopSilentReading()

        val context = requireContext()
        val sharedPrefs = context.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val languageCode = sharedPrefs.getString("tts_language", "en-US") ?: "en-US"
        val baseVoice = sharedPrefs.getString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
            ?: VoiceCatalog.DEFAULT_VOICE_NAME
        val language = PocketTtsLanguage.fromCode(languageCode)

        TtsCoreDownloadConfirmation.requestIfNeeded(
            context = context,
            language = language,
            onReady = { allowCoreModelDownload ->
                if (!isAdded) return@requestIfNeeded
                startTtsAfterConfirmation(
                    context,
                    sharedPrefs,
                    baseVoice,
                    language,
                    allowCoreModelDownload,
                )
            },
        )
    }

    private fun startTtsAfterConfirmation(
        context: Context,
        sharedPrefs: android.content.SharedPreferences,
        baseVoice: String,
        language: PocketTtsLanguage,
        allowCoreModelDownload: Boolean,
    ) {
        if (isTtsPlaying || ttsStartJob?.isActive == true) return
        ttsStartJob = viewLifecycleOwner.lifecycleScope.launch {
            val preparing = TtsPreparationDialog(context)
            preparing.show()
            try {
                val voice = VoiceManager(context.applicationContext).resolveVoiceFile(
                    baseVoice,
                    language,
                    preparing.listener,
                    allowCoreModelDownload,
                )
                if (voice == null) {
                    Toast.makeText(context, R.string.tts_generation_failed, Toast.LENGTH_SHORT).show()
                    return@launch
                }

                val tts = ttsManager ?: PocketTtsManager.getInstance(context).also { ttsManager = it }
                preparing.updateProcessing(getString(R.string.tts_loading_voice))
                if (tts.isInitialized() && tts.isEngineReadyFor(language)) {
                    tts.switchVoice(voice)
                } else {
                    // restart() may synchronously copy bundled models out of APK assets
                    // when internal storage is empty; on the main thread that froze the
                    // reader for seconds during first-run preparation.
                    withContext(Dispatchers.Default) { tts.restart(language, voice) }
                    var timeout = 0
                    while (!tts.isInitialized() && timeout < 1_200) {
                        delay(100)
                        timeout++
                    }
                }

                if (!tts.isInitialized()) {
                    Toast.makeText(context, R.string.msg_voice_loading_timed_out, Toast.LENGTH_SHORT).show()
                    return@launch
                }

                beginTtsNarration(sharedPrefs)
            } finally {
                preparing.dismiss()
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun beginTtsNarration(
        sharedPrefs: android.content.SharedPreferences
    ) {
        stopSilentReading()
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val paragraphs = viewModel.paragraphs.value ?: return
        if (paragraphs.isEmpty()) return

        val effectiveRate = VoiceSpeedVariants.parseSpeed(sharedPrefs.getString("tts_speed", null))

        val startIndex = getTtsStartIndex()
        val sentencesToNarrate = paragraphs.subList(startIndex, paragraphs.size)
        
        // Seed the retained queue with exactly the sentences we hand to the engine.
        viewModel.beginNarration(sentencesToNarrate)

        val temp = sharedPrefs.getFloat("tts_temperature", 0.7f)
        val lsdSteps = sharedPrefs.getInt("tts_lsd_steps", 1)

        attachTtsListener()
        ttsNarrationActive = true
        isTtsPlaying = true
        playTtsButton.setImageResource(R.drawable.ic_pause)
        
        val ttsPlayer = PlayerInstance.getTtsPlayer()
        val initiallyQueuedChapters = sentencesToNarrate.mapTo(mutableSetOf()) { it.chapterIndex }
        ttsPlayer.beginReaderNarration(ebookId, initiallyQueuedChapters)
        Log.d("EbookReaderFrag", "startTts: queued chapters ${initiallyQueuedChapters.sorted()}")

        // setEbook must run before castSentences so currentMediaItem.mediaMetadata
        // (used as the per-sentence cast metadata) reflects the active ebook.
        viewModel.ebook.value?.let { ebook ->
            ttsPlayer.setEbook(ebook)
        }
        ttsPlayer.setNarrationRate(effectiveRate)

        if (ttsPlayer.isCasting) {
            ttsPlayer.castSentences(sentencesToNarrate.map { it.text }, temp, lsdSteps)
        } else {
            ttsManager?.narrate(
                sentencesToNarrate.map { it.text },
                temp,
                lsdSteps,
                keepChannelOpen = true
            )
            initiallyQueuedChapters.maxOrNull()?.let(::finishNarrationAtLastChapter)
        }

        viewModel.ebook.value?.let {
            ttsPlayer.onPlayStarted(effectiveRate)
            PlayerInstance.startService()
        }
    }

    private fun attachTtsListener() {
        val snackbar = Snackbar.make(requireView(), "Initializing AI Narration", Snackbar.LENGTH_INDEFINITE)
        if (ttsManager?.isNarrating() == false) snackbar.show()

        ttsManager?.setListener(object : PocketTtsListener {
            override fun onSentenceStarted(text: String, originalText: String) {
                if (snackbar.isShown) snackbar.dismiss()
                lifecycleScope.launch(Dispatchers.Main) {
                    val sentence = viewModel.consumeNarrationSentence(originalText)
                        ?: return@launch
                    viewModel.ensureChapterAfterForNarration(sentence.chapterIndex)
                    highlightAndScrollToSentence(sentence)
                }
            }
            override fun onNarrationComplete() {
                lifecycleScope.launch(Dispatchers.Main) {
                    stopTts()
                }
            }
            override fun onPlaybackStateChanged(isPlaying: Boolean) {
                lifecycleScope.launch(Dispatchers.Main) {
                    isTtsPlaying = isPlaying
                    if (isPlaying) viewModel.recordReadingActivityStarted(ActivityTracker.CHANNEL_EBOOK_TTS)
                    else viewModel.recordReadingActivityStopped(ActivityTracker.CHANNEL_EBOOK_TTS)
                    playTtsButton.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_btn_play)
                    if (isPlaying) activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        })
    }

    private fun getTtsStartIndex(): Int {
        val paragraphs = viewModel.paragraphs.value ?: return 0
        val scrollY = scrollView.scrollY
        val viewportBottom = scrollY + scrollView.height

        // 1. Prefer the visible highlight.
        for (chapter in loadedChapters) {
            for (range in chapter.ranges) {
                val absTvTop = range.textView.top + chapter.container.top
                val spannable = range.textView.text as? android.text.Spannable ?: continue
                val highlightSpans = spannable.getSpans(0, spannable.length, BackgroundColorSpan::class.java)
                if (highlightSpans.isNotEmpty()) {
                    val startInTv = spannable.getSpanStart(highlightSpans[0])
                    val layout = range.textView.layout
                    if (layout != null) {
                        val absHighlightTop = absTvTop + layout.getLineTop(layout.getLineForOffset(startInTv))
                        if (absHighlightTop in scrollY..viewportBottom) {
                            val offsetInChapter = range.startInChapter + startInTv
                            val index = paragraphs.indexOfFirst { paragraph ->
                                paragraph.chapterIndex == chapter.index &&
                                    paragraph.start <= offsetInChapter &&
                                    paragraph.end >= offsetInChapter
                            }
                            if (index != -1) return index
                        }
                    }
                }
            }
        }

        // 2. Fallback: the first sentence at or below the viewport top.
        for (chapter in loadedChapters) {
            if (chapter.container.bottom > scrollY) {
                for (range in chapter.ranges) {
                    val absTvTop = range.textView.top + chapter.container.top
                    if (range.textView.bottom + chapter.container.top > scrollY) {
                        val layout = range.textView.layout ?: continue
                        val relY = (scrollY - absTvTop).coerceAtLeast(0)
                        val charOffsetInTv = layout.getLineStart(layout.getLineForVertical(relY))
                        val offsetInChapter = range.startInChapter + charOffsetInTv
                        val index = paragraphs.indexOfFirst { paragraph ->
                            paragraph.chapterIndex == chapter.index && paragraph.start >= offsetInChapter
                        }
                        if (index != -1) return index
                    }
                }
            }
        }
        val currentChapter = viewModel.currentChapterIndex.value
        return paragraphs.indexOfFirst { it.chapterIndex == currentChapter }.takeIf { it >= 0 } ?: 0
    }

    private fun highlightAndScrollToSentence(sentence: EbookReaderViewModel.SentenceOffset) {
        val foundChapter = loadedChapters.firstOrNull { it.index == sentence.chapterIndex }
            ?: run {
                pendingTtsHighlight = sentence
                requestTtsChapter(sentence.chapterIndex)
                return
            }
        val target = foundChapter.ranges.mapNotNull { range ->
            val predictedStart = sentence.start - range.startInChapter
            val predictedEnd = sentence.end - range.startInChapter
            val resolved = ReaderHighlightResolver.resolve(
                renderedText = range.textView.text.toString(),
                sentenceText = sentence.text,
                predictedStart = predictedStart,
                predictedEndExclusive = predictedEnd
            ) ?: return@mapNotNull null
            HighlightTarget(
                range = range,
                resolved = resolved,
                distanceFromPrediction = kotlin.math.abs(
                    range.startInChapter + resolved.start - sentence.start
                )
            )
        }.minByOrNull { it.distanceFromPrediction } ?: run {
            pendingTtsHighlight = sentence
            return
        }
        pendingTtsHighlight = null

        val foundRange = target.range
        val textView = foundRange.textView
        val startInTv = target.resolved.start
        val endInTv = target.resolved.endExclusive
        val correctedStartInChapter = foundRange.startInChapter + startInTv

        viewModel.saveCurrentPosition(correctedStartInChapter, sentence.chapterIndex)

        for (chapter in loadedChapters) {
            for (range in chapter.ranges) {
                val s = range.textView.text as? android.text.Spannable ?: continue
                val spans = s.getSpans(0, s.length, BackgroundColorSpan::class.java)
                for (span in spans) s.removeSpan(span)
            }
        }

        val spannable = textView.text as? android.text.Spannable ?: return
        spannable.setSpan(BackgroundColorSpan(highlightColor), startInTv, endInTv.coerceAtMost(spannable.length), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        textView.post {
            val layout = textView.layout ?: return@post
            val absTvTop = textView.top + foundChapter.container.top
            val sentenceTop = absTvTop + layout.getLineTop(layout.getLineForOffset(startInTv))
            val lastCharacter = (endInTv.coerceAtMost(spannable.length) - 1).coerceAtLeast(startInTv)
            val sentenceBottom = absTvTop + layout.getLineBottom(layout.getLineForOffset(lastCharacter))
            scrollHighlightIntoViewIfNeeded(sentenceTop, sentenceBottom)
        }
    }

    private fun setupListenReadMode() {
        syncStatusText.visibility = View.VISIBLE
        val audioPlayer = PlayerInstance.getInstance()
        audiobookStateListener.onStateChanged(audioPlayer.state)
        val book = audioPlayer.getCurrentBook()
        val file = audioPlayer.getCurrentFile()
        if (book?.audioBookId == listenReadAudioBookId && file != null) {
            val chapterIndex = book.audioFileList.indexOfFirst {
                it.path == file.path && it.startTimeMs == file.startTimeMs
            }
            if (chapterIndex >= 0) observeSyncChapter(chapterIndex)
        }
        when {
            !listenReadCoordinator.isSupported -> {
                syncStatusText.setText(R.string.listen_read_unsupported)
            }
            listenReadCoordinator.modelsReady || listenReadCoordinator.hasModelDownloadConsent -> {
                scheduleListenRead()
            }
            else -> requestListenReadModelDownload()
        }
    }

    /**
     * Asks before pulling the ~285 MB speech model set, refusing outright when the device has no
     * room for it and naming the cost when the connection is metered. Both are cheaper to learn
     * here than part-way through the download.
     */
    private fun requestListenReadModelDownload() {
        val requiredBytes = listenReadCoordinator.plannedModelBytes
        val availableBytes = StorageSpace.availableBytes(requireContext(), requireContext().filesDir)
        if (requiredBytes > 0 && availableBytes < requiredBytes + LISTEN_READ_STORAGE_HEADROOM_BYTES) {
            syncStatusText.setText(R.string.listen_read_no_match)
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.download_storage_title)
                .setMessage(
                    getString(
                        R.string.download_storage_message,
                        requiredBytes / BYTES_PER_MB,
                        availableBytes / BYTES_PER_MB,
                    )
                )
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }

        syncStatusText.setText(R.string.listen_read_downloading)
        val message = buildString {
            append(getString(R.string.listen_read_model_message))
            if (TtsCoreDownloadConfirmation.isMetered(requireContext())) {
                append("\n\n")
                append(getString(R.string.download_metered_warning))
            }
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.listen_read_model_title)
            .setMessage(message)
            .setPositiveButton(R.string.listen_read_model_download) { _, _ ->
                listenReadCoordinator.grantModelDownloadConsent()
                scheduleListenRead()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                syncStatusText.setText(R.string.listen_read_no_match)
            }
            .setOnCancelListener { syncStatusText.setText(R.string.listen_read_no_match) }
            .show()
    }

    private fun scheduleListenRead() {
        val audioPlayer = PlayerInstance.getInstance()
        val book = audioPlayer.getCurrentBook() ?: return
        if (book.audioBookId != listenReadAudioBookId) return
        val file = audioPlayer.getCurrentFile() ?: return
        val chapterIndex = book.audioFileList.indexOfFirst {
            it.path == file.path && it.startTimeMs == file.startTimeMs
        }
        if (chapterIndex < 0) return
        syncStatusText.setText(
            if (listenReadCoordinator.modelsReady) R.string.listen_read_syncing
            else R.string.listen_read_downloading,
        )
        scheduleListenReadChapter(
            chapterIndex,
            (audioPlayer.getCurrentPosition() * 1_000L).toLong(),
        )
    }

    private fun scheduleListenReadChapter(chapterIndex: Int, positionMs: Long) {
        viewLifecycleOwner.lifecycleScope.launch {
            listenReadCoordinator.scheduleIfLinked(
                listenReadAudioBookId,
                chapterIndex,
                positionMs,
            )
        }
    }

    private fun observeSyncChapter(chapterIndex: Int) {
        if (chapterIndex == syncChapterIndex && syncAlignmentJob?.isActive == true) return
        syncChapterIndex = chapterIndex
        lastSyncPositionMs = null
        lastSyncUpdateElapsedMs = null
        lastDisplayedSyncSentenceStart = null
        lastDisplayedSyncEbookChapterIndex = null
        lastSyncLookupLogKey = null
        lastAlignmentSetLogSignature = null
        syncAlignments = emptyList()
        syncAlignmentJob?.cancel()
        syncStatusJob?.cancel()
        syncAlignmentJob = viewLifecycleOwner.lifecycleScope.launch {
            listenReadRepository.observeAlignments(listenReadAudioBookId, chapterIndex, ebookId)
                .collectLatest { alignments ->
                    syncAlignments = alignments
                    val distinctTargets = alignments.distinctBy {
                        Triple(it.ebookChapterIndex, it.paragraphStart, it.paragraphEnd)
                    }.size
                    val coverageMs = alignments.sumOf { (it.segmentEndMs - it.segmentStartMs).coerceAtLeast(0L) }
                    val signature = "$chapterIndex:${alignments.size}:$distinctTargets:$coverageMs"
                    if (signature != lastAlignmentSetLogSignature) {
                        lastAlignmentSetLogSignature = signature
                        Log.d(
                            LISTEN_READ_LOG_TAG,
                            "reader alignments audioChapter=$chapterIndex segments=${alignments.size} " +
                                "distinctTargets=$distinctTargets coverageMs=$coverageMs",
                        )
                    }
                    if (alignments.isNotEmpty()) {
                        syncStatusText.setText(R.string.listen_read_following)
                        showAlignmentAt(
                            (PlayerInstance.getInstance().getCurrentPosition() * 1_000L).toLong(),
                        )
                    }
                }
        }
        syncStatusJob = viewLifecycleOwner.lifecycleScope.launch {
            listenReadRepository.observeChapterState(listenReadAudioBookId, chapterIndex)
                .collectLatest { progress ->
                    Log.d(
                        LISTEN_READ_LOG_TAG,
                        "reader status chapter=$chapterIndex status=${progress.status} alignments=${syncAlignments.size} error=${progress.message}",
                    )
                    syncStatusText.setText(
                        if (syncAlignments.isNotEmpty()) {
                            R.string.listen_read_following
                        } else when (progress.status) {
                            ListenReadChapterStatus.DOWNLOADING_MODELS -> R.string.listen_read_downloading
                            ListenReadChapterStatus.PENDING,
                            ListenReadChapterStatus.TRANSCRIBING,
                            ListenReadChapterStatus.ALIGNING -> R.string.listen_read_syncing
                            ListenReadChapterStatus.COMPLETE -> if (syncAlignments.isEmpty()) {
                                R.string.listen_read_no_match
                            } else {
                                R.string.listen_read_following
                            }
                            ListenReadChapterStatus.FAILED -> R.string.listen_read_no_match
                        },
                    )
                }
        }
    }

    /**
     * The system can kill the transcription foreground service mid-chapter (observed
     * as "Stop FGS timeout" ~10 min after the app leaves the foreground). Playback
     * itself raises no new schedule event, so playback beyond the last aligned
     * segment re-requests work; the coordinator's gates dedupe while a healthy
     * worker still covers the chapter.
     */
    private fun maybeRescheduleWhenCoverageMissing(chapterIndex: Int, positionMs: Long) {
        // Playback paused means no new position to cover; the worker resumes with
        // playback rather than spinning on a stationary listener.
        if (!PlayerInstance.getInstance().isPlaying()) return
        val newest = syncAlignments.lastOrNull() ?: return
        if (positionMs <= newest.segmentEndMs + LISTEN_READ_COVERAGE_STALE_MS) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastStaleRescheduleElapsedMs < LISTEN_READ_RESCHEDULE_INTERVAL_MS) return
        lastStaleRescheduleElapsedMs = now
        Log.i(LISTEN_READ_LOG_TAG, "coverage missing behind playback chapter=$chapterIndex positionMs=$positionMs")
        scheduleListenReadChapter(chapterIndex, positionMs)
    }

    private fun showAlignmentAt(positionMs: Long) {        if (syncAlignments.isEmpty()) {
            logSyncLookup(positionMs, null)
            return
        }
        val match = ListenReadPlaybackPosition.findCurrentOrPrevious(syncAlignments, positionMs)
        logSyncLookup(positionMs, match)
        // Gaps retain the newest reliable paragraph. This also catches an accepted
        // segment when a delayed progress callback jumps completely over its range.
        if (match == null) return
        if (match == lastSyncAlignment && isAlignmentHighlighted(match, positionMs)) return
        lastSyncAlignment = match
        if (Looper.myLooper() == Looper.getMainLooper()) {
            highlightAndScrollToAlignment(match, positionMs)
        } else {
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
                highlightAndScrollToAlignment(match, positionMs)
            }
        }
    }

    private fun highlightAndScrollToAlignment(
        alignment: ListenReadAlignment,
        positionMs: Long = lastSyncPositionMs ?: alignment.segmentStartMs,
    ) {
        val chapter = loadedChapters.firstOrNull { it.index == alignment.ebookChapterIndex }
            ?: run {
                Log.d(
                    LISTEN_READ_LOG_TAG,
                    "reader highlight pending expected=${alignmentSummary(alignment)} " +
                        "loadedChapters=${loadedChapters.map { it.index }} current=${currentHighlightSummary()}",
                )
                pendingSyncAlignment = alignment
                requestSyncChapter(alignment.ebookChapterIndex)
                return
            }
        val displayRange = displayRangeForAlignment(alignment, chapter, positionMs)
        val overlapping = chapter.ranges.filter {
            it.endInChapter > displayRange.start && it.startInChapter < displayRange.end
        }
        if (overlapping.isEmpty()) {
            Log.w(
                LISTEN_READ_LOG_TAG,
                "reader highlight missing rendered range expected=${alignmentSummary(alignment)} " +
                    "display=${displayRange.start}-${displayRange.end} " +
                    "chapterRanges=${chapter.ranges.map { "${it.startInChapter}-${it.endInChapter}" }} " +
                    "current=${currentHighlightSummary()}",
            )
            pendingSyncAlignment = alignment
            return
        }
        pendingSyncAlignment = null
        for (loaded in loadedChapters) {
            for (range in loaded.ranges) {
                val text = range.textView.text as? android.text.Spannable ?: continue
                text.getSpans(0, text.length, BackgroundColorSpan::class.java).forEach(text::removeSpan)
            }
        }
        overlapping.forEach { range ->
            val text = range.textView.text as? android.text.Spannable ?: return@forEach
            val start = (displayRange.start - range.startInChapter).coerceIn(0, text.length)
            val end = (displayRange.end - range.startInChapter).coerceIn(start, text.length)
            if (end > start) {
                text.setSpan(
                    BackgroundColorSpan(highlightColor),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        viewModel.saveCurrentPosition(
            displayRange.start,
            alignment.ebookChapterIndex,
            markAsCurrentBook = false,
        )
        lastDisplayedSyncSentenceStart = displayRange.start
        lastDisplayedSyncEbookChapterIndex = alignment.ebookChapterIndex
        Log.d(
            LISTEN_READ_LOG_TAG,
            "reader highlight applied expected=${alignmentSummary(alignment)} " +
                "display=${displayRange.start}-${displayRange.end} " +
                "refinementScore=${displayRange.refinementScore?.let { "%.2f".format(it) } ?: "fallback"} " +
                "sentence=${displayRange.sentenceIndex?.let { it + 1 } ?: "all"}/" +
                "${displayRange.sentenceCount ?: "all"} position=$positionMs " +
                "sentenceAudioStart=${displayRange.audioStartMs ?: "fallback"} " +
                "anchor=${displayRange.transcriptAnchor ?: "fallback"} " +
                "said=\"${alignment.transcript.toLogExcerpt()}\" " +
                "expectedText=\"${renderedRangeExcerpt(alignment.ebookChapterIndex, displayRange.start, displayRange.end)}\" " +
                "current=${currentHighlightSummary()}",
        )
        val first = overlapping.first()
        scrollView.post {
            val last = overlapping.last()
            val firstLayout = first.textView.layout ?: return@post
            val lastLayout = last.textView.layout ?: return@post
            val start = (displayRange.start - first.startInChapter)
                .coerceIn(0, first.textView.text.length)
            val endExclusive = (displayRange.end - last.startInChapter)
                .coerceIn(0, last.textView.text.length)
            val lastCharacter = (endExclusive - 1).coerceAtLeast(0)
            val highlightTop = chapter.container.top + first.textView.top +
                firstLayout.getLineTop(firstLayout.getLineForOffset(start))
            val highlightBottom = chapter.container.top + last.textView.top +
                lastLayout.getLineBottom(lastLayout.getLineForOffset(lastCharacter))
            Log.d(
                LISTEN_READ_LOG_TAG,
                "reader highlight audio=${alignment.segmentStartMs}-${alignment.segmentEndMs} " +
                    "ebookChapter=${alignment.ebookChapterIndex} score=${alignment.score}",
            )
            scrollHighlightIntoViewIfNeeded(highlightTop, highlightBottom)
        }
    }

    private fun logSyncLookup(positionMs: Long, match: ListenReadAlignment?) {
        if (!BuildConfig.DEBUG) return
        val bucket = positionMs.coerceAtLeast(0L) / LISTEN_READ_LOOKUP_LOG_INTERVAL_MS
        val key = "$syncChapterIndex:$bucket:${match?.segmentStartMs}:${lastSyncAlignment?.paragraphStart}"
        if (key == lastSyncLookupLogKey) return
        lastSyncLookupLogKey = key
        val previous = syncAlignments.lastOrNull { it.segmentEndMs <= positionMs }
        val next = syncAlignments.firstOrNull { it.segmentStartMs > positionMs }
        Log.d(
            LISTEN_READ_LOG_TAG,
            "reader lookup audioChapter=$syncChapterIndex position=$positionMs " +
                "selected=${match?.let(::alignmentSummary) ?: "none"} " +
                "previous=${previous?.segmentStartMs?.toString() ?: "none"} " +
                "next=${next?.segmentStartMs?.toString() ?: "none"} " +
                "current=${currentHighlightSummary()}",
        )
    }

    private fun alignmentSummary(alignment: ListenReadAlignment): String =
        "audio=${alignment.segmentStartMs}-${alignment.segmentEndMs}," +
            "ebook=${alignment.ebookChapterIndex}:${alignment.paragraphStart}-${alignment.paragraphEnd}," +
            "score=${"%.2f".format(alignment.score)}"

    private fun displayRangeForAlignment(
        alignment: ListenReadAlignment,
        chapter: ChapterBoundary,
        positionMs: Long,
    ): SyncDisplayRange {
        val timeline = sentenceTimelineFor(chapter)
        val timedSentence = ListenReadSentenceTimeline.nextForDisplay(
            timeline = timeline,
            positionMs = positionMs,
            currentSentenceStart = lastDisplayedSyncSentenceStart
                .takeIf { lastDisplayedSyncEbookChapterIndex == chapter.index },
        )
        if (timedSentence != null) {
            val sentenceIndex = timeline.indexOf(timedSentence)
            return SyncDisplayRange(
                start = timedSentence.startInChapter,
                end = timedSentence.endInChapter,
                refinementScore = timedSentence.refinementScore,
                sentenceIndex = sentenceIndex,
                sentenceCount = timeline.size,
                audioStartMs = timedSentence.audioStartMs,
                transcriptAnchor = timedSentence.isTranscriptAnchor,
            )
        }

        val cached = syncRefinementCache
        val refined = if (
            cached?.alignment == alignment && cached.renderGeneration == contentRenderGeneration
        ) {
            cached.refined
        } else {
            ListenReadSentenceRefiner.refine(
                transcript = alignment.transcript,
                confidence = alignment.confidence,
                slices = chapter.ranges.map { range ->
                    ListenReadTextSlice(range.startInChapter, range.textView.text.toString())
                },
                paragraphStart = alignment.paragraphStart,
                paragraphEnd = alignment.paragraphEnd,
            ).also { result ->
                syncRefinementCache = SyncRefinementCache(alignment, contentRenderGeneration, result)
            }
        }
        return if (refined == null) {
            SyncDisplayRange(alignment.paragraphStart, alignment.paragraphEnd, null)
        } else {
            val (sentenceIndex, sentence) = ListenReadSentenceRefiner.sentenceAtPlaybackPosition(
                refined = refined,
                segmentStartMs = alignment.segmentStartMs,
                segmentEndMs = alignment.segmentEndMs,
                positionMs = positionMs,
            )
            SyncDisplayRange(
                start = sentence.startInChapter,
                end = sentence.endInChapter,
                refinementScore = refined.score,
                sentenceIndex = sentenceIndex,
                sentenceCount = refined.sentenceRanges.size,
            )
        }
    }

    private fun sentenceTimelineFor(chapter: ChapterBoundary): List<ListenReadTimedSentence> {
        val cached = syncSentenceTimelineCache
        if (
            cached?.alignments == syncAlignments &&
            cached.ebookChapterIndex == chapter.index &&
            cached.renderGeneration == contentRenderGeneration
        ) {
            return cached.timeline
        }
        val timeline = ListenReadSentenceTimeline.build(
            alignments = syncAlignments,
            slices = chapter.ranges.map { range ->
                ListenReadTextSlice(range.startInChapter, range.textView.text.toString())
            },
            ebookChapterIndex = chapter.index,
        )
        syncSentenceTimelineCache = SyncSentenceTimelineCache(
            alignments = syncAlignments,
            ebookChapterIndex = chapter.index,
            renderGeneration = contentRenderGeneration,
            timeline = timeline,
        )
        Log.d(
            LISTEN_READ_LOG_TAG,
            "reader sentence timeline audioChapter=$syncChapterIndex ebookChapter=${chapter.index} " +
                "sentences=${timeline.size} anchors=${timeline.count(ListenReadTimedSentence::isTranscriptAnchor)} " +
                "first=${timeline.firstOrNull()?.audioStartMs} last=${timeline.lastOrNull()?.audioStartMs}",
        )
        return timeline
    }

    private fun renderedRangeExcerpt(
        chapterIndex: Int,
        startInChapter: Int,
        endInChapter: Int,
    ): String = loadedChapters
        .firstOrNull { it.index == chapterIndex }
        ?.ranges
        ?.asSequence()
        ?.filter { it.endInChapter > startInChapter && it.startInChapter < endInChapter }
        ?.joinToString(" ") { range ->
            val start = (startInChapter - range.startInChapter).coerceIn(0, range.textView.text.length)
            val end = (endInChapter - range.startInChapter).coerceIn(start, range.textView.text.length)
            range.textView.text.substring(start, end)
        }
        ?.toLogExcerpt()
        .orEmpty()

    private fun currentHighlightSummary(): String {
        for (chapter in loadedChapters) {
            for (range in chapter.ranges) {
                val text = range.textView.text as? android.text.Spannable ?: continue
                val span = text.getSpans(0, text.length, BackgroundColorSpan::class.java).firstOrNull() ?: continue
                val start = text.getSpanStart(span).coerceAtLeast(0)
                val end = text.getSpanEnd(span).coerceIn(start, text.length)
                return "ebook=${chapter.index}:${range.startInChapter + start}-${range.startInChapter + end}," +
                    "text=\"${text.substring(start, end).toLogExcerpt()}\""
            }
        }
        return "none"
    }

    private fun String.toLogExcerpt(): String = replace(Regex("\\s+"), " ")
        .replace('"', '\'')
        .trim()
        .take(LISTEN_READ_LOG_EXCERPT_CHARS)

    private fun isAlignmentHighlighted(
        alignment: ListenReadAlignment,
        positionMs: Long = lastSyncPositionMs ?: alignment.segmentStartMs,
    ): Boolean {
        val chapter = loadedChapters.firstOrNull { it.index == alignment.ebookChapterIndex } ?: return false
        val displayRange = displayRangeForAlignment(alignment, chapter, positionMs)
        val overlapping = chapter.ranges.filter {
            it.endInChapter > displayRange.start && it.startInChapter < displayRange.end
        }
        if (overlapping.isEmpty()) return false
        return overlapping.all { range ->
            val text = range.textView.text as? android.text.Spannable ?: return@all false
            val expectedStart = (displayRange.start - range.startInChapter).coerceIn(0, text.length)
            val expectedEnd = (displayRange.end - range.startInChapter).coerceIn(expectedStart, text.length)
            expectedEnd > expectedStart && text
                .getSpans(expectedStart, expectedEnd, BackgroundColorSpan::class.java)
                .any { span -> text.getSpanStart(span) <= expectedStart && text.getSpanEnd(span) >= expectedEnd }
        }
    }

    private fun scrollHighlightIntoViewIfNeeded(highlightTop: Int, highlightBottom: Int) {
        val currentY = scrollView.scrollY
        val targetY = ReaderHighlightScrollPolicy.targetScrollY(
            currentScrollY = currentY,
            viewportTop = currentY + scrollView.paddingTop,
            viewportBottom = currentY + scrollView.height - scrollView.paddingBottom,
            highlightTop = highlightTop,
            highlightBottom = highlightBottom,
        ) ?: return
        if (DeviceUtils.isEinkDevice() || isListenReadMode) scrollView.scrollTo(0, targetY)
        else scrollView.smoothScrollTo(0, targetY)
    }

    /**
     * Extend the existing reader window toward a synchronized chapter. Replacing
     * the whole window here used to race the normal append/prepend observers,
     * strand their loading flags, and occasionally render the wrong chapter.
     */
    private fun requestSyncChapter(chapterIndex: Int) {
        val chapterCount = viewModel.chapters.value?.size ?: return
        if (chapterIndex !in 0 until chapterCount || loadedChapters.isEmpty()) return
        val lowest = loadedChapters.first().index
        val highest = loadedChapters.last().index
        when {
            chapterIndex < lowest && !isLoadingPrevious -> {
                isLoadingPrevious = true
                viewModel.prevChapter(prepend = true)
            }
            chapterIndex > highest && !isLoadingNext -> {
                isLoadingNext = true
                viewModel.nextChapter(append = true, tag = "listenReadAlignment")
            }
        }
    }

    private fun requestTtsChapter(chapterIndex: Int) {
        val chapterCount = viewModel.chapters.value?.size ?: return
        if (chapterIndex !in 0 until chapterCount) return
        if (pendingTtsChapterLoadIndex == chapterIndex) return
        pendingTtsChapterLoadIndex = chapterIndex
        viewModel.restoreChapterWindow(chapterIndex)
    }

    @OptIn(UnstableApi::class)
    private fun stopTts() {
        viewModel.recordReadingActivityStopped(ActivityTracker.CHANNEL_EBOOK_TTS)
        ttsStartJob?.cancel()
        ttsStartJob = null
        ttsManager?.stop()
        PlayerInstance.getTtsPlayer().let { ttsPlayer ->
            ttsPlayer.endReaderNarration(ebookId)
            ttsPlayer.stop()
        }
        ttsNarrationActive = false
        isTtsPlaying = false
        viewModel.clearNarration()
        pendingTtsHighlight = null
        pendingTtsChapterLoadIndex = null
        playTtsButton.setImageResource(R.drawable.ic_btn_play)
        activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun refreshTtsVoice() {
        val tts = ttsManager ?: return
        if (!tts.isNarrating()) return

        val sharedPrefs = requireContext().getSharedPreferences(
            getString(R.string.preferences_open_books),
            Context.MODE_PRIVATE
        )
        val baseVoice = sharedPrefs.getString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
            ?: VoiceCatalog.DEFAULT_VOICE_NAME
        val languageCode = sharedPrefs.getString("tts_language", "en-US") ?: "en-US"
        val temp = sharedPrefs.getFloat("tts_temperature", 0.7f)
        val lsdSteps = sharedPrefs.getInt("tts_lsd_steps", 1)

        lifecycleScope.launch {
            val voice = VoiceManager(requireContext().applicationContext).resolveVoiceFile(
                baseVoice,
                PocketTtsLanguage.fromCode(languageCode)
            ) ?: return@launch

            // 1. Prevent engine from closing channel while we swap
            tts.prepareForSeamlessSwitch()

            // 2. Find out what's currently in the hardware buffer
            val inHardwareBuffer = tts.getSentencesInHardwareBuffer()

            // 3. Flush the synthesis queue (sentences that haven't reached hardware)
            // This also cancels the current synthesis job, releasing the engine lock.
            tts.flushPending()

            // 4. Hot-swap the voice in the engine
            withContext(Dispatchers.Default) {
                tts.switchVoice(voice)
            }
            PlayerInstance.getTtsPlayer().setNarrationRate(
                VoiceSpeedVariants.parseSpeed(sharedPrefs.getString("tts_speed", null))
            )

            // 5. Re-enqueue all future sentences that aren't already in hardware.
            // The retained ViewModel keeps this queue stable across rotation.
            val toReenqueue = viewModel.pendingNarrationSentences()
                .filter { it.text !in inHardwareBuffer }
            if (toReenqueue.isNotEmpty()) {
                Log.d("EbookReaderFrag", "Re-enqueuing ${toReenqueue.size} sentences for seamless voice switch.")
                tts.enqueue(toReenqueue.map { it.text }, temp, lsdSteps)
            }

            // 6. Release the hold
            tts.finalizeSeamlessSwitch()
        }
    }

    private fun applyReaderSettings() {
        val sharedPrefs = requireContext().getSharedPreferences("reader_prefs", Context.MODE_PRIVATE)
        val fontSize = sharedPrefs.getFloat("font_size", 21f)
        val lineSpacing = sharedPrefs.getFloat("line_spacing", 1.2f)
        val theme = sharedPrefs.getString("reader_theme", "light")

        loadedChapters.forEach { chapter ->
            chapter.ranges.forEach { range ->
                range.textView.textSize = fontSize
                range.textView.setLineSpacing(0f, lineSpacing)
            }
        }

        val barColor: Int
        val iconTint: Int
        val titleColor: Int

        when (theme) {
            "sepia" -> {
                val bgColor = "#F4ECD8".toColorInt()
                val textColor = "#5B4636".toColorInt()
                readerContainer.setBackgroundColor(bgColor)
                bottomMask.setBackgroundColor(bgColor)
                loadedChapters.forEach { it.ranges.forEach { r -> r.textView.setTextColor(textColor) } }
                barColor = "#E6F4EBD8".toColorInt()
                iconTint = "#5B4636".toColorInt()
                titleColor = "#5B4636".toColorInt()
                highlightColor = "#E3D1A3".toColorInt()
            }
            "dark" -> {
                val bgColor = "#121212".toColorInt()
                val textColor = "#E0E0E0".toColorInt()
                readerContainer.setBackgroundColor(bgColor)
                bottomMask.setBackgroundColor(bgColor)
                loadedChapters.forEach { it.ranges.forEach { r -> r.textView.setTextColor(textColor) } }
                barColor = "#E6222222".toColorInt()
                iconTint = "#FFFFFF".toColorInt()
                titleColor = "#FFFFFF".toColorInt()
                highlightColor = "#3E4A59".toColorInt()
            }
            else -> {
                val bgColor = "#FFFFFF".toColorInt()
                val textColor = "#0F1E53".toColorInt()
                readerContainer.setBackgroundColor(bgColor)
                bottomMask.setBackgroundColor(bgColor)
                loadedChapters.forEach { it.ranges.forEach { r -> r.textView.setTextColor(textColor) } }
                barColor = "#E6FFFFFF".toColorInt()
                iconTint = "#0F1E53".toColorInt()
                titleColor = "#0F1E53".toColorInt()
                highlightColor = "#ADD8E6".toColorInt()
            }
        }
        topBar.setBackgroundColor(barColor)
        bottomBar.setBackgroundColor(barColor)
        view?.findViewById<TextView>(R.id.reader_book_title_top)?.setTextColor(titleColor)
        chapterProgressText.setTextColor(titleColor)
        syncStatusText.setTextColor(titleColor)
        listOf(R.id.btn_reader_back, R.id.btn_reader_chapters, R.id.btn_prev_chapter, R.id.btn_next_chapter, R.id.btn_reader_settings).forEach { id ->
            view?.findViewById<ImageButton>(id)?.imageTintList = ColorStateList.valueOf(iconTint)
        }
    }

    @OptIn(UnstableApi::class)
    override fun onSettingsChanged() {
        applyReaderSettings()
    }

    fun handleVolumeKeys(keyCode: Int): Boolean {
        val sharedPrefs = requireContext().getSharedPreferences("reader_prefs", Context.MODE_PRIVATE)
        val useVolumeKeys = sharedPrefs.getBoolean("use_volume_keys", false)

        if (!useVolumeKeys || isTtsPlaying) return false
        markReadingInteraction()

        val currentY = scrollView.scrollY
        val vh = scrollView.height - scrollView.paddingTop - scrollView.paddingBottom

        val targetY = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                val bottomY = currentY + vh
                // Find the line that is at the very bottom edge of the viewport
                // We use -1 to ensure we hit a line that is actually (even partially) visible
                val lineTop = getElementTopAtY(bottomY - 1) ?: (currentY + vh - 48)
                // Ensure we actually move forward
                if (lineTop <= currentY) currentY + vh - 48 else lineTop
            }
            KeyEvent.KEYCODE_VOLUME_UP -> {
                // Find the line that is currently at the very top edge
                val topLineBottom = getElementBottomAtY(currentY + 1) ?: currentY
                // Place that line's bottom at the bottom of the new screen
                val potentialTarget = topLineBottom - vh
                // Snap the new top to a line boundary
                val snapped = getElementTopAtY(potentialTarget + 1) ?: potentialTarget
                // Ensure we actually move backward
                if (snapped >= currentY) (currentY - vh + 48).coerceAtLeast(0) else snapped
            }
            else -> return false
        }

        val isEink = DeviceUtils.isEinkDevice()
        if (isEink) scrollView.scrollTo(0, targetY)
        else scrollView.smoothScrollTo(0, targetY)
        
        return true
    }

    private fun getElementTopAtY(y: Int): Int? {
        for (chapter in loadedChapters) {
            val container = chapter.container
            val cTop = container.top
            if (y >= cTop && y <= container.bottom) {
                val layoutContainer = container as? LinearLayout ?: continue
                for (i in 0 until layoutContainer.childCount) {
                    val child = layoutContainer.getChildAt(i)
                    val childTop = cTop + child.top
                    val childBottom = childTop + child.height
                    if (y >= childTop && y < childBottom) {
                        if (child is TextView) {
                            val layout = child.layout ?: return childTop
                            val relY = (y - childTop).coerceIn(0, child.height - 1)
                            val line = layout.getLineForVertical(relY)
                            return childTop + layout.getLineTop(line)
                        }
                        return childTop
                    }
                }
            }
        }
        return null
    }

    private fun getElementBottomAtY(y: Int): Int? {
        for (chapter in loadedChapters) {
            val container = chapter.container
            val cTop = container.top
            if (y >= cTop && y <= container.bottom) {
                val layoutContainer = container as? LinearLayout ?: continue
                for (i in 0 until layoutContainer.childCount) {
                    val child = layoutContainer.getChildAt(i)
                    val childTop = cTop + child.top
                    val childBottom = childTop + child.height
                    if (y >= childTop && y < childBottom) {
                        if (child is TextView) {
                            val layout = child.layout ?: return childBottom
                            val relY = (y - childTop).coerceIn(0, child.height - 1)
                            val line = layout.getLineForVertical(relY)
                            return childTop + layout.getLineBottom(line)
                        }
                        return childBottom
                    }
                }
            }
        }
        return null
    }

    override fun onVoiceChanged() {
        if (isListenReadMode) return
        refreshTtsVoice()
    }

    override fun onRestartNarration() {
        if (isListenReadMode) return
        isTtsPlaying = false
        startTts()
    }

    override fun onChapterSelected(index: Int) {
        markReadingInteraction()
        // Rebuild the sliding window around the selected logical chapter. Scrolling
        // directly to an already-loaded neighbor races with an in-flight prepend or
        // append and can leave the viewport in blank space until the user scrolls.
        pendingSelectedChapterIndex = index
        viewModel.loadChapter(index, preloadNeighbors = false)
    }

    @OptIn(UnstableApi::class)
    override fun onDestroyView() {
        stopSilentReading()
        ttsStartJob?.cancel()
        ttsStartJob = null
        super.onDestroyView()
        if (!isListenReadMode) {
            PlayerInstance.getTtsPlayer().removeListener(ttsPlayerListener)
            ttsManager?.setListener(null)
        }
        syncAlignmentJob?.cancel()
        syncStatusJob?.cancel()
        PlayerInstance.getInstance().removePlayListener(audiobookPlayListener)
        PlayerInstance.getInstance().removeStateListener(audiobookStateListener)
        setImmersiveMode(false)
        // MainActivity remains edge-to-edge after leaving the reader; its root inset
        // listener restores safe padding for ordinary screens.
        activity?.window?.let { window -> WindowCompat.setDecorFitsSystemWindows(window, false) }
    }

    override fun onResume() {
        super.onResume()
        readerIsResumed = true
        if (isListenReadMode) {
            PlayerInstance.getInstance().addPlayListener(audiobookPlayListener)
            PlayerInstance.getInstance().addStateListener(audiobookStateListener)
        } else {
            markReadingInteraction()
        }
    }

    override fun onPause() {
        readerIsResumed = false
        stopSilentReading()
        if (!isListenReadMode) viewModel.recordPausedProgress(latestBookProgress)
        if (isListenReadMode) {
            PlayerInstance.getInstance().removePlayListener(audiobookPlayListener)
            PlayerInstance.getInstance().removeStateListener(audiobookStateListener)
        }
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Backing out of the reader stops transcription only when playback is not
        // keeping it alive for backgrounded listening; a rotation recreates this
        // fragment immediately, so its worker keeps running either way.
        if (isListenReadMode && activity?.isChangingConfigurations != true) {
            if (
                listenReadCoordinator.endReaderSession(listenReadAudioBookId) &&
                !ListenReadCoordinator.playbackCovers(listenReadAudioBookId)
            ) {
                listenReadCoordinator.cancelScheduledWork()
            }
        }
    }

    private fun markReadingInteraction() {
        if (
            !readerIsResumed ||
            isListenReadMode ||
            !readerContentReady ||
            ttsNarrationActive ||
            isTtsPlaying ||
            ttsStartJob?.isActive == true ||
            ebookId < 0
        ) return

        activityTracker.start(
            ActivityTracker.CHANNEL_EBOOK_READING,
            ActivityTypes.EBOOK_READING,
            ebookId.toLong(),
            1f
        )
        viewModel.recordReadingActivityStarted(ActivityTracker.CHANNEL_EBOOK_READING)
        readingIdleJob?.cancel()
        readingIdleJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(ActivityTracker.READING_IDLE_TIMEOUT_MS)
            activityTracker.stop(ActivityTracker.CHANNEL_EBOOK_READING)
            viewModel.recordReadingActivityStopped(ActivityTracker.CHANNEL_EBOOK_READING)
            readingIdleJob = null
        }
    }

    private fun stopSilentReading() {
        readingIdleJob?.cancel()
        readingIdleJob = null
        if (isListenReadMode) return
        activityTracker.stop(ActivityTracker.CHANNEL_EBOOK_READING)
        viewModel.recordReadingActivityStopped(ActivityTracker.CHANNEL_EBOOK_READING)
    }
}
