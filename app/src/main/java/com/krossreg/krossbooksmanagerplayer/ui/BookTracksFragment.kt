package com.krossreg.krossbooksmanagerplayer.ui

import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.krossbooksmanagerplayer.PlayerInstance
import com.krossreg.krossbooksmanagerplayer.R
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.AudioBookPlayer
import com.krossreg.krossbooksmanagerplayer.core.AudioFile
import com.krossreg.krossbooksmanagerplayer.core.PlayListener
import com.krossreg.krossbooksmanagerplayer.core.State
import com.krossreg.krossbooksmanagerplayer.core.StateListener
import java.io.File

class BookTracksFragment : Fragment(), PlayListener, StateListener {

    private lateinit var player: AudioBookPlayer
    private var adapter: ChapterRecyclerAdapter? = null
    private val viewModel: BookTracksViewModel by viewModels()

    private var bookId: Long = -1L
    private var authorName: String? = null
    private var collectionId: Long = -1L

    companion object{
          fun newInstance() = BookTracksFragment()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        player = PlayerInstance.getInstance()
        player.addPlayListener(this)
        player.addStateListener(this)
        
        arguments?.let {
            bookId = it.getLong("bookId", -1L)
            authorName = it.getString("author")
            collectionId = it.getLong("collectionId", -1L)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.book_tracks, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val chapRecyclerView = view.findViewById<RecyclerView>(R.id.chaprecycler_view)
        adapter = ChapterRecyclerAdapter()
        chapRecyclerView.apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = this@BookTracksFragment.adapter
        }

        val trackTitle = view.findViewById<TextView>(R.id.trackTitle)
        val trackAuthor = view.findViewById<TextView>(R.id.trackauthor)
        val trackCover = view.findViewById<ImageView>(R.id.trackCover)
        val totalChapters = view.findViewById<TextView>(R.id.totalChapters)
        val totalChapTime = view.findViewById<TextView>(R.id.totalChapTime)
        val chapCompleted = view.findViewById<TextView>(R.id.chapCompleted)
        val totalCompTime = view.findViewById<TextView>(R.id.totalCompTime)
        val playOnCover = view.findViewById<ImageView>(R.id.playOnCover)

        viewModel.bookTracks.observe(viewLifecycleOwner) { currentBook ->
            if (currentBook != null) {
                trackTitle.text = currentBook.name
                trackAuthor.text = currentBook.author
                loadCover(currentBook.albumArtURL, trackCover)

                val fileList = currentBook.audioFileList
                adapter?.setChapters(fileList)

                totalChapters.text = "${fileList.size} Chapters"

                val totalDurationSecs = fileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
                totalChapTime.text = formatDuration(totalDurationSecs)

                val completedCount = fileList.count { it.elapsedSeconds >= (it.durationinSecs - 2) && it.durationinSecs > 0 }
                chapCompleted.text = "$completedCount Completed"

                val elapsedTotal = fileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
                val remainingTotal = totalDurationSecs - elapsedTotal
                totalCompTime.text = "${formatDuration(remainingTotal)} left"
                
                updatePlayButtonVisibility(currentBook, playOnCover)
            }
        }

        viewModel.books.observe(viewLifecycleOwner) { books ->
            if (books.isNotEmpty()) {
                if (authorName != null) {
                    trackTitle.text = authorName
                    trackAuthor.text = "Author"
                    totalChapters.text = "${books.size} Books"
                    totalChapTime.visibility = View.GONE
                    chapCompleted.visibility = View.GONE
                    totalCompTime.visibility = View.GONE
                    playOnCover.visibility = View.GONE
                    
                    books.firstOrNull { it.albumArtURL.isNotEmpty() }?.let {
                        loadCover(it.albumArtURL, trackCover)
                    }
                } else if (collectionId != -1L) {
                    val collectionName = arguments?.getString("collectionName") ?: "Collection"
                    trackTitle.text = collectionName
                    trackAuthor.text = "Collection"
                    totalChapters.text = "${books.size} Books"
                    totalChapTime.visibility = View.GONE
                    chapCompleted.visibility = View.GONE
                    totalCompTime.visibility = View.GONE
                    playOnCover.visibility = View.GONE

                    books.firstOrNull { it.albumArtURL.isNotEmpty() }?.let {
                        loadCover(it.albumArtURL, trackCover)
                    }
                }

                adapter?.setBooks(books)
                adapter?.setOnBookClick { book ->
                    player.play(book)
                    findNavController().navigate(R.id.navigation_player)
                }
            }
        }

        if (bookId != -1L) {
            viewModel.loadBookTracks(bookId)
        } else if (authorName != null) {
            viewModel.loadBooksByAuthor(authorName!!)
        } else if (collectionId != -1L) {
            viewModel.loadBooksInCollection(collectionId)
        } else {
            // Fallback to current player book if no ID passed (for backward compatibility during transition)
            player.getCurrentBook()?.let {
                viewModel.loadBookTracks(it.audioBookId)
            }
        }

        adapter?.setOnItemClick { chapter ->
            val book = viewModel.bookTracks.value
            if (book != null) {
                val index = book.audioFileList.indexOf(chapter)
                if (index != -1) {
                    player.play(book)
                    player.playTrack(index)
                    findNavController().navigate(R.id.navigation_player)
                }
            }
        }

        view.findViewById<View>(R.id.previous).setOnClickListener {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }

        val startPlayback = {
            val book = viewModel.bookTracks.value
            if (book != null) {
                player.play(book)
                findNavController().navigate(R.id.navigation_player)
            }
        }

        playOnCover.setOnClickListener { startPlayback() }
        trackCover.setOnClickListener { startPlayback() }
    }

    override fun onResume() {
        super.onResume()
        viewModel.bookTracks.value?.let { currentBook ->
            view?.findViewById<ImageView>(R.id.playOnCover)?.let { updatePlayButtonVisibility(currentBook, it) }
        }
    }

    private fun updatePlayButtonVisibility(book: AudioBook, playButton: ImageView) {
        val activeBook = player.getCurrentBook()
        if (activeBook != null && activeBook.audioBookId == book.audioBookId && player.state == State.PLAYING) {
            playButton.visibility = View.GONE
        } else {
            playButton.visibility = View.VISIBLE
        }
    }

    override fun onProgressUpdate(
        file: AudioFile,
        book: AudioBook,
        elapsedTime: Float,
        duration: Float
    ) {
        activity?.runOnUiThread {
            val currentBook = viewModel.bookTracks.value
            if (currentBook != null && currentBook.audioBookId == book.audioBookId) {
                // Update specific file progress in the list
                val updatedList = currentBook.audioFileList.map { 
                    if (it.path == file.path && it.startTimeMs == file.startTimeMs) {
                        it.elapsedSeconds = elapsedTime
                    }
                    it
                }
                adapter?.setChapters(updatedList)
                
                // Also update top overview labels if the total progress changed
                val totalDurationSecs = updatedList.sumOf { it.durationinSecs.toDouble() }.toFloat()
                val elapsedTotal = updatedList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
                val remainingTotal = totalDurationSecs - elapsedTotal
                
                view?.findViewById<TextView>(R.id.totalCompTime)?.text = "${formatDuration(remainingTotal)} left"
                
                val completedCount = updatedList.count { it.elapsedSeconds >= (it.durationinSecs - 2) && it.durationinSecs > 0 }
                view?.findViewById<TextView>(R.id.chapCompleted)?.text = "$completedCount Completed"
            }
        }
    }

    override fun onBookStarted(file: AudioFile, book: AudioBook) {
        activity?.runOnUiThread {
            val currentBook = viewModel.bookTracks.value
            if (currentBook != null && currentBook.audioBookId == book.audioBookId) {
                adapter?.setChapters(book.audioFileList)
                
                // Update the completed count when a new chapter starts
                val completedCount = book.audioFileList.count { it.elapsedSeconds >= (it.durationinSecs - 2) && it.durationinSecs > 0 }
                view?.findViewById<TextView>(R.id.chapCompleted)?.text = "$completedCount Completed"

                view?.findViewById<ImageView>(R.id.playOnCover)?.let { updatePlayButtonVisibility(currentBook, it) }
            }
        }
    }

    override fun onStateChanged(state: State) {
        activity?.runOnUiThread {
            val currentBook = viewModel.bookTracks.value
            if (currentBook != null) {
                view?.findViewById<ImageView>(R.id.playOnCover)?.let { updatePlayButtonVisibility(currentBook, it) }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        player.removePlayListener(this)
        player.removeStateListener(this)
    }

    private fun loadCover(albumArtURL: String, imageView: ImageView) {
        if (albumArtURL.isEmpty()) {
            imageView.setImageResource(R.drawable.book_default)
            return
        }

        try {
            val uri = Uri.parse(albumArtURL)
            if (albumArtURL.startsWith("content://") || albumArtURL.startsWith("file://")) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val source = ImageDecoder.createSource(requireContext().contentResolver, uri)
                    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                        decoder.setTargetSize(800, 800)
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                    imageView.setImageBitmap(bitmap)
                } else {
                    @Suppress("DEPRECATION")
                    val bitmap = MediaStore.Images.Media.getBitmap(requireContext().contentResolver, uri)
                    imageView.setImageBitmap(bitmap)
                }
            } else {
                val imgFile = File(albumArtURL)
                if (imgFile.exists()) {
                    val options = BitmapFactory.Options().apply {
                        inJustDecodeBounds = true
                    }
                    BitmapFactory.decodeFile(albumArtURL, options)
                    options.inSampleSize = calculateInSampleSize(options, 800, 800)
                    options.inJustDecodeBounds = false
                    val bitmap = BitmapFactory.decodeFile(albumArtURL, options)
                    imageView.setImageBitmap(bitmap)
                } else {
                    imageView.setImageResource(R.drawable.book_default)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            imageView.setImageResource(R.drawable.book_default)
        }
    }

    private fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
        val (height: Int, width: Int) = options.outHeight to options.outWidth
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight: Int = height / 2
            val halfWidth: Int = width / 2
            while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    private fun formatDuration(seconds: Float): String {
        val totalMinutes = (seconds / 60).toInt()
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return if (hours > 0) "${hours}hr ${minutes}mins" else "${minutes}mins"
    }
}