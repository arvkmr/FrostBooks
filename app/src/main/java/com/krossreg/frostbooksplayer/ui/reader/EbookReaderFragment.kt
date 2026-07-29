package com.krossreg.frostbooksplayer.ui.reader

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.SpannableStringBuilder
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
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.krossreg.frostbooksplayer.core.Chapter
import com.krossreg.frostbooksplayer.widget.WidgetUpdater
import android.graphics.BitmapFactory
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
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.EpubParser
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import com.krossreg.frostbooksplayer.core.voice.VoiceManager
import com.krossreg.frostbooksplayer.core.voice.VoiceSpeedVariants
import com.krossreg.frostbooksplayer.utils.DeviceUtils
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.ActivityTypes
import com.krossreg.frostbooksplayer.core.statistics.ActivityTracker
import com.krossreg.frostbooksplayer.core.narration.NarrationCoordinator
import com.krossreg.frostbooksplayer.core.narration.NarrationPreferences
import com.krossreg.frostbooksplayer.core.narration.NeuTtsReaderNarrationEngine
import com.krossreg.frostbooksplayer.core.narration.ReaderNarrationEngineChoice
import com.krossreg.frostbooksplayer.core.narration.ReaderNarrationListener
import com.krossreg.frostbooksplayer.core.narration.ReaderNarrationSegment
import com.krossreg.frostbooksplayer.ui.reader.ReaderSettingsBottomSheet
import com.krossreg.frostbooksplayer.ui.TtsPreparationDialog
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

@AndroidEntryPoint
class EbookReaderFragment : Fragment(), ReaderSettingsListener, ChapterSelectionListener {

    private var ebookId: Int = -1
    private val viewModel: EbookReaderViewModel by viewModels()
    private var ttsManager: PocketTtsManager? = null
    private lateinit var neuTtsReader: NeuTtsReaderNarrationEngine
    private lateinit var narrationCoordinator: NarrationCoordinator
    private var activeNarrationEngine = ReaderNarrationEngineChoice.POCKET_TTS
    private var isTtsPlaying = false
    private var ttsNarrationActive = false
    private var ttsStartJob: Job? = null
    private val activityTracker by lazy { ActivityTracker.get(requireContext().applicationContext) }
    private var readingIdleJob: Job? = null
    private var readerIsResumed = false
    private var readerContentReady = false
    private var latestBookProgress: Float? = null

    private var pendingTtsHighlight: EbookReaderViewModel.SentenceOffset? = null
    private var pendingTtsChapterLoadIndex: Int? = null
    private var contentRenderGeneration: Int = 0

    private val neuTtsListener = object : ReaderNarrationListener {
        override fun onSegmentStarted(segment: ReaderNarrationSegment) {
            view?.post {
                val sentence = EbookReaderViewModel.SentenceOffset(
                    text = segment.text,
                    chapterIndex = segment.chapterIndex,
                    start = segment.start,
                    end = segment.end,
                )
                viewModel.ensureChapterAfterForNarration(segment.chapterIndex)
                highlightAndScrollToSentence(sentence)
            }
        }

        override fun onNarrationComplete() {
            view?.post { stopTts() }
        }

        override fun onPlaybackStateChanged(isPlaying: Boolean) {
            view?.post {
                isTtsPlaying = isPlaying
                if (isPlaying) viewModel.recordReadingActivityStarted(ActivityTracker.CHANNEL_EBOOK_TTS)
                else viewModel.recordReadingActivityStopped(ActivityTracker.CHANNEL_EBOOK_TTS)
                playTtsButton.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_btn_play)
            }
        }

        override fun onFailure(message: String) {
            view?.post {
                Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
                stopTts()
            }
        }
    }

    private lateinit var readerTextView: TextView
    private lateinit var readerContentLayout: LinearLayout
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var playTtsButton: ImageButton
    private lateinit var readerContainer: View
    private lateinit var scrollView: NestedScrollView
    private lateinit var progressBar: ProgressBar
    private lateinit var chapterProgressText: TextView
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
                if (activeNarrationEngine == ReaderNarrationEngineChoice.NEU_TTS && neuTtsReader.isNarrating) {
                    neuTtsReader.pause()
                } else if (isTtsPlaying || ttsStartJob?.isActive == true) {
                    stopTts()
                }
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ebookId = arguments?.getInt("ebook_id") ?: -1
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
        ttsManager = PocketTtsManager.getInstance(requireContext())
        neuTtsReader = NeuTtsReaderNarrationEngine.getInstance(requireContext())
        narrationCoordinator = NarrationCoordinator.getInstance(requireContext())
        val ttsPlayer = PlayerInstance.getTtsPlayer()
        if (neuTtsReader.isNarrating && ttsPlayer.isReaderNarrationFor(ebookId)) {
            activeNarrationEngine = ReaderNarrationEngineChoice.NEU_TTS
            isTtsPlaying = neuTtsReader.isPlaying
            ttsNarrationActive = true
            playTtsButton.setImageResource(if (isTtsPlaying) R.drawable.ic_pause else R.drawable.ic_btn_play)
            attachNeuTtsListener()
        } else if (ttsManager?.isNarrating() == true && ttsPlayer.isReaderNarrationFor(ebookId)) {
            activeNarrationEngine = ReaderNarrationEngineChoice.POCKET_TTS
            ttsNarrationActive = true
            isTtsPlaying = ttsManager?.isPlaying() ?: false
            playTtsButton.setImageResource(if (isTtsPlaying) R.drawable.ic_pause else R.drawable.ic_btn_play)
            attachTtsListener()
        }

        setupWindowInsets()
        viewModel.loadEbook(ebookId)
        // Refresh the widget so it immediately reflects the opened ebook as the
        // most-recently-active item. Without this the widget stays frozen on the
        // last audiobook until the next audiobook/TTS play-state change.
        // Brief delay gives the DB lastActivity write time to land.
        viewLifecycleOwner.lifecycleScope.launch {
            delay(300)
            try { WidgetUpdater.pushPlayingState(requireContext().applicationContext) }
            catch (_: Exception) {}
        }
        setupViewModelObservers()
        setupListeners()
        applyReaderSettings()
        setImmersiveMode(true)
        setupInfiniteScroll()
        PlayerInstance.getTtsPlayer().addListener(ttsPlayerListener)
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
            if ((ttsNarrationActive || (activeNarrationEngine == ReaderNarrationEngineChoice.NEU_TTS && neuTtsReader.isNarrating)) && event != null) {
                val ttsPlayer = PlayerInstance.getTtsPlayer()
                if (
                    event.sentences.isNotEmpty() &&
                    ttsPlayer.claimReaderNarrationChapter(ebookId, event.chapterIndex)
                ) {
                    Log.d("EbookReaderFrag", "Enqueuing new chapter ${event.chapterIndex}. Sentences: ${event.sentences.size}")

                    if (activeNarrationEngine == ReaderNarrationEngineChoice.NEU_TTS && !ttsPlayer.isCasting) {
                        val automaticDialogueEmotion = NarrationPreferences.automaticDialogueEmotion(requireContext())
                        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
                            val prepared = narrationCoordinator.prepare(
                                sentences = event.sentences,
                                automaticDialogueEmotion = automaticDialogueEmotion,
                            )
                            neuTtsReader.enqueue(prepared)
                            finishNarrationAtLastChapter(event.chapterIndex)
                        }
                    } else {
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
                        finishNarrationAtLastChapter(event.chapterIndex)
                    }
                } else {
                    Log.d("EbookReaderFrag", "Skipping chapter ${event.chapterIndex}; it is empty, already queued, or belongs to another narration session")
                }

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
                        val bitmap = BitmapFactory.decodeByteArray(imageData, 0, imageData.size)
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
        val fontSize = sharedPrefs.getFloat("font_size", 18f)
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

        playTtsButton.setOnClickListener { toggleTts() }

        // Reader cast control is temporarily disabled.

        view?.findViewById<View>(R.id.btn_prev_chapter)?.setOnClickListener {
            markReadingInteraction()
            viewModel.loadChapter((viewModel.currentChapterIndex.value ?: 0) - 1)
        }

        view?.findViewById<View>(R.id.btn_next_chapter)?.setOnClickListener {
            markReadingInteraction()
            viewModel.loadChapter((viewModel.currentChapterIndex.value ?: 0) + 1)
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
                            viewModel.updateProgress(bookProgress, chapterRelativeOffset, chapterIndex)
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
        window.navigationBarColor = Color.TRANSPARENT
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
        if (activeNarrationEngine == ReaderNarrationEngineChoice.NEU_TTS && neuTtsReader.isNarrating) {
            val player = PlayerInstance.getTtsPlayer()
            if (neuTtsReader.isPlaying) player.pause() else player.play()
            markReadingInteraction()
            return
        }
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
            if (activeNarrationEngine == ReaderNarrationEngineChoice.NEU_TTS) neuTtsReader.finishNarration()
            else ttsManager?.finishNarration()
        }
    }

    @OptIn(UnstableApi::class)
    private fun startTts() {
        val ttsPlayer = PlayerInstance.getTtsPlayer()
        if (neuTtsReader.isNarrating && ttsPlayer.isReaderNarrationFor(ebookId)) {
            neuTtsReader.resume()
            return
        }
        if (neuTtsReader.isNarrating) neuTtsReader.stop()
        if (isTtsPlaying || ttsStartJob?.isActive == true) return
        stopSilentReading()

        val context = requireContext()
        val sharedPrefs = context.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val selectedEngine = if (ttsPlayer.isCasting) {
            ReaderNarrationEngineChoice.POCKET_TTS
        } else {
            NarrationPreferences.engine(context)
        }
        activeNarrationEngine = selectedEngine
        if (selectedEngine == ReaderNarrationEngineChoice.NEU_TTS) {
            startNeuTtsNarration(context)
            return
        }
        val languageCode = sharedPrefs.getString("tts_language", "en-US") ?: "en-US"
        val baseVoice = sharedPrefs.getString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
            ?: VoiceCatalog.DEFAULT_VOICE_NAME
        val speed = sharedPrefs.getString("tts_speed", "normal") ?: "normal"
        val language = PocketTtsLanguage.fromCode(languageCode)

        ttsStartJob = viewLifecycleOwner.lifecycleScope.launch {
            val preparing = TtsPreparationDialog(context)
            preparing.show()
            try {
                val voice = VoiceManager(context.applicationContext).resolveSpeedVariant(
                    baseVoice,
                    speed,
                    language,
                    preparing.listener,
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
                    tts.restart(language, voice)
                    var timeout = 0
                    while (!tts.isInitialized() && timeout < 1_200) {
                        delay(100)
                        timeout++
                    }
                }

                if (!tts.isInitialized()) {
                    Toast.makeText(context, "Voice loading timed out", Toast.LENGTH_SHORT).show()
                    return@launch
                }

                beginTtsNarration(
                    sharedPrefs,
                    VoiceSpeedVariants.multiplierForFileName(voice)
                )
            } finally {
                preparing.dismiss()
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun startNeuTtsNarration(
        context: Context,
    ) {
        ttsStartJob = viewLifecycleOwner.lifecycleScope.launch {
            val preparing = TtsPreparationDialog(context)
            preparing.show()
            try {
                val paragraphs = viewModel.paragraphs.value.orEmpty()
                if (paragraphs.isEmpty()) return@launch
                val startAt = paragraphs.getOrNull(getTtsStartIndex())
                preparing.updateProcessing("Detecting dialogue and tagging emotion…")
                val segments = withContext(Dispatchers.Default) {
                    narrationCoordinator.prepare(
                        sentences = paragraphs,
                        startAt = startAt,
                        automaticDialogueEmotion = NarrationPreferences.automaticDialogueEmotion(context),
                    ) { completed, total ->
                        preparing.updateProcessing("Tagging dialogue emotion: $completed / $total")
                    }
                }
                if (segments.isEmpty()) {
                    Toast.makeText(context, "No speakable NeuTTS segments were found", Toast.LENGTH_SHORT).show()
                    return@launch
                }

                preparing.updateProcessing("Loading NeuTTS and buffering audio…")
                attachNeuTtsListener()
                ttsNarrationActive = true
                isTtsPlaying = true
                playTtsButton.setImageResource(R.drawable.ic_pause)
                activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

                val ttsPlayer = PlayerInstance.getTtsPlayer()
                val initiallyQueuedChapters = segments.mapTo(mutableSetOf()) { it.chapterIndex }
                ttsPlayer.beginReaderNarration(ebookId, initiallyQueuedChapters)
                viewModel.ebook.value?.let(ttsPlayer::setEbook)
                ttsPlayer.setNarrationRate(1f)
                neuTtsReader.start(segments, NarrationPreferences.speaker(context))
                initiallyQueuedChapters.maxOrNull()?.let(::finishNarrationAtLastChapter)
                viewModel.ebook.value?.let {
                    ttsPlayer.onPlayStarted(1f)
                    PlayerInstance.startService()
                }
            } catch (_: CancellationException) {
                // The reader was closed or narration was stopped during preparation.
            } catch (error: Throwable) {
                ttsNarrationActive = false
                isTtsPlaying = false
                playTtsButton.setImageResource(R.drawable.ic_btn_play)
                Toast.makeText(context, error.message ?: "NeuTTS narration failed", Toast.LENGTH_LONG).show()
            } finally {
                preparing.dismiss()
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun beginTtsNarration(
        sharedPrefs: android.content.SharedPreferences,
        effectiveRate: Float
    ) {
        activeNarrationEngine = ReaderNarrationEngineChoice.POCKET_TTS
        stopSilentReading()
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val paragraphs = viewModel.paragraphs.value ?: return
        if (paragraphs.isEmpty()) return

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

    private fun attachNeuTtsListener() {
        neuTtsReader.removeListener(neuTtsListener)
        neuTtsReader.addListener(neuTtsListener)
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
            val sentenceBottom = absTvTop + layout.getLineBottom(layout.getLineForOffset(endInTv.coerceAtMost(spannable.length)))

            val sy = scrollView.scrollY
            val sh = scrollView.height
            if (sentenceBottom > (sy + sh) || sentenceTop < sy) {
                if (DeviceUtils.isEinkDevice()) scrollView.scrollTo(0, sentenceTop)
                else scrollView.smoothScrollTo(0, sentenceTop)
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
        if (::neuTtsReader.isInitialized) neuTtsReader.stop()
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
        if (activeNarrationEngine == ReaderNarrationEngineChoice.NEU_TTS) return
        val tts = ttsManager ?: return
        if (!tts.isNarrating()) return

        val sharedPrefs = requireContext().getSharedPreferences(
            getString(R.string.preferences_open_books),
            Context.MODE_PRIVATE
        )
        val baseVoice = sharedPrefs.getString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
            ?: VoiceCatalog.DEFAULT_VOICE_NAME
        val speed = sharedPrefs.getString("tts_speed", "normal") ?: "normal"
        val languageCode = sharedPrefs.getString("tts_language", "en-US") ?: "en-US"
        val temp = sharedPrefs.getFloat("tts_temperature", 0.7f)
        val lsdSteps = sharedPrefs.getInt("tts_lsd_steps", 1)

        lifecycleScope.launch {
            val voice = VoiceManager(requireContext().applicationContext).resolveSpeedVariant(
                baseVoice,
                speed,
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
                VoiceSpeedVariants.multiplierForFileName(voice)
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
        val fontSize = sharedPrefs.getFloat("font_size", 18f)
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
        refreshTtsVoice()
    }

    override fun onRestartNarration() {
        stopTts()
        startTts()
    }

    override fun onNarrationSettingsChanged() {
        if (ttsNarrationActive || isTtsPlaying || ttsStartJob?.isActive == true) {
            stopTts()
            startTts()
        }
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
        PlayerInstance.getTtsPlayer().removeListener(ttsPlayerListener)
        ttsManager?.setListener(null)
        if (::neuTtsReader.isInitialized) neuTtsReader.removeListener(neuTtsListener)
        setImmersiveMode(false)
        activity?.window?.let { window -> WindowCompat.setDecorFitsSystemWindows(window, true) }
    }

    override fun onResume() {
        super.onResume()
        readerIsResumed = true
        markReadingInteraction()
    }

    override fun onPause() {
        readerIsResumed = false
        stopSilentReading()
        viewModel.recordPausedProgress(latestBookProgress)
        super.onPause()
    }

    private fun markReadingInteraction() {
        if (
            !readerIsResumed ||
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
        activityTracker.stop(ActivityTracker.CHANNEL_EBOOK_READING)
        viewModel.recordReadingActivityStopped(ActivityTracker.CHANNEL_EBOOK_READING)
    }
}
