package com.krossreg.frostbooksplayer.ui

import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.example.pocket_tts_engine.PocketTtsListener
import com.example.pocket_tts_engine.PocketTtsManager
import com.krossreg.frostbooksplayer.MainActivity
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
    private lateinit var progressBar: android.widget.SeekBar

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
        val padding16dp = (16 * resources.displayMetrics.density).toInt()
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
            readerTextView.text = content
            viewModel.ebook.value?.let {
                scrollView.post {
                    val maxScroll = readerTextView.height - scrollView.height
                    if (maxScroll > 0) {
                        scrollView.scrollTo(0, (it.progressPercent * maxScroll).toInt())
                    }
                }
            }
        }
    }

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
            viewModel.prevChapter()
            scrollView.scrollTo(0, 0)
        }

        view?.findViewById<View>(R.id.btn_next_chapter)?.setOnClickListener {
            viewModel.nextChapter()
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

        progressBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val maxScroll = readerTextView.height - scrollView.height
                    if (maxScroll > 0) {
                        scrollView.scrollTo(0, (progress / 100f * maxScroll).toInt())
                    }
                }
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })

        scrollView.setOnScrollChangeListener(androidx.core.widget.NestedScrollView.OnScrollChangeListener { v, _, scrollY, _, _ ->
            val child = v.getChildAt(0)
            val maxScroll = child.height - v.height

            if (maxScroll > 0) {
                val progress = scrollY.toFloat() / maxScroll
                progressBar.progress = (progress * 100).toInt()
                viewModel.updateProgress(progress, scrollY)

                if (scrollY >= maxScroll - 10) {
                    viewModel.nextChapter(true)
                }
            }
        })
    }

    private fun setupInfiniteScroll() {
        viewModel.appendContent.observe(viewLifecycleOwner) { newContent ->
            if (newContent != null) {
                val oldText = readerTextView.text.toString()
                readerTextView.text = "$oldText\n\n$newContent"

                if (isTtsPlaying) {
                    val sharedPrefs = requireContext().getSharedPreferences(
                        getString(R.string.preferences_open_books),
                        android.content.Context.MODE_PRIVATE
                    )
                    val temp = sharedPrefs.getFloat("tts_temperature", 0.7f)
                    ttsManager?.enqueue(newContent, temp)
                }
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val controller = window.insetsController
            if (immersive) {
                controller?.hide(WindowInsets.Type.systemBars())
                controller?.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                controller?.show(WindowInsets.Type.systemBars())
            }
        } else {
            @Suppress("DEPRECATION")
            if (immersive) {
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                )
            } else {
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                )
            }
        }
        (activity as? MainActivity)?.findViewById<View>(R.id.nav_view)?.visibility =
            if (immersive) View.GONE else View.VISIBLE
    }

    private fun loadEbookContent(ebook: EbookEntity) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val uri = Uri.parse(ebook.path)
                if (ebook.path.lowercase().endsWith(".epub")) {
                    val chapters = EpubParser.parseEpub(requireContext(), uri)
                    withContext(Dispatchers.Main) {
                        if (chapters.isEmpty()) {
                            readerTextView.text = getString(
                                R.string.error_loading_content,
                                "No chapters found in this EPUB"
                            )
                            return@withContext
                        }
                        viewModel.setChapters(chapters, ebook.lastReadChapter, ebook.lastReadPosition)
                        readerTextView.post {
                            scrollView.scrollTo(0, ebook.lastReadPosition)
                            val chapterIndex = ebook.lastReadChapter.coerceIn(chapters.indices)
                            view?.findViewById<TextView>(R.id.reader_book_title_top)?.text =
                                chapters[chapterIndex].title
                        }
                    }
                } else {
                    val inputStream: InputStream? =
                        requireContext().contentResolver.openInputStream(uri)
                    val content = inputStream?.bufferedReader()?.use { it.readText() }
                        ?: "Error loading content"
                    withContext(Dispatchers.Main) {
                        viewModel.setContent(content)
                        readerTextView.post {
                            scrollView.scrollTo(0, ebook.lastReadPosition)
                        }
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    readerTextView.text = getString(R.string.error_loading_content, e.message)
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
            val voice = sharedPrefs.getString("tts_voice", "alba.safetensors") ?: "alba.safetensors"
            val quality = sharedPrefs.getString("tts_quality", "medium") ?: "medium"
            ttsManager?.start(voice, quality)
        }

        val paragraphs = viewModel.paragraphs.value ?: return
        if (paragraphs.isEmpty()) return

        val startIndex = getCurrentVisibleParagraphIndex()
        val temp = sharedPrefs.getFloat("tts_temperature", 0.7f)

        ttsManager?.setListener(object : PocketTtsListener {
            override fun onSentenceStarted(text: String) {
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
        ttsManager?.narrate(textToSpeak, temp)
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

    private fun highlightAndScrollToSentence(chunk: String) {
        val paragraphs = viewModel.paragraphs.value ?: return
        val fullText = readerTextView.text.toString()
        val chunkTrimmed = chunk.trim()
        if (chunkTrimmed.isEmpty() || fullText.isEmpty()) return

        val currentIdx = (viewModel.currentParagraphIndex.value ?: 0).coerceAtLeast(0)

        // The chunk is several paragraph-sentences joined by spaces. Each individual
        // paragraph sentence IS an exact substring of the display text (both derived
        // from the same content string). Find the first one the chunk starts with,
        // searching forward from the current position to avoid backtracking.
        var matchedIdx = -1
        for (i in currentIdx until paragraphs.size) {
            val p = paragraphs[i].trim()
            if (p.isNotEmpty() && chunkTrimmed.startsWith(p)) {
                matchedIdx = i
                break
            }
        }
        // Fallback: scan from beginning (handles wrap-around or restart)
        if (matchedIdx == -1) {
            for (i in 0 until paragraphs.size) {
                val p = paragraphs[i].trim()
                if (p.isNotEmpty() && chunkTrimmed.startsWith(p)) {
                    matchedIdx = i
                    break
                }
            }
        }
        if (matchedIdx == -1) return

        viewModel.setCurrentParagraph(matchedIdx)
        val sentence = paragraphs[matchedIdx].trim()

        // Exact substring search — start from lastHighlightCharOffset to avoid
        // matching an earlier occurrence of a repeated sentence.
        val startIndex = fullText.indexOf(sentence, lastHighlightCharOffset)
            .takeIf { it != -1 } ?: fullText.indexOf(sentence)
        if (startIndex == -1) return
        lastHighlightCharOffset = startIndex + sentence.length

        val spannable = android.text.SpannableString(readerTextView.text)
        for (span in spannable.getSpans(0, spannable.length, android.text.style.BackgroundColorSpan::class.java)) {
            spannable.removeSpan(span)
        }
        val end = (startIndex + sentence.length).coerceAtMost(spannable.length)
        spannable.setSpan(
            android.text.style.BackgroundColorSpan(android.graphics.Color.parseColor("#ADD8E6")),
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
            if (lineTop < currentScrollY + scrollViewHeight * 0.2 ||
                lineBottom > currentScrollY + scrollViewHeight * 0.6) {
                scrollView.smoothScrollTo(0, (lineTop - scrollViewHeight * 0.3).toInt().coerceAtLeast(0))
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
                val bgColor = ContextCompat.getColor(requireContext(), R.color.reader_sepia_bg)
                val textColor = ContextCompat.getColor(requireContext(), R.color.reader_sepia_text)
                readerContainer.setBackgroundColor(bgColor)
                readerTextView.setTextColor(textColor)

                barColor = android.graphics.Color.parseColor("#E6222222") // Semi-transparent Sepia
                iconTint = ContextCompat.getColor(requireContext(), R.color.colorNeutral100)
                titleColor = ContextCompat.getColor(requireContext(), R.color.colorNeutral100)
            }
            "dark" -> {
                val bgColor = ContextCompat.getColor(requireContext(), R.color.reader_dark_bg)
                val textColor = ContextCompat.getColor(requireContext(), R.color.reader_dark_text)
                readerContainer.setBackgroundColor(bgColor)
                readerTextView.setTextColor(textColor)

                barColor = android.graphics.Color.parseColor("#E6F4EBD8") // Semi-transparent dark
                iconTint = ContextCompat.getColor(requireContext(), R.color.colorNeutral5)
                titleColor = ContextCompat.getColor(requireContext(), R.color.colorNeutral5)
            }
            else -> {
                val bgColor = ContextCompat.getColor(requireContext(), R.color.colorNeutral10)
                val textColor = ContextCompat.getColor(requireContext(), R.color.colorNeutral100)
                readerContainer.setBackgroundColor(bgColor)
                readerTextView.setTextColor(textColor)

                barColor = android.graphics.Color.parseColor("#E6F4EBD8") // Semi-transparent white
                iconTint = ContextCompat.getColor(requireContext(), R.color.colorNeutral5)
                titleColor = ContextCompat.getColor(requireContext(), R.color.colorNeutral5)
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
        
        // play button is special as it changes state
        playTtsButton.imageTintList = android.content.res.ColorStateList.valueOf(iconTint)
    }

    override fun onStop() {
        super.onStop()
        if (isTtsPlaying) ttsManager?.pause()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        ttsManager?.stop()
        setImmersiveMode(false)
    }
}
