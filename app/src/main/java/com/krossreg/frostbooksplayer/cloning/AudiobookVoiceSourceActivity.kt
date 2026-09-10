package com.krossreg.frostbooksplayer.cloning

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.content.edit
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.enableEdgeToEdge
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.toAudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.krossreg.frostbooksplayer.core.voice.VoiceManager
import com.krossreg.frostbooksplayer.ui.TtsCoreDownloadConfirmation
import com.krossreg.frostbooksplayer.ui.TtsPreparationDialog
import com.krossreg.frostbooksplayer.ui.applySystemBarPadding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.LinkedList
import java.util.Locale

class AudiobookVoiceSourceActivity : AppCompatActivity() {

    private enum class Step(val index: Int) { 
        BOOK_LIST(0), 
        CHAPTER_LIST(1), 
        SEGMENT_PICKER(2), 
        CLONING_PROGRESS(3)
    }
    private var ClipDuration = 15f
    private var currentStep = Step.BOOK_LIST

    private var books: List<AudioBookAndFiles> = emptyList()
    private var filteredBooks: List<AudioBookAndFiles> = emptyList()
    
    private var selectedBook: AudioBook? = null
    private var selectedChapter: AudioFile? = null
    private var filteredChapters: List<AudioFile> = emptyList()
    
    private var mediaPlayer: MediaPlayer? = null
    private lateinit var viewFlipper: ViewFlipper
    private lateinit var btnBack: View
    private lateinit var tvTitle: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_audiobook_voice_source)

        findViewById<View>(R.id.voice_source_root).applySystemBarPadding()

        VoiceCloningConsent.requestAcceptance(
            context = this,
            onAccepted = ::initializeScreen,
            onDeclined = ::finish,
        )
    }

    private fun initializeScreen() {
        viewFlipper = findViewById(R.id.view_flipper)
        btnBack = findViewById(R.id.btn_back)
        tvTitle = findViewById(R.id.tv_title)

        btnBack.setOnClickListener {
            handleBackNavigation()
        }

        setupSearch()
        loadBooks()
    }

    private fun handleBackNavigation() {
        when (currentStep) {
            Step.BOOK_LIST -> finish()
            Step.CHAPTER_LIST -> showBookList()
            Step.SEGMENT_PICKER -> showChapterList()
            Step.CLONING_PROGRESS -> { /* Disable back during cloning */ }
        }
    }

    private fun loadBooks() {
        CoroutineScope(Dispatchers.IO).launch {
            val database = AudioDatabase.getDatabase(applicationContext)
            // Voice cloning reads raw audio from the device, so only books that are
            // physically present (local + downloaded Audiobookshelf) are usable.
            val bookList = database.getAudioBookDao().getLibraryBooksSync()
                .map { it.toAudioBookAndFiles() }
                .filter { it.book.availability == MediaAvailability.ON_DEVICE }
            withContext(Dispatchers.Main) {
                books = bookList
                filteredBooks = books
                if (books.isEmpty()) {
                    AlertDialog.Builder(this@AudiobookVoiceSourceActivity)
                        .setTitle(R.string.msg_no_audiobooks)
                        .setMessage(R.string.msg_no_audiobooks_are_stored_on_this_device_download_an_au)
                        .setPositiveButton(R.string.msg_ok) { _, _ -> finish() }
                        .show()
                } else {
                    showBookList()
                }
            }
        }
    }

    private fun setupSearch() {
        findViewById<EditText>(R.id.et_search_books).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterBooks(s.toString())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        findViewById<EditText>(R.id.et_search_chapters).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterChapters(s.toString())
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun filterBooks(query: String) {
        filteredBooks = if (query.isEmpty()) {
            books
        } else {
            books.filter { 
                it.book.name.contains(query, ignoreCase = true) || 
                it.book.author.contains(query, ignoreCase = true) 
            }
        }
        val recyclerView = findViewById<RecyclerView>(R.id.recycler_books)
        (recyclerView.adapter as? BookAdapter)?.updateList(filteredBooks)
    }

    private fun filterChapters(query: String) {
        val allChapters = selectedBook?.audioFileList ?: return
        filteredChapters = if (query.isEmpty()) {
            allChapters
        } else {
            allChapters.filter { it.name.contains(query, ignoreCase = true) }
        }
        val recyclerView = findViewById<RecyclerView>(R.id.recycler_chapters)
        (recyclerView.adapter as? ChapterAdapter)?.updateList(filteredChapters)
    }

    private fun showStep(step: Step) {
        currentStep = step
        viewFlipper.displayedChild = step.index
    }

    // ── Book List ──────────────────────────────────────────────────────────

    private fun showBookList() {
        showStep(Step.BOOK_LIST)
        tvTitle.text = "Select an Audiobook"
        btnBack.visibility = View.GONE

        val recyclerView = findViewById<RecyclerView>(R.id.recycler_books)
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = BookAdapter(filteredBooks) { book ->
            selectedBook = book
            showChapterList()
        }
    }

    // ── Chapter List ───────────────────────────────────────────────────────

    private fun showChapterList() {
        val book = selectedBook ?: return
        showStep(Step.CHAPTER_LIST)
        tvTitle.text = "Select a Chapter"
        btnBack.visibility = View.VISIBLE

        filteredChapters = book.audioFileList
        val recyclerView = findViewById<RecyclerView>(R.id.recycler_chapters)
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = ChapterAdapter(filteredChapters) { file ->
            selectedChapter = file
            showSegmentPicker()
        }
    }

    // ── Segment Picker ─────────────────────────────────────────────────────

    private fun showSegmentPicker() {
        val chapter = selectedChapter ?: return
        showStep(Step.SEGMENT_PICKER)
        tvTitle.text = "Pick Segment"
        btnBack.visibility = View.VISIBLE

        findViewById<TextView>(R.id.tv_duration).text = "Duration: ${formatTime(chapter.durationinSecs)}"
        findViewById<TextView>(R.id.tv_chapter_name).text = chapter.name

        val slider: Slider = findViewById(R.id.slider_segment)
        slider.stepSize = 0f
        slider.valueFrom = 0f
        slider.valueTo = (chapter.durationinSecs - ClipDuration).coerceAtLeast(0.1f)
        slider.value = 0f

        updatePositionText(slider.value, findViewById(R.id.tv_position))

        slider.addOnChangeListener { _, value, _ ->
            updatePositionText(value, findViewById(R.id.tv_position))
            stopPreview()
            findViewById<Button>(R.id.btn_preview).text = "Preview"
        }

        findViewById<Button>(R.id.btn_preview).setOnClickListener {
            if (mediaPlayer != null) {
                stopPreview()
                findViewById<Button>(R.id.btn_preview).text = "Preview"
            } else {
                startPreview(chapter, slider.value)
                findViewById<Button>(R.id.btn_preview).text = "Stop"
            }
        }

        findViewById<Button>(R.id.btn_capture).setOnClickListener {
            val book = selectedBook ?: return@setOnClickListener
            val chapter = selectedChapter ?: return@setOnClickListener
            val startVal = slider.value

            val input = EditText(this)
            input.hint = "Voice Name"
            if (book.narrator.isNotBlank()) {
                input.text.append(book.narrator)
            } else {
                val safeName = book.name.replace("[^a-zA-Z0-9\\-_.]".toRegex(), "_")
                input.text.append("clone_$safeName")
            }

            AlertDialog.Builder(this)
                .setTitle(R.string.msg_name_your_voice)
                .setView(input)
                .setPositiveButton(R.string.msg_clone) { _, _ ->
                    val name = input.text.toString().ifBlank { "Cloned Voice" }
                    startExtractionFlow(chapter, startVal, name)
                }
                .setNegativeButton(R.string.msg_cancel, null)
                .show()
        }
    }

    private fun updatePositionText(value: Float, textView: TextView) {
        textView.text = "Start: ${formatTime(value)} → End: ${formatTime(value + ClipDuration)}"
    }

    private var previewStopHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val stopPreviewRunnable = Runnable {
        stopPreview()
        findViewById<Button>(R.id.btn_preview).text = "Preview"
    }

    private fun startPreview(chapter: AudioFile, startPosition: Float) {
        try {
            stopPreview()
            mediaPlayer = MediaPlayer().apply {
                setDataSource(this@AudiobookVoiceSourceActivity, Uri.parse(chapter.path))
                prepare()
                // IMPORTANT: M4B chapters have a startTimeMs offset
                val absoluteStartMs = (chapter.startTimeMs + (startPosition * 1000)).toInt()
                seekTo(absoluteStartMs)
                start()
                setOnCompletionListener {
                    mediaPlayer = null
                    findViewById<Button>(R.id.btn_preview).text = "Preview"
                    previewStopHandler.removeCallbacks(stopPreviewRunnable)
                }
            }
            previewStopHandler.postDelayed(stopPreviewRunnable, (ClipDuration*1000).toLong())
        } catch (e: Exception) {
            Log.e("AudiobookVoiceSource", "Preview failed", e)
            Toast.makeText(this, R.string.msg_could_not_start_preview, Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopPreview() {
        previewStopHandler.removeCallbacks(stopPreviewRunnable)
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
    }

    // ── Extraction & Cloning ───────────────────────────────────────────────

    private fun startExtractionFlow(chapter: AudioFile, startSeconds: Float, voiceName: String) {
        val sharedPrefs = getSharedPreferences(
            getString(R.string.preferences_open_books),
            Context.MODE_PRIVATE,
        )
        val language = PocketTtsLanguage.fromCode(
            sharedPrefs.getString("tts_language", "en") ?: "en"
        )
        TtsCoreDownloadConfirmation.requestIfNeeded(
            context = this,
            language = language,
            onReady = { allowCoreModelDownload ->
                beginExtractionFlow(
                    chapter,
                    startSeconds,
                    voiceName,
                    language,
                    allowCoreModelDownload,
                )
            },
        )
    }

    private fun beginExtractionFlow(
        chapter: AudioFile,
        startSeconds: Float,
        voiceName: String,
        language: PocketTtsLanguage,
        allowCoreModelDownload: Boolean,
    ) {
        showStep(Step.CLONING_PROGRESS)
        tvTitle.text = "Cloning..."
        btnBack.visibility = View.GONE
        
        val progressBar: LinearProgressIndicator = findViewById(R.id.progress_extraction)
        progressBar.isIndeterminate = true
        
        // Correct offset for M4B
        val absoluteStartSeconds = (chapter.startTimeMs / 1000f) + startSeconds
        extractAndClone(
            chapter,
            absoluteStartSeconds,
            voiceName,
            language,
            allowCoreModelDownload,
        )
    }

    private fun extractAndClone(
        chapter: AudioFile,
        startSeconds: Float,
        customVoiceName: String,
        language: PocketTtsLanguage,
        allowCoreModelDownload: Boolean,
    ) {
        CoroutineScope(Dispatchers.IO).launch {
            val voicesDir = File(applicationContext.filesDir, "pocket_tts/voices")
            if (!voicesDir.exists()) voicesDir.mkdirs()

            val safeVoiceName = customVoiceName.replace("[^a-zA-Z0-9\\-_]".toRegex(), "_")
            val fileName = "${safeVoiceName}.wav"
            
            val progressBar: LinearProgressIndicator = findViewById(R.id.progress_extraction)
            val statusLabel: TextView = findViewById(R.id.tv_progress_status)
            val label: TextView = findViewById(R.id.tv_extraction_label)

            AudioSegmentExtractor.extractSegment(
                context = applicationContext,
                uri = Uri.parse(chapter.path),
                startSeconds = startSeconds,
                durationSeconds = ClipDuration,
                outputDir = voicesDir,
                outputFileName = fileName,
                listener = object : AudioSegmentExtractor.ProgressListener {
                    override fun onProgress(percent: Int) {
                        runOnUiThread {
                            progressBar.isIndeterminate = false
                            progressBar.progress = percent
                            label.text = "Extracting audio: $percent%"
                        }
                    }

                    override fun onComplete(wavPath: String) {
                        runOnUiThread {
                            statusLabel.text = "Initializing Cloning..."
                            progressBar.isIndeterminate = true
                            val preparationDialog = TtsPreparationDialog(this@AudiobookVoiceSourceActivity)
                            preparationDialog.show()

                            CoroutineScope(Dispatchers.IO).launch {
                                val sharedPrefs = getSharedPreferences(
                                    getString(R.string.preferences_open_books),
                                    Context.MODE_PRIVATE,
                                )
                                val generatedVoice = try {
                                    VoiceManager(applicationContext).resolveVoiceFile(
                                        safeVoiceName,
                                        language,
                                        preparationDialog.listener,
                                        allowCoreModelDownload,
                                    )
                                } catch (e: Exception) {
                                    Log.e("AudiobookVoiceSource", "Voice preparation failed", e)
                                    null
                                }

                                // The native layer has finished reading the temporary source.
                                File(wavPath).delete()

                                runOnUiThread {
                                    preparationDialog.dismiss()
                                    if (generatedVoice != null) {
                                        sharedPrefs.edit {
                                            putString("tts_voice", safeVoiceName)
                                        }
                                        Toast.makeText(this@AudiobookVoiceSourceActivity, R.string.msg_voice_cloning_successful, Toast.LENGTH_LONG).show()
                                        finish()
                                    } else {
                                        AlertDialog.Builder(this@AudiobookVoiceSourceActivity)
                                            .setTitle(R.string.msg_voice_cloning_failed)
                                            .setMessage(getString(R.string.tts_generation_failed))
                                            .setPositiveButton(R.string.msg_ok, null)
                                            .show()
                                    }
                                }
                            }
                        }
                    }

                    override fun onError(message: String) {
                        runOnUiThread {
                            AlertDialog.Builder(this@AudiobookVoiceSourceActivity)
                                .setTitle(R.string.msg_extraction_failed)
                                .setMessage(message)
                                .setPositiveButton(R.string.msg_ok) { _, _ -> showBookList() }
                                .show()
                        }
                    }
                }
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopPreview()
    }

    companion object {
        fun createIntent(context: Context): Intent {
            return Intent(context, AudiobookVoiceSourceActivity::class.java)
        }
    }
}

// ── Book Adapter ─────────────────────────────────────────────────────────────

private class BookAdapter(
    private var books: List<AudioBookAndFiles>,
    private val onItemClick: (AudioBook) -> Unit
) : RecyclerView.Adapter<BookAdapter.ViewHolder>() {

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.tv_book_title)
        val author: TextView = view.findViewById(R.id.tv_book_author)
        val cover: ImageView = view.findViewById(R.id.iv_cover)
    }

    fun updateList(newList: List<AudioBookAndFiles>) {
        books = newList
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_audiobook_voice_source, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val entity = books[position].book
        val files = books[position].bookFiles
        holder.title.text = entity.name
        holder.author.text = entity.author
        
        if (entity.imageURL.isNotEmpty()) {
            val file = File(entity.imageURL)
            if (file.exists()) {
                holder.cover.setImageURI(Uri.fromFile(file))
            } else {
                holder.cover.setImageResource(R.drawable.book_default)
            }
        } else {
            holder.cover.setImageResource(R.drawable.book_default)
        }

        holder.itemView.setOnClickListener {
            val audioBook = AudioBook().apply {
                audioBookId = entity.audioBookId
                name = entity.name
                author = entity.author
                narrator = entity.narrator
                albumArt = entity.image
                source = entity.source
                currentIndex = entity.currentIndex
                addedOn = entity.addedOn
                size = 0
                isFinished = entity.isFinished
                collectionId = entity.collectionId
                audioFileList = LinkedList(files.map { file ->
                    AudioFile(
                        id = file.id.toLong(),
                        index = file.index ?: 0,
                        path = file.path,
                        name = file.name,
                        durationinSecs = file.durationInSecs,
                        elapsedSeconds = file.elapsedSeconds,
                        audioBookId = file.audioBookId,
                        startTimeMs = file.startTimeMs,
                        size = file.size
                    )
                })
            }
            onItemClick(audioBook)
        }
    }

    override fun getItemCount() = books.size
}

// ── Chapter Adapter ──────────────────────────────────────────────────────────

private class ChapterAdapter(
    private var chapters: List<AudioFile>,
    private val onItemClick: (AudioFile) -> Unit
) : RecyclerView.Adapter<ChapterAdapter.ViewHolder>() {

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.tv_book_title)
        val duration: TextView = view.findViewById(R.id.tv_book_author)
        val cover: ImageView = view.findViewById(R.id.iv_cover)
    }

    fun updateList(newList: List<AudioFile>) {
        chapters = newList
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_audiobook_voice_source, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val chapter = chapters[position]
        holder.title.text = chapter.name
        holder.duration.text = formatTime(chapter.durationinSecs)
        holder.cover.setImageResource(R.drawable.ic_chapters)
        holder.itemView.setOnClickListener { onItemClick(chapter) }
    }

    override fun getItemCount() = chapters.size
}

private fun formatTime(seconds: Float): String {
    val h = (seconds / 3600).toInt()
    val m = ((seconds % 3600) / 60).toInt()
    val s = (seconds % 60).toInt()
    return if (h > 0) {
        String.format(Locale.getDefault(), "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.getDefault(), "%d:%02d", m, s)
    }
}
