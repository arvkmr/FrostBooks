package com.krossreg.frostbooksplayer.ui

import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.example.pocket_tts_engine.PocketTtsListener
import com.example.pocket_tts_engine.PocketTtsManager
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.EpubParser
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.EbookEntity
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
            readerTextView.text = content
            // Restore position after content is set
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
            if (chapters != null) {
                ChaptersBottomSheet(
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
                
                // Check if reached end for infinite scroll
                if (scrollY >= maxScroll - 10) {
                    viewModel.nextChapter(true)
                } else if (scrollY <= 10 && viewModel.currentChapterIndex.value ?: 0 > 0) {
                    // Optional: handle scrolling up to previous chapter if needed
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
        setImmersiveMode(!show)
    }

    private fun setImmersiveMode(immersive: Boolean) {
        val window = requireActivity().window
        if (immersive) {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN)
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
        }
    }

    private fun loadEbookContent(ebook: EbookEntity) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val uri = Uri.parse(ebook.path)
                if (ebook.path.lowercase().endsWith(".epub")) {
                    val chapters = EpubParser.parseEpub(requireContext(), uri)
                    withContext(Dispatchers.Main) {
                        viewModel.setChapters(chapters, ebook.lastReadChapter, ebook.lastReadPosition)
                        
                        // Wait for view to layout before scrolling
                        readerTextView.post {
                            scrollView.scrollTo(0, ebook.lastReadPosition)
                        }
                    }
                } else {
                    // Fallback for .txt or other formats
                    val inputStream: InputStream? = requireContext().contentResolver.openInputStream(uri)
                    val content = inputStream?.bufferedReader()?.use { it.readText() } ?: "Error loading content"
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
        if (ttsManager == null) {
            ttsManager = PocketTtsManager.getInstance(context)
            val sharedPrefs = context.getSharedPreferences(
                getString(R.string.preferences_open_books),
                android.content.Context.MODE_PRIVATE
            )
            val voice = sharedPrefs.getString("tts_voice", "alba.safetensors") ?: "alba.safetensors"
            val quality = sharedPrefs.getString("tts_quality", "medium") ?: "medium"
            ttsManager?.start(voice, quality)
        }

        val paragraphs = viewModel.paragraphs.value ?: return
        val currentIndex = viewModel.currentParagraphIndex.value ?: 0

        if (paragraphs.isNotEmpty() && currentIndex < paragraphs.size) {
            val sharedPrefs = context.getSharedPreferences(
                getString(R.string.preferences_open_books),
                android.content.Context.MODE_PRIVATE
            )
            val temp = sharedPrefs.getFloat("tts_temperature", 0.7f)

            // Setup TTS listener for highlighting and auto-scroll
            ttsManager?.setListener(object : PocketTtsListener {
                override fun onSentenceStarted(text: String) {
                    lifecycleScope.launch(Dispatchers.Main) {
                        highlightAndScrollToSentence(text)
                        updateCurrentParagraphFromText(text)
                    }
                }
            })

            isTtsPlaying = true
            playTtsButton.setImageResource(R.drawable.ic_pause)

            // Join all remaining paragraphs and send them to the engine at once
            val textToSpeak = paragraphs.subList(currentIndex, paragraphs.size).joinToString(" ")
            ttsManager?.narrate(textToSpeak, temp)
        }
    }

    private fun updateCurrentParagraphFromText(text: String) {
        val paragraphs = viewModel.paragraphs.value ?: return
        // We find the index of the sentence in our list to keep the ViewModel in sync
        val index = paragraphs.indexOf(text)
        if (index != -1) {
            viewModel.setCurrentParagraph(index)
        }
    }


    private fun highlightAndScrollToSentence(sentence: String) {
        val fullText = readerTextView.text
        val spannable = android.text.SpannableString(fullText)
        
        // Remove old highlights
        val oldSpans = spannable.getSpans(0, spannable.length, android.text.style.BackgroundColorSpan::class.java)
        for (span in oldSpans) spannable.removeSpan(span)

        val startIndex = fullText.indexOf(sentence)
        if (startIndex != -1) {
            spannable.setSpan(
                android.text.style.BackgroundColorSpan(android.graphics.Color.YELLOW),
                startIndex,
                startIndex + sentence.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            readerTextView.text = spannable
            
            // Scroll logic: make sure it's visible but don't scroll if already on screen
            readerTextView.post {
                val layout = readerTextView.layout ?: return@post
                val line = layout.getLineForOffset(startIndex)
                val y = layout.getLineTop(line)
                
                val currentScrollY = scrollView.scrollY
                val scrollViewHeight = scrollView.height
                
                // If sentence is below current view or too far above, scroll to it
                if (y < currentScrollY || y > (currentScrollY + scrollViewHeight - 200)) {
                    val targetY = (y + readerTextView.paddingTop - 200).coerceAtLeast(0)
                    scrollView.smoothScrollTo(0, targetY)
                }
            }
        }
    }

    private fun scrollToParagraph(index: Int) {
        val paragraphs = viewModel.paragraphs.value ?: return
        if (index !in paragraphs.indices) return
        
        val text = readerTextView.text.toString()
        
        // Find the start offset of the current paragraph in the full text
        var offset = 0
        for (i in 0 until index) {
            val p = paragraphs[i]
            val found = text.indexOf(p, offset)
            if (found != -1) {
                offset = found + p.length
            }
        }
        
        // Final search for the target paragraph to get its exact start
        val targetP = paragraphs[index]
        val startOffset = text.indexOf(targetP, offset)
        
        if (startOffset != -1) {
            readerTextView.post {
                val layout = readerTextView.layout ?: return@post
                val line = layout.getLineForOffset(startOffset)
                val y = layout.getLineTop(line)
                
                // Add some padding to not scroll it exactly to the top edge
                val scrollY = (y + readerTextView.paddingTop - 100).coerceAtLeast(0)
                scrollView.smoothScrollTo(0, scrollY)
            }
        }
    }

    private fun stopTts() {
        ttsManager?.stop()
        isTtsPlaying = false
        playTtsButton.setImageResource(R.drawable.ic_btn_play)
    }

    private fun applyReaderSettings() {
        val sharedPrefs = requireContext().getSharedPreferences("reader_prefs", android.content.Context.MODE_PRIVATE)
        val fontSize = sharedPrefs.getFloat("font_size", 18f)
        val lineSpacing = sharedPrefs.getFloat("line_spacing", 1.2f)
        val theme = sharedPrefs.getString("reader_theme", "light")

        readerTextView.textSize = fontSize
        readerTextView.setLineSpacing(0f, lineSpacing)

        when (theme) {
            "sepia" -> {
                readerContainer.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.reader_sepia_bg))
                readerTextView.setTextColor(ContextCompat.getColor(requireContext(), R.color.reader_sepia_text))
            }
            "dark" -> {
                readerContainer.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.reader_dark_bg))
                readerTextView.setTextColor(ContextCompat.getColor(requireContext(), R.color.reader_dark_text))
            }
            else -> {
                readerContainer.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.colorNeutral10))
                readerTextView.setTextColor(ContextCompat.getColor(requireContext(), R.color.colorNeutral100))
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopTts()
        setImmersiveMode(false)
    }
}
