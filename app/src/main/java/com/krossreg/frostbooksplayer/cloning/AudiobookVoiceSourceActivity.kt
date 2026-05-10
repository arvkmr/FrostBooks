package com.krossreg.frostbooksplayer.cloning

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioFile
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioBookEntity
import com.krossreg.frostbooksplayer.core.db.AudioBookFileEntity
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.example.pocket_tts_engine.PocketTtsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.LinkedList

/**
 * Activity that lets the user pick an audiobook, then a chapter, then a 10-second
 * segment to extract as a WAV for voice cloning.
 *
 * Flow:
 *   1. Book list (RecyclerView)
 *   2. Chapter list (RecyclerView)
 *   3. Segment picker (slider + preview + capture)
 */
class AudiobookVoiceSourceActivity : AppCompatActivity() {

    private enum class Step { BOOK_LIST, CHAPTER_LIST, SEGMENT_PICKER }
    private var currentStep = Step.BOOK_LIST

    private var books: List<AudioBookAndFiles> = emptyList()
    private var selectedBook: AudioBook? = null
    private var selectedChapter: AudioFile? = null
    private var mediaPlayer: MediaPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_audiobook_voice_source)

        findViewById<TextView>(R.id.tv_title).text = getString(R.string.clone_voice_from_audiobook_title)

        findViewById<View>(R.id.btn_back).setOnClickListener {
            when (currentStep) {
                Step.BOOK_LIST -> finish()
                Step.CHAPTER_LIST -> showBookList()
                Step.SEGMENT_PICKER -> showChapterList()
            }
        }

        loadBooks()
    }

    private fun loadBooks() {
        CoroutineScope(Dispatchers.IO).launch {
            val database = AudioDatabase.getDatabase(applicationContext)
            val bookList = database.getAudioBookDao().getAllAudioBooksSync()
            withContext(Dispatchers.Main) {
                books = bookList
                if (books.isEmpty()) {
                    AlertDialog.Builder(this@AudiobookVoiceSourceActivity)
                        .setTitle("No Audiobooks")
                        .setMessage("No audiobooks found. Please sync your library first.")
                        .setPositiveButton("OK") { _, _ -> finish() }
                        .show()
                } else {
                    showBookList()
                }
            }
        }
    }

    // ── Book List ──────────────────────────────────────────────────────────

    private fun showBookList() {
        currentStep = Step.BOOK_LIST
        updateTitle("Select an Audiobook")
        findViewById<View>(R.id.btn_back).visibility = View.GONE
        findViewById<View>(R.id.recycler_view).visibility = View.VISIBLE
        findViewById<View>(R.id.segment_picker_container).visibility = View.GONE

        val recyclerView = findViewById<RecyclerView>(R.id.recycler_view)
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = BookAdapter(books) { book ->
            selectedBook = book
            showChapterList()
        }
    }

    // ── Chapter List ───────────────────────────────────────────────────────

    private fun showChapterList() {
        val book = selectedBook ?: return
        currentStep = Step.CHAPTER_LIST
        updateTitle("Select a Chapter – ${book.name}")
        findViewById<View>(R.id.btn_back).visibility = View.VISIBLE
        findViewById<View>(R.id.recycler_view).visibility = View.VISIBLE
        findViewById<View>(R.id.segment_picker_container).visibility = View.GONE

        val recyclerView = findViewById<RecyclerView>(R.id.recycler_view)
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = ChapterAdapter(book.audioFileList) { file ->
            selectedChapter = file
            showSegmentPicker()
        }
    }

    // ── Segment Picker ─────────────────────────────────────────────────────

    private fun showSegmentPicker() {
        val chapter = selectedChapter ?: return
        currentStep = Step.SEGMENT_PICKER
        updateTitle("Pick Segment – ${chapter.name}")
        findViewById<View>(R.id.btn_back).visibility = View.VISIBLE
        findViewById<View>(R.id.recycler_view).visibility = View.GONE
        findViewById<View>(R.id.segment_picker_container).visibility = View.VISIBLE

        findViewById<TextView>(R.id.tv_duration).text = "Duration: ${formatTime(chapter.durationinSecs)}"
        findViewById<TextView>(R.id.tv_chapter_name).text = chapter.name

        val slider: Slider = findViewById(R.id.slider_segment)
        slider.valueFrom = 0f
        slider.valueTo = (chapter.durationinSecs - 10f).coerceAtLeast(0f)
        slider.value = 0f
        slider.stepSize = 0f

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
            val slider: Slider = findViewById(R.id.slider_segment)
            val startVal = slider.value

            val narrator = book.narrator

                val input = EditText(this)
                input.hint = "Voice Name"
                if(narrator.isNotBlank()){
                    input.text.append( narrator)
                } else {
                    val safeName = book.name.replace("[^a-zA-Z0-9\\-_.]".toRegex(), "_")
                    val fileName = "clone_${safeName}"
                    input.text.append(fileName)
                }
                AlertDialog.Builder(this)
                    .setTitle("Name your voice")
                    .setView(input)
                    .setPositiveButton("Clone") { _, _ ->
                        val name = input.text.toString().ifBlank { "Cloned Voice" }
                        startExtractionFlow(book, chapter, startVal, name)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()

        }
    }

    private fun startExtractionFlow(book: AudioBook, chapter: AudioFile, startSeconds: Float, voiceName: String) {
        findViewById<Button>(R.id.btn_capture).isEnabled = false
        findViewById<Button>(R.id.btn_preview).isEnabled = false
        findViewById<LinearProgressIndicator>(R.id.progress_extraction).isIndeterminate = true
        findViewById<LinearProgressIndicator>(R.id.progress_extraction).visibility = View.VISIBLE

        extractAndClone(book, chapter, startSeconds, voiceName)
    }

    private fun updatePositionText(value: Float, textView: TextView) {
        textView.text = "Start: ${formatTime(value)} → End: ${formatTime(value + 10f)}"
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
                seekTo((startPosition * 1000).toInt())
                start()
                setOnCompletionListener {
                    mediaPlayer = null
                    findViewById<Button>(R.id.btn_preview).text = "Preview"
                    previewStopHandler.removeCallbacks(stopPreviewRunnable)
                }
            }
            // Stop after 10 seconds
            previewStopHandler.postDelayed(stopPreviewRunnable, 10000)
        } catch (e: Exception) {
            Log.e("AudiobookVoiceSource", "Preview failed", e)
            Toast.makeText(this, "Could not start preview", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopPreview() {
        previewStopHandler.removeCallbacks(stopPreviewRunnable)
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
    }

    private fun extractAndClone(book: AudioBook, chapter: AudioFile, startSeconds: Float, customVoiceName: String) {
        CoroutineScope(Dispatchers.IO).launch {
            val voicesDir = File(applicationContext.filesDir, "pocket_tts/voices")
            if (!voicesDir.exists()) voicesDir.mkdirs()

            val safeVoiceName = customVoiceName.replace("[^a-zA-Z0-9\\-_]".toRegex(), "_")
            val fileName = "$safeVoiceName.wav"
            val uri = Uri.parse(chapter.path)

            val result = AudioSegmentExtractor.extractSegment(
                context = applicationContext,
                uri = uri,
                startSeconds = startSeconds,
                durationSeconds = 10f,
                outputDir = voicesDir,
                outputFileName = fileName,
                listener = object : AudioSegmentExtractor.ProgressListener {
                    override fun onProgress(percent: Int) {
                        runOnUiThread {
                            findViewById<LinearProgressIndicator>(R.id.progress_extraction).progress = percent
                        }
                    }

                    override fun onComplete(wavPath: String) {
                        runOnUiThread {
                            Toast.makeText(applicationContext, "Audio extracted! Generating versions and cloning...", Toast.LENGTH_SHORT).show()
                        }
                        
                        CoroutineScope(Dispatchers.IO).launch {
                            val normalFileName = "${safeVoiceName}_normal.wav"
                            val fastFileName = "${safeVoiceName}_fast.wav"
                            val veryFastFileName = "${safeVoiceName}_very_fast.wav"

                            val normalFile = File(voicesDir, normalFileName)
                            val fastFile = File(voicesDir, fastFileName)
                            val veryFastFile = File(voicesDir, veryFastFileName)

                            // 1.0x - Normal
                            File(wavPath).renameTo(normalFile)
                            
                            // 1.15x - Fast
                            AudioSegmentExtractor.changeSpeed(normalFile, fastFile, 1.15f)
                            
                            // 1.4x - Very Fast
                            AudioSegmentExtractor.changeSpeed(normalFile, veryFastFile, 1.4f)

                            val ttsManager = PocketTtsManager.getInstance(applicationContext)
                            
                            // Trigger voice cloning sequentially to ensure each one completes
                            ttsManager.cloneVoice(normalFileName)
                            ttsManager.cloneVoice(fastFileName)
                            ttsManager.cloneVoice(veryFastFileName)

                            runOnUiThread {
                                Toast.makeText(applicationContext, "Cloning complete for 3 voice versions", Toast.LENGTH_LONG).show()
                                finish()
                            }
                        }
                    }

                    override fun onError(message: String) {
                        runOnUiThread {
                            AlertDialog.Builder(this@AudiobookVoiceSourceActivity)
                                .setTitle("Extraction Failed")
                                .setMessage(message)
                                .setPositiveButton("OK") { _, _ -> finish() }
                                .show()
                        }
                    }
                }
            )

            if (result == null) {
                runOnUiThread {
                    AlertDialog.Builder(this@AudiobookVoiceSourceActivity)
                        .setTitle("Extraction Failed")
                        .setMessage("Could not extract audio segment.")
                        .setPositiveButton("OK") { _, _ -> finish() }
                        .show()
                }
            }
        }
    }

    private fun updateTitle(title: String) {
        findViewById<TextView>(R.id.tv_title).text = title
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
    private val books: List<AudioBookAndFiles>,
    private val onItemClick: (AudioBook) -> Unit
) : RecyclerView.Adapter<BookAdapter.ViewHolder>() {

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.tv_book_title)
        val author: TextView = view.findViewById(R.id.tv_book_author)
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
        holder.itemView.setOnClickListener {
            val audioBook = AudioBook().apply {
                audioBookId = entity.audioBookId
                name = entity.name
                author = entity.author
                narrator = entity.narrator
                albumArt = entity.image
                source = entity.source
                currentIndex = entity.currentIndex
                isLiked = entity.isLiked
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
    private val chapters: LinkedList<AudioFile>,
    private val onItemClick: (AudioFile) -> Unit
) : RecyclerView.Adapter<ChapterAdapter.ViewHolder>() {

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.tv_book_title)
        val duration: TextView = view.findViewById(R.id.tv_book_author)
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
        holder.itemView.setOnClickListener { onItemClick(chapter) }
    }

    override fun getItemCount() = chapters.size
}

private fun formatTime(seconds: Float): String {
    val m = seconds / 60
    val s = (seconds % 60).toInt()
    return "${m.toInt()}:${String.format("%02d", s)}"
}
