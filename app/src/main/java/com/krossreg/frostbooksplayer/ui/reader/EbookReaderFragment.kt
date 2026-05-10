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
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.krossreg.frostbooksplayer.core.Chapter
import android.graphics.BitmapFactory
import com.google.android.material.snackbar.Snackbar
import androidx.core.graphics.toColorInt
import androidx.core.text.PrecomputedTextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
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
import com.krossreg.frostbooksplayer.ui.reader.ReaderSettingsBottomSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

class EbookReaderFragment : Fragment() {

    private var ebookId: Int = -1
    private lateinit var viewModel: EbookReaderViewModel
    private var ttsManager: PocketTtsManager? = null
    private var isTtsPlaying = false
    private var lastHighlightCharOffset = 0

    // BUG FIX 4 state: flipped true when a chapter is appended while TTS is
    // playing, so onNarrationComplete knows to look for newly-arrived
    // paragraphs and re-narrate them instead of treating playback as ended.
    private var pendingChapterAppendedDuringTts = false

    private lateinit var readerTextView: TextView
    private lateinit var readerContentLayout: LinearLayout
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var playTtsButton: ImageButton
    private lateinit var readerContainer: View
    private lateinit var scrollView: NestedScrollView
    private lateinit var progressBar: ProgressBar
    private lateinit var chapterProgressText: TextView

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
        readerContentLayout = view.findViewById(R.id.reader_content_layout)
        topBar = view.findViewById(R.id.reader_top_bar)
        bottomBar = view.findViewById(R.id.reader_bottom_bar)
        playTtsButton = view.findViewById(R.id.btn_play_tts)
        readerContainer = view.findViewById(R.id.reader_container)
        scrollView = view.findViewById(R.id.reader_scroll_view)
        progressBar = view.findViewById(R.id.reader_progress_bar)
        chapterProgressText = view.findViewById(R.id.reader_chapter_progress_text)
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
                chapterProgressText.text = "Chapter ${index + 1} of ${chapters.size}"
            }
        }


        viewModel.content.observe(viewLifecycleOwner) { content ->
            lastHighlightCharOffset = 0
            loadedChapters.clear()
            loadedChapters.add(ChapterBoundary(viewModel.currentChapterIndex.value ?: 0, 0))

            renderContent(content)

            viewModel.ebook.value?.let { ebook ->
                scrollView.post {
                    scrollView.scrollTo(0, ebook.lastReadPosition)
                }
            }
        }
    }

    private fun renderContent(content: String) {
        readerContentLayout.removeAllViews()
        
        // Split content by our image placeholders
        val parts = content.split(Regex("\\[IMAGE:.*?\\]"))
        val matches = Regex("\\[IMAGE:(.*?)\\]").findAll(content).toList()
        
        for (i in parts.indices) {
            val textPart = parts[i].trim()
            if (textPart.isNotEmpty()) {
                val textView = createReaderTextView(textPart)
                readerContentLayout.addView(textView)
                // If it's the first text view, update the reference for TTS
                if (i == 0) readerTextView = textView
            }
            
            if (i < matches.size) {
                val imageHref = matches[i].groupValues[1]
                val imageView = ImageView(requireContext()).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, 32, 0, 32)
                    }
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                readerContentLayout.addView(imageView)
                
                // Load image asynchronously
                lifecycleScope.launch(Dispatchers.IO) {
                    val ebook = viewModel.ebook.value ?: return@launch
                    val imageData = EpubParser.getImage(requireContext(), Uri.parse(ebook.path), imageHref)
                    if (imageData != null) {
                        val bitmap = BitmapFactory.decodeByteArray(imageData, 0, imageData.size)
                        withContext(Dispatchers.Main) {
                            imageView.setImageBitmap(bitmap)
                        }
                    }
                }
            }
        }
    }

    private fun createReaderTextView(text: String): TextView {
        val textView = TextView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            this.text = text
            // Apply current settings
            applyIndividualTextViewSettings(this)
        }
        
        // Add click listener to toggle controls
        textView.setOnClickListener { toggleControls() }
        
        return textView
    }

    private fun applyIndividualTextViewSettings(textView: TextView) {
        val sharedPrefs = requireContext().getSharedPreferences("reader_prefs", Context.MODE_PRIVATE)
        val fontSize = sharedPrefs.getFloat("font_size", 18f)
        val lineSpacing = sharedPrefs.getFloat("line_spacing", 1.2f)
        val theme = sharedPrefs.getString("reader_theme", "light")

        textView.textSize = fontSize
        textView.setLineSpacing(0f, lineSpacing)

        when (theme) {
            "sepia" -> textView.setTextColor("#5B4636".toColorInt())
            "dark" -> textView.setTextColor("#E0E0E0".toColorInt())
            else -> textView.setTextColor("#0F1E53".toColorInt())
        }
        
        val params = TextViewCompat.getTextMetricsParams(textView)
        val precomputedText = PrecomputedTextCompat.create(textView.text, params)
        TextViewCompat.setPrecomputedText(textView, precomputedText)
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

        scrollView.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { v, _, scrollY, _, _ ->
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

                // BUG FIX 4: do NOT call ttsManager.enqueue while narration is
                // active. The engine was treating the call as a redirect, not
                // an append, which made narration jump forward into the new
                // chapter mid-sentence and skip everything that was still
                // queued from the previous page. Instead, we just record that
                // a chapter arrived during playback and let the existing
                // narration finish on its own. onNarrationComplete will then
                // pick up the paragraphs that came in afterwards via a
                // re-narrate (with a short retry loop because the paragraph
                // postValue might not have propagated yet).
                if (isTtsPlaying) {
                    pendingChapterAppendedDuringTts = true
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
        WindowCompat.setDecorFitsSystemWindows(window, false)

        // Make navigation bar translucent for this fragment
        window.navigationBarColor = Color.TRANSPARENT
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
            Context.MODE_PRIVATE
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
            delay(4000)
            snackbar.setText("Initializing AI Narration")
        }

        ttsManager?.setListener(object : PocketTtsListener {
            override fun onSentenceStarted(text: String, originalText: String) {
                modelLoadingJob.cancel()
                snackbar.dismiss()
                lifecycleScope.launch(Dispatchers.Main) {
                    highlightAndScrollToSentence(originalText)
                }
            }

            override fun onNarrationComplete() {
                lifecycleScope.launch(Dispatchers.Main) {
                    // BUG FIX 4: if a new chapter was appended during this
                    // narration burst, the engine has just finished what it
                    // was originally given. Don't tear down playback yet —
                    // pick up the newly-arrived paragraphs and feed them in
                    // as a fresh narrate() call. The retry loop covers the
                    // race where the appended chapter's paragraph split (a
                    // background postValue from splitToSentences) hasn't yet
                    // landed in viewModel.paragraphs.value at the moment the
                    // engine signalled completion.
                    if (pendingChapterAppendedDuringTts) {
                        pendingChapterAppendedDuringTts = false
                        if (tryResumeNarrationAfterAppend(attemptsRemaining = 8)) {
                            // Resume in flight — keep playback state alive and
                            // the listener attached.
                            return@launch
                        }
                    }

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

        // BUG FIX 3a: layered fallback. The TTS engine occasionally emits a
        // sentence whose whitespace/punctuation differs from the rendered text
        // (e.g. NBSP vs space, smart quotes normalized, line breaks collapsed
        // to spaces). The original `indexOf` lookup returned -1 for those and
        // the function silently bailed, which visually looked like the
        // highlight skipping a sentence. We now try, in order:
        //   (1) exact match starting from lastHighlightCharOffset,
        //   (2) exact match from the start of the text,
        //   (3) whitespace-tolerant regex restricted to a window around
        //       lastHighlightCharOffset (regex over the whole text on every
        //       sentence is too costly on long chapters).
        var startIndex = fullText.indexOf(sentenceTrimmed, lastHighlightCharOffset)
        var matchLength = sentenceTrimmed.length

        if (startIndex == -1) {
            startIndex = fullText.indexOf(sentenceTrimmed)
        }

        if (startIndex == -1) {
            // Build a whitespace-tolerant pattern: collapse runs of whitespace
            // in the emitted sentence into \s+, and escape every non-whitespace
            // run as a literal. This tolerates the common engine vs renderer
            // mismatches without paying for a fully fuzzy match.
            val pattern = sentenceTrimmed
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
                .joinToString("\\s+") { Regex.escape(it) }

            if (pattern.isNotEmpty()) {
                // Search a window around the last known position. Window size
                // is generous (~4x sentence length on each side, min 2k chars)
                // to absorb the case where TTS jumped a few sentences.
                val window = (sentenceTrimmed.length * 4).coerceAtLeast(2000)
                val windowStart = (lastHighlightCharOffset - window).coerceAtLeast(0)
                val windowEnd = (lastHighlightCharOffset + window).coerceAtMost(fullText.length)
                val haystack = fullText.substring(windowStart, windowEnd)

                val match = Regex(pattern).find(haystack)
                if (match != null) {
                    startIndex = windowStart + match.range.first
                    matchLength = match.range.last - match.range.first + 1
                } else {
                    // Last-ditch: regex over the full text. Rare path; only hit
                    // when both exact lookups failed AND the windowed regex
                    // missed (e.g. very long sentence near a chapter boundary).
                    val fullMatch = Regex(pattern).find(fullText)
                    if (fullMatch != null) {
                        startIndex = fullMatch.range.first
                        matchLength = fullMatch.range.last - fullMatch.range.first + 1
                    }
                }
            }
        }

        if (startIndex == -1) return
        lastHighlightCharOffset = startIndex + matchLength

        // Save position continuously as TTS reads
        viewModel.saveCurrentPosition(startIndex)

        val spannable = SpannableString(readerTextView.text)
        for (span in spannable.getSpans(0, spannable.length, BackgroundColorSpan::class.java)) {
            spannable.removeSpan(span)
        }
        val end = (startIndex + matchLength).coerceAtMost(spannable.length)
        spannable.setSpan(
            BackgroundColorSpan(highlightColor),
            startIndex, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        readerTextView.setText(spannable, TextView.BufferType.SPANNABLE)

        readerTextView.post {
            val layout = readerTextView.layout ?: return@post
            // BUG FIX 3b: a sentence that wraps over multiple lines was being
            // checked using only its FIRST line. If the top of the sentence was
            // on-screen but the bottom was clipped below the fold, the
            // visibility check passed and we never scrolled — the user couldn't
            // see the rest of the highlighted sentence. Use the last line of
            // the sentence (its bottom) as the off-screen criterion, then
            // page-flip so the sentence's top lands at the top of the view.
            val firstLine = layout.getLineForOffset(startIndex)
            val lastLine = layout.getLineForOffset(end)
            val sentenceTop = layout.getLineTop(firstLine) + readerTextView.paddingTop
            val sentenceBottom = layout.getLineBottom(lastLine) + readerTextView.paddingTop
            val scrollViewHeight = scrollView.height
            val currentScrollY = scrollView.scrollY

            // Off-screen if any part of the sentence is outside the viewport:
            // bottom past the fold, OR top above the current scroll position.
            val isOffScreen = sentenceBottom > (currentScrollY + scrollViewHeight) ||
                    sentenceTop < currentScrollY

            if (isOffScreen) {
                if (isEinkDevice()) {
                    // Hard jump for E-Ink
                    scrollView.scrollTo(0, sentenceTop)
                } else {
                    // Smooth page flip for LCD/OLED
                    // We scroll the sentence to the top of the view
                    scrollView.smoothScrollTo(0, sentenceTop)
                }
            }
        }
    }

    /**
     * BUG FIX 4 helper. Called when the engine signalled completion but a
     * chapter was appended during the just-finished burst. Tries to find the
     * paragraphs that arrived after [lastHighlightCharOffset] and feeds them
     * to the engine via narrate(). Because viewModel.paragraphs is updated
     * via postValue from a Default-dispatcher splitter, the new paragraphs
     * may not be visible the instant onNarrationComplete fires — we retry on
     * the main thread with a small delay until they show up or attempts are
     * exhausted.
     *
     * Returns true if a resume is in flight (either narrate() was called
     * just now OR a retry has been scheduled). Returns false only when no
     * attempts remain AND nothing new was found, in which case the caller
     * should proceed with normal teardown.
     */
    private fun tryResumeNarrationAfterAppend(attemptsRemaining: Int): Boolean {
        val paragraphs = viewModel.paragraphs.value
        val fullText = readerTextView.text?.toString().orEmpty()

        if (paragraphs != null && paragraphs.isNotEmpty() && fullText.isNotEmpty()) {
            // Find the first paragraph whose occurrence in the rendered text
            // starts at or past lastHighlightCharOffset. Walking the list in
            // order and tracking a moving offset mirrors how
            // getCurrentVisibleParagraphIndex resolves paragraphs to text
            // positions, so the two stay consistent.
            var scan = 0
            var resumeIndex = -1
            for (i in paragraphs.indices) {
                val p = paragraphs[i]
                val pos = fullText.indexOf(p, scan)
                if (pos == -1) continue
                if (pos >= lastHighlightCharOffset) {
                    resumeIndex = i
                    break
                }
                scan = pos + p.length
            }

            if (resumeIndex != -1 && resumeIndex < paragraphs.size) {
                val sharedPrefs = requireContext().getSharedPreferences(
                    getString(R.string.preferences_open_books),
                    Context.MODE_PRIVATE
                )
                val temp = sharedPrefs.getFloat("tts_temperature", 0.7f)
                val lsdSteps = sharedPrefs.getInt("tts_lsd_steps", 1)
                val textToSpeak = paragraphs.subList(resumeIndex, paragraphs.size).joinToString(" ")
                if (textToSpeak.isNotBlank()) {
                    ttsManager?.narrate(textToSpeak, temp, lsdSteps)
                    return true
                }
            }
        }

        // Nothing resumable yet. Either the splitter postValue is still in
        // flight or there really isn't any new content (e.g. last chapter).
        if (attemptsRemaining > 0) {
            lifecycleScope.launch(Dispatchers.Main) {
                delay(150)
                if (!tryResumeNarrationAfterAppend(attemptsRemaining - 1)) {
                    // Out of retries with nothing new — fall through to the
                    // same teardown the listener would have done.
                    isTtsPlaying = false
                    lastHighlightCharOffset = 0
                    playTtsButton.setImageResource(R.drawable.ic_btn_play)
                    activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            return true
        }

        return false
    }

    private fun stopTts() {
        ttsManager?.stop()
        isTtsPlaying = false
        lastHighlightCharOffset = 0
        pendingChapterAppendedDuringTts = false
        playTtsButton.setImageResource(R.drawable.ic_btn_play)
        activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun applyReaderSettings() {
        val sharedPrefs = requireContext().getSharedPreferences(
            "reader_prefs", Context.MODE_PRIVATE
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
        chapterProgressText.setTextColor(titleColor)

        val imageButtons = listOf(
            R.id.btn_reader_back,
            R.id.btn_reader_chapters,
            R.id.btn_prev_chapter,
            R.id.btn_next_chapter,
            R.id.btn_reader_settings
        )
        imageButtons.forEach { id ->
            view?.findViewById<ImageButton>(id)?.imageTintList =
                ColorStateList.valueOf(iconTint)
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
            WindowCompat.setDecorFitsSystemWindows(window, true)
        }
    }
}