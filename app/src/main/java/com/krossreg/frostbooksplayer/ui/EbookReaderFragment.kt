package com.krossreg.frostbooksplayer.ui

import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.snackbar.Snackbar
import androidx.core.graphics.toColorInt
import androidx.core.text.PrecomputedTextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.example.pocket_tts_engine.PocketTtsListener
import com.example.pocket_tts_engine.PocketTtsManager
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.EpubParser
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

class EbookReaderFragment : Fragment() {

    private var ebookId: Int = -1
    private lateinit var viewModel: EbookReaderViewModel
    private var ttsManager: PocketTtsManager? = null
    private var isTtsPlaying = false
    private var lastHighlightCharOffset = 0

    private lateinit var readerTextView: TextView
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var playTtsButton: ImageButton
    private lateinit var readerContainer: View
    private lateinit var scrollView: androidx.core.widget.NestedScrollView
    private lateinit var progressBar: android.widget.ProgressBar

    private var highlightColor: Int = "#ADD8E6".toColorInt()

    private data class ChapterBoundary(val index: Int, var startY: Int)
    private val loadedChapters = mutableListOf<ChapterBoundary>()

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

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupViews(view)
        setupWindowInsets()
        setupViewModel()
        setupListeners()
        applyReaderSettings()
        setImmersiveMode(true)
        setupInfiniteScroll()
    }

    private fun setupViews(view: View) {
        readerTextView = view.findViewById(R.id.reader_text_view)
        topBar = view.findViewById(R.id.reader_top_bar)
        bottomBar = view.findViewById(R.id.reader_bottom_bar)
        playTtsButton = view.findViewById(R.id.btn_play_tts)
        readerContainer = view.findViewById(R.id.reader_container)
        scrollView = view.findViewById(R.id.reader_scroll_view)
        progressBar = view.findViewById(R.id.reader_progress_bar)
    }

    private fun setupWindowInsets() {
        val density = resources.displayMetrics.density
        val padding16dp = (16 * density).toInt()

        ViewCompat.setOnApplyWindowInsetsListener(bottomBar) { v, insets ->
            val navInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(padding16dp, padding16dp, padding16dp, padding16dp + navInsets.bottom)
            insets
        }
    }

    private fun setupViewModel() {

        val database = AudioDatabase.getDatabase(requireContext())
        val factory = EbookReaderViewModelFactory(database.getEbookDao())
        viewModel = ViewModelProvider(this, factory)[EbookReaderViewModel::class.java]

        viewModel.loadEbook(ebookId)

        viewModel.prependContent.observe(viewLifecycleOwner) { event ->
            if (event != null) {
                val newContent = event.content
                val prependedIndex = event.chapterIndex

                // Use SpannableStringBuilder so we keep any TTS BackgroundColorSpan
                // currently applied to the body text (plain-string concat would
                // strip every span on the existing text).
                val previousHeight = readerTextView.height
                val builder = SpannableStringBuilder()
                    .append(newContent)
                    .append(readerTextView.text)
                readerTextView.setText(builder, TextView.BufferType.SPANNABLE)

                readerTextView.post {
                    val newHeight = readerTextView.height
                    val addedHeight = newHeight - previousHeight
                    if (addedHeight > 0) {
                        scrollView.scrollBy(0, addedHeight)

                        // Shift every existing chapter boundary down by the
                        // amount we just inserted, then record the new chapter
                        // at y=0. NOTE: previously this was tagged with
                        // currentChapterIndex.value (the chapter the user was
                        // *viewing*); the prepended chapter's index now comes
                        // straight from the event.
                        loadedChapters.forEach { it.startY += addedHeight }
                        loadedChapters.add(0, ChapterBoundary(prependedIndex, 0))
                    }
                    isLoadingPrevious = false
                }

                if (isTtsPlaying) {
                    // Prepending while playing TTS is rare but we should handle it
                    // by shifting the highlight cursor so it doesn't jump back to
                    // the beginning of the text.
                    lastHighlightCharOffset += newContent.length
                }

                // Drop the value so a config-change replay doesn't insert this
                // same chapter a second time.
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
            }
        }


        viewModel.content.observe(viewLifecycleOwner) { content ->
            lastHighlightCharOffset = 0
            loadedChapters.clear()
            loadedChapters.add(ChapterBoundary(viewModel.currentChapterIndex.value ?: 0, 0))

            // SHOW A LOADING INDICATOR IF YOU HAVE ONE HERE

            lifecycleScope.launch(Dispatchers.Default) {
                // 1. Calculate all text metrics and line breaks on the BACKGROUND thread
                val params = TextViewCompat.getTextMetricsParams(readerTextView)
                val precomputedText = PrecomputedTextCompat.create(content, params)

                withContext(Dispatchers.Main) {
                    // 2. Set the text on the MAIN thread (instantaneous because math is done)
                    TextViewCompat.setPrecomputedText(readerTextView, precomputedText)

                    viewModel.ebook.value?.let { ebook ->
                        scrollView.post {
                            // Restore scroll position using the saved pixel offset within the chapter
                            scrollView.scrollTo(0, ebook.lastReadPosition)
                        }
                    }
                }
            }
        }
    }

    private var isLoadingPrevious = false
    private var isLoadingNext = false

    private fun setupListeners() {
        readerTextView.setOnClickListener {
            toggleControls()
        }

        view?.findViewById<View>(R.id.btn_reader_back)?.setOnClickListener {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }

        playTtsButton.setOnClickListener {
            toggleTts()
        }

        view?.findViewById<View>(R.id.btn_prev_chapter)?.setOnClickListener {
            viewModel.prevChapter(false)
            scrollView.scrollTo(0, 0)
        }

        view?.findViewById<View>(R.id.btn_next_chapter)?.setOnClickListener {
            viewModel.nextChapter(false)
            scrollView.scrollTo(0, 0)
        }

        view?.findViewById<View>(R.id.btn_reader_chapters)?.setOnClickListener {
            val chapters = viewModel.chapters.value
            when {
                chapters == null -> {
                    Toast.makeText(requireContext(), "Still loading book…", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                chapters.isEmpty() -> {
                    Toast.makeText(requireContext(), "No chapters found in this book", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                else -> ChaptersBottomSheet(
                    chapters,
                    viewModel.currentChapterIndex.value ?: 0
                ) { index ->
                    viewModel.loadChapter(index)
                    scrollView.scrollTo(0, 0)
                }.show(childFragmentManager, "Chapters")
            }
        }

        view?.findViewById<View>(R.id.btn_reader_settings)?.setOnClickListener {
            ReaderSettingsBottomSheet {
                applyReaderSettings()
            }.show(childFragmentManager, "ReaderSettings")
        }

        scrollView.setOnScrollChangeListener(androidx.core.widget.NestedScrollView.OnScrollChangeListener { v, _, scrollY, _, _ ->
            val child = v.getChildAt(0)
            val maxScroll = child.height - v.height

            if (maxScroll > 0) {
                // Determine current visible chapter
                val currentChapter = loadedChapters.findLast { it.startY <= scrollY + 100 } ?: loadedChapters.firstOrNull()

                if (currentChapter != null) {
                    val nextChapter = loadedChapters.find { it.startY > currentChapter.startY }
                    val chapterHeight = if (nextChapter != null) {
                        nextChapter.startY - currentChapter.startY
                    } else {
                        child.height - currentChapter.startY
                    }

                    val chapterProgress = if (chapterHeight > 0) {
                        (scrollY - currentChapter.startY).toFloat() / (chapterHeight - v.height).coerceAtLeast(1)
                    } else 0f

                    // Update ProgressBar for the current chapter
                    progressBar.progress = (chapterProgress.coerceIn(0f, 1f) * 100).toInt()

                    // Book-wide progress calculation
                    val chapters = viewModel.chapters.value
                    val totalChapters = chapters?.size ?: 1
                    val bookProgress = (currentChapter.index + chapterProgress.coerceIn(0f, 1f)) / totalChapters

                    viewModel.updateProgress(bookProgress, scrollY - currentChapter.startY, currentChapter.index)
                }

                if (scrollY >= maxScroll - 50 && !isLoadingNext) {
                    isLoadingNext = true
                    viewModel.nextChapter(true)
                } else if (scrollY <= 50 && !isLoadingPrevious) {
                    isLoadingPrevious = true
                    viewModel.prevChapter(true)
                }

                if (scrollY > 100 && scrollY < maxScroll - 100) {
                    isLoadingNext = false
                    isLoadingPrevious = false
                }
            }
        })
    }

    private fun setupInfiniteScroll() {
        viewModel.appendContent.observe(viewLifecycleOwner) { event ->
            if (event != null) {
                val newContent = event.content
                val nextIndex = event.chapterIndex
                val currentHeight = readerTextView.height
                val oldSentencesCount = viewModel.paragraphs.value?.size ?: 0

                // Use SpannableStringBuilder so the current TTS highlight span
                // (BackgroundColorSpan) on the existing text isn't lost. Plain
                // String concat collapses to a non-spannable CharSequence and
                // wipes every span. The ViewModel's formatted content already
                // begins with "\n\n", so we don't add another separator here.
                val builder = SpannableStringBuilder()
                    .append(readerTextView.text)
                    .append(newContent)
                readerTextView.setText(builder, TextView.BufferType.SPANNABLE)

                loadedChapters.add(ChapterBoundary(nextIndex, currentHeight))

                if (isTtsPlaying) {
                    val sharedPrefs = requireContext().getSharedPreferences(
                        getString(R.string.preferences_open_books),
                        android.content.Context.MODE_PRIVATE
                    )
                    val temp = sharedPrefs.getFloat("tts_temperature", 0.7f)
                    val lsdSteps = sharedPrefs.getInt("tts_lsd_steps", 1)
                    ttsManager?.enqueue(newContent, temp, lsdSteps, oldSentencesCount)
                }

                isLoadingNext = false

                // Drop the value so a config-change replay doesn't insert this
                // same chapter a second time.
                viewModel.consumeAppendContent()
            }
        }
    }

    private fun toggleControls() {
        val show = !topBar.isVisible
        topBar.isVisible = show
        bottomBar.isVisible = show
        if (show) {
            // Re-apply insets now that the bar is visible
            ViewCompat.requestApplyInsets(requireView())
        }
        setImmersiveMode(!show)
    }

    private fun setImmersiveMode(immersive: Boolean) {
        val window = requireActivity().window

        // Ensure content can draw behind system bars
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)

        // Make navigation bar translucent for this fragment
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val controller = window.insetsController
            if (immersive) {
                // Hide only status bars, keep navigation bar visible and translucent
                controller?.hide(WindowInsets.Type.statusBars())
                controller?.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                controller?.show(WindowInsets.Type.statusBars())
            }
        } else {
            @Suppress("DEPRECATION")
            if (immersive) {
                window.decorView.systemUiVisibility = (
                        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                or View.SYSTEM_UI_FLAG_FULLSCREEN
                        )
            } else {
                window.decorView.systemUiVisibility = (
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        )
            }
        }
    }

    private fun loadEbookContent(ebook: EbookEntity) {

        lifecycleScope.launch(Dispatchers.IO) {

            try {
                val uri = Uri.parse(ebook.path)
                if (ebook.path.lowercase().endsWith(".epub")) {
                    // 1. Call the fast metadata loader
                    val chapters = EpubParser.parseEpubMetadata(requireContext(), uri)

                    withContext(Dispatchers.Main) {
                        if (chapters.isEmpty()) {
                            readerTextView.text = getString(R.string.error_loading_content)
                            return@withContext
                        }

                        // Set the lightweight chapters list and provide context/uri for lazy loading content
                        viewModel.setChapters(
                            chapters = chapters,
                            startIndex = ebook.lastReadChapter,
                            startPosition = ebook.lastReadPosition,
                            uri = uri,
                            context = requireContext().applicationContext
                        )
                    }
                } else {
                    val inputStream: InputStream? =
                        requireContext().contentResolver.openInputStream(uri)
                    val content = inputStream?.bufferedReader()?.use { it.readText() }
                        ?: "Error loading content"
                    withContext(Dispatchers.Main) {
                        viewModel.setContent(content)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    readerTextView.text = getString(R.string.error_loading_content)
                }
            }
        }
    }

    private fun toggleTts() {
        if (isTtsPlaying) stopTts() else startTts()
    }

    private fun startTts() {
        val context = requireContext()
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val sharedPrefs = context.getSharedPreferences(
            getString(R.string.preferences_open_books),
            android.content.Context.MODE_PRIVATE
        )

        if (ttsManager == null) {
            ttsManager = PocketTtsManager.getInstance(context)
            val languageCode = sharedPrefs.getString("tts_language", "en-US") ?: "en-US"
            val voice = sharedPrefs.getString("tts_voice", "alba.safetensors") ?: "alba.safetensors"
            val quality = sharedPrefs.getString("tts_quality", "medium") ?: "medium"
            ttsManager?.start(PocketTtsLanguage.fromCode(languageCode), voice, quality)
        }

        val paragraphs = viewModel.paragraphs.value ?: return
        if (paragraphs.isEmpty()) return

        val startIndex = getCurrentVisibleParagraphIndex()
        val temp = sharedPrefs.getFloat("tts_temperature", 0.7f)
        val lsdSteps = sharedPrefs.getInt("tts_lsd_steps", 1)

        // Snackbar logic for warming up/loading models
        val snackbar = Snackbar.make(requireView(), "Warming up TTS Engine", Snackbar.LENGTH_INDEFINITE)
        snackbar.show()

        val modelLoadingJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(4000)
            snackbar.setText("Initializing AI Narration")
        }

        ttsManager?.setListener(object : PocketTtsListener {
            override fun onSentenceStarted(text: String) {
                modelLoadingJob.cancel()
                snackbar.dismiss()
                lifecycleScope.launch(Dispatchers.Main) {
                    highlightAndScrollToSentence(text)
                }
            }

            override fun onNarrationComplete() {
                lifecycleScope.launch(Dispatchers.Main) {
                    isTtsPlaying = false
                    lastHighlightCharOffset = 0
                    playTtsButton.setImageResource(R.drawable.ic_btn_play)
                    activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        })

        isTtsPlaying = true
        playTtsButton.setImageResource(R.drawable.ic_pause)

        val textToSpeak = paragraphs.subList(startIndex, paragraphs.size).joinToString(" ")
        ttsManager?.narrate(textToSpeak, temp, lsdSteps)
    }

    private fun getCurrentVisibleParagraphIndex(): Int {
        val paragraphs = viewModel.paragraphs.value ?: return 0
        val layout = readerTextView.layout ?: return 0
        val scrollY = scrollView.scrollY
        val paddingTop = readerTextView.paddingTop

        val firstVisibleLine = layout.getLineForVertical(scrollY + paddingTop)
        val firstVisibleChar = layout.getLineStart(firstVisibleLine).coerceAtLeast(0)

        val fullText = readerTextView.text.toString()
        var offset = 0
        paragraphs.forEachIndexed { index, paragraph ->
            val found = fullText.indexOf(paragraph, offset)
            if (found == -1) return@forEachIndexed
            val end = found + paragraph.length
            if (end > firstVisibleChar) return index
            offset = end
        }
        return 0
    }

    private fun isEinkDevice(): Boolean {
        val manufacturer = Build.MANUFACTURER.lowercase()
        val model = Build.MODEL.lowercase()
        return manufacturer.contains("onyx") ||
                manufacturer.contains("boox") ||
                manufacturer.contains("boyue") ||
                manufacturer.contains("moaan") ||
                manufacturer.contains("pocketbook") ||
                model.contains("eink") ||
                model.contains("epaper") ||
                model.contains("hisense")
    }

    private fun highlightAndScrollToSentence(sentence: String) {
        val fullText = readerTextView.text.toString()
        val sentenceTrimmed = sentence.trim()
        if (sentenceTrimmed.isEmpty() || fullText.isEmpty()) return

        val startIndex = fullText.indexOf(sentenceTrimmed, lastHighlightCharOffset)
            .takeIf { it != -1 } ?: fullText.indexOf(sentenceTrimmed)

        if (startIndex == -1) return
        lastHighlightCharOffset = startIndex + sentenceTrimmed.length

        // Save position continuously as TTS reads
        viewModel.saveCurrentPosition(startIndex)

        val spannable = android.text.SpannableString(readerTextView.text)
        for (span in spannable.getSpans(0, spannable.length, android.text.style.BackgroundColorSpan::class.java)) {
            spannable.removeSpan(span)
        }
        val end = (startIndex + sentenceTrimmed.length).coerceAtMost(spannable.length)
        spannable.setSpan(
            android.text.style.BackgroundColorSpan(highlightColor),
            startIndex, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        readerTextView.setText(spannable, TextView.BufferType.SPANNABLE)

        readerTextView.post {
            val layout = readerTextView.layout ?: return@post
            val line = layout.getLineForOffset(startIndex)
            val lineTop = layout.getLineTop(line) + readerTextView.paddingTop
            val lineBottom = layout.getLineBottom(line) + readerTextView.paddingTop
            val scrollViewHeight = scrollView.height
            val currentScrollY = scrollView.scrollY

            // Check if the bottom of the line goes past the bottom of the screen
            // OR if the user manually scrolled away so the line is above the screen
            val isOffScreen = lineBottom > (currentScrollY + scrollViewHeight) || lineTop < currentScrollY

            if (isOffScreen) {
                if (isEinkDevice()) {
                    // Hard jump for E-Ink
                    scrollView.scrollTo(0, lineTop)
                } else {
                    // Smooth page flip for LCD/OLED
                    // We scroll the line to the top of the view
                    scrollView.smoothScrollTo(0, lineTop)
                }
            }
        }
    }

    private fun stopTts() {
        ttsManager?.stop()
        isTtsPlaying = false
        lastHighlightCharOffset = 0
        playTtsButton.setImageResource(R.drawable.ic_btn_play)
        activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun applyReaderSettings() {
        val sharedPrefs = requireContext().getSharedPreferences(
            "reader_prefs", android.content.Context.MODE_PRIVATE
        )
        val fontSize = sharedPrefs.getFloat("font_size", 18f)
        val lineSpacing = sharedPrefs.getFloat("line_spacing", 1.2f)
        val theme = sharedPrefs.getString("reader_theme", "light")

        readerTextView.textSize = fontSize
        readerTextView.setLineSpacing(0f, lineSpacing)

        val barColor: Int
        val iconTint: Int
        val titleColor: Int

        when (theme) {
            "sepia" -> {
                // Hardcoded Sepia theme (Independent of App Theme)
                val bgColor = "#F4ECD8".toColorInt()
                val textColor = "#5B4636".toColorInt()
                readerContainer.setBackgroundColor(bgColor)
                readerTextView.setTextColor(textColor)

                barColor = "#E6F4EBD8".toColorInt()
                iconTint = "#5B4636".toColorInt()
                titleColor = "#5B4636".toColorInt()
                highlightColor = "#E3D1A3".toColorInt()
            }
            "dark" -> {
                // Hardcoded Dark theme (Independent of App Theme)
                val bgColor = "#121212".toColorInt()
                val textColor = "#E0E0E0".toColorInt()
                readerContainer.setBackgroundColor(bgColor)
                readerTextView.setTextColor(textColor)

                barColor = "#E6222222".toColorInt()
                iconTint = "#FFFFFF".toColorInt()
                titleColor = "#FFFFFF".toColorInt()
                highlightColor = "#3E4A59".toColorInt()
            }
            else -> {
                // Hardcoded Light theme (Independent of App Theme)
                val bgColor = "#FFFFFF".toColorInt()
                val textColor = "#0F1E53".toColorInt()
                readerContainer.setBackgroundColor(bgColor)
                readerTextView.setTextColor(textColor)

                barColor = "#E6FFFFFF".toColorInt()
                iconTint = "#0F1E53".toColorInt()
                titleColor = "#0F1E53".toColorInt()
                highlightColor = "#ADD8E6".toColorInt()
            }
        }

        topBar.setBackgroundColor(barColor)
        bottomBar.setBackgroundColor(barColor)

        // Tint icons and title
        val topTitle = view?.findViewById<TextView>(R.id.reader_book_title_top)
        topTitle?.setTextColor(titleColor)

        val imageButtons = listOf(
            R.id.btn_reader_back,
            R.id.btn_reader_chapters,
            R.id.btn_prev_chapter,
            R.id.btn_next_chapter,
            R.id.btn_reader_settings
        )
        imageButtons.forEach { id ->
            view?.findViewById<ImageButton>(id)?.imageTintList =
                android.content.res.ColorStateList.valueOf(iconTint)
        }
    }

    override fun onStop() {
        super.onStop()
        if (isTtsPlaying) ttsManager?.pause()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        ttsManager?.stop()

        setImmersiveMode(false)

        // Restore DecorFitsSystemWindows to true for other fragments
        activity?.window?.let { window ->
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
        }
    }
}