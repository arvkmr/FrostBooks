package com.krossreg.frostbooksplayer.ui.fragments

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
import androidx.fragment.app.viewModels
import androidx.navigation.NavOptions
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.objects.PlayListener
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.core.objects.StateListener
import com.krossreg.frostbooksplayer.ui.viewmodels.BookTracksViewModel
import com.krossreg.frostbooksplayer.ui.adapters.ChapterRecyclerAdapter
import com.krossreg.frostbooksplayer.ui.showAudiobookOptionsDialog
import com.krossreg.frostbooksplayer.ui.showDeleteWithFilesDialog
import com.krossreg.frostbooksplayer.utils.ImageUtils
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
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
        val bookOptionsButton = view.findViewById<View>(R.id.bookOptionsButton)
        bookOptionsButton.visibility = View.GONE

        bookOptionsButton.setOnClickListener {
            viewModel.bookTracks.value?.let(::showBookContextMenu)
        }

        viewModel.bookTracks.observe(viewLifecycleOwner) { currentBook ->
            bookOptionsButton.visibility = if (currentBook != null) View.VISIBLE else View.GONE
            if (currentBook != null) {
                // Sync with player if this is the active book to get live progress
                val activeBook = player.getCurrentBook()
                if (activeBook != null && activeBook.audioBookId == currentBook.audioBookId) {
                    for (playerFile in activeBook.audioFileList) {
                        currentBook.audioFileList.find { it.path == playerFile.path && it.startTimeMs == playerFile.startTimeMs }?.let {
                            it.elapsedSeconds = playerFile.elapsedSeconds
                        }
                    }
                }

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

                    books.firstOrNull { it.albumArtURL.isNotEmpty() }?.let {
                        loadCover(it.albumArtURL, trackCover)
                    }
                }

                adapter?.setBooks(books)
                adapter?.setOnBookClick { book ->
                    player.play(book)
                    navigateToPlayer()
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
                    navigateToPlayer()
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
                navigateToPlayer()
            }
        }

        trackCover.setOnClickListener { startPlayback() }

        val floatingPlayButton = view.findViewById<View>(R.id.floatingPlayButton)
        floatingPlayButton.setOnClickListener { startPlayback() }

        updateFloatingPlayButtonVisibility(view)
    }

    private fun showBookContextMenu(book: AudioBook) {
        showAudiobookOptionsDialog(
            context = requireContext(),
            book = book,
            onToggleFavorite = { viewModel.toggleFavorite(book) },
            onToggleCompleted = { viewModel.toggleCompleted(book) },
            onClearProgress = { viewModel.clearProgress(book) },
            onDelete = { showDeleteDialog(book) }
        )
    }

    private fun showDeleteDialog(book: AudioBook) {
        val fileUris = book.audioFileList.map { it.path }
        showDeleteWithFilesDialog(
            context = requireContext(),
            itemName = book.name,
            typeLabel = "Book",
            fileUris = fileUris,
            onDeleteLibraryOnly = {
                viewModel.deleteBook(book, ::navigateBackAfterDelete)
            },
            onDeleteWithFiles = {
                viewModel.deleteBookWithFiles(book, fileUris, ::navigateBackAfterDelete)
            },
            onDismissNoAction = {}
        )
    }

    private fun navigateBackAfterDelete() {
        if (isAdded) {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }
    }

    private fun navigateToPlayer() {
        val navController = findNavController()
        val playerInBackStack = try {
            navController.getBackStackEntry(R.id.navigation_player)
            true
        } catch (e: IllegalArgumentException) {
            false
        }
        if (playerInBackStack) {
            // Came from player → chapters: just pop back to the existing player entry
            navController.popBackStack(R.id.navigation_tracks, true)
        } else {
            // Came from library → chapters: navigate to player and drop chapters from the stack
            navController.navigate(
                R.id.navigation_player,
                null,
                NavOptions.Builder().setPopUpTo(R.id.navigation_tracks, true).build()
            )
        }
    }

    private fun updateFloatingPlayButtonVisibility(rootView: View? = null) {
        val v = rootView ?: view
        val floatingPlayButton = v?.findViewById<View>(R.id.floatingPlayButton)
        floatingPlayButton?.visibility = if (bookId != -1L) View.VISIBLE else View.GONE
    }

    override fun onProgressUpdate(
        file: AudioFile,
        book: AudioBook,
        elapsedTime: Float,
        duration: Float,
        totalElapsedTime: Float,
        totalDuration: Float
    ) {
        activity?.runOnUiThread {
            val currentBook = viewModel.bookTracks.value
            if (currentBook != null && currentBook.audioBookId == book.audioBookId) {
                // Update the specific file progress in our local ViewModel book object
                currentBook.audioFileList.find { it.path == file.path && it.startTimeMs == file.startTimeMs }?.let {
                    it.elapsedSeconds = elapsedTime
                }

                adapter?.notifyDataSetChanged()

                // Also update top overview labels
                // Use per-chapter elapsedSeconds sum rather than totalElapsedTime,
                // which can briefly spike when calculateTotalElapsed references a
                // stale chapter due to an onMediaItemTransition race condition.
                val actualTotalElapsed = currentBook.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
                val remainingTotal = totalDuration - actualTotalElapsed
                view?.findViewById<TextView>(R.id.totalCompTime)?.text = "${formatDuration(remainingTotal)} left"

                val completedCount = currentBook.audioFileList.count { it.elapsedSeconds >= (it.durationinSecs - 2) && it.durationinSecs > 0 }
                view?.findViewById<TextView>(R.id.chapCompleted)?.text = "$completedCount Completed"
            }
        }
    }

    override fun onBookStarted(file: AudioFile, book: AudioBook) {
        activity?.runOnUiThread {
            updateFloatingPlayButtonVisibility()
            val currentBook = viewModel.bookTracks.value
            if (currentBook != null && currentBook.audioBookId == book.audioBookId) {
                // Sync all chapter progress from the player's book to our display book
                // This ensures "markPreviousChaptersComplete" changes are reflected
                for (playerFile in book.audioFileList) {
                    currentBook.audioFileList.find { it.path == playerFile.path && it.startTimeMs == playerFile.startTimeMs }?.let {
                        it.elapsedSeconds = playerFile.elapsedSeconds
                    }
                }

                adapter?.notifyDataSetChanged()

                // Update the completed count
                val completedCount = currentBook.audioFileList.count { it.elapsedSeconds >= (it.durationinSecs - 2) && it.durationinSecs > 0 }
                view?.findViewById<TextView>(R.id.chapCompleted)?.text = "$completedCount Completed"

                            }
        }
    }

    override fun onStateChanged(state: State) {
        activity?.runOnUiThread {
            updateFloatingPlayButtonVisibility()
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
                val filePath = if (albumArtURL.startsWith("file://")) albumArtURL.substring(7) else albumArtURL
                val bitmap = ImageUtils.decodeSampledBitmapFromFile(filePath, 800, 800)
                if (bitmap != null) {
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

    private fun formatDuration(seconds: Float): String {
        val totalMinutes = (seconds / 60).toInt()
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return if (hours > 0) "${hours}hr ${minutes}mins" else "${minutes}mins"
    }
}
