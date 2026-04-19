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
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.krossbooksmanagerplayer.PlayerInstance
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.AudioFile
import com.krossreg.krossbooksmanagerplayer.core.PlayListener
import com.krossreg.krossbooksmanagerplayer.core.State
import com.krossreg.krossbooksmanagerplayer.core.StateListener
import com.krossreg.krossbooksmanagerplayer.core.db.AudioDatabase
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import java.io.File
import java.util.Locale

class HomeFragment : Fragment() {

    private lateinit var viewModel: HomeViewModel
    private var adapterRecent: AudioRecyclerAdapter? = null
    private var adapterFavs: AudioRecyclerAdapter? = null
    private var adapterFinished: AudioRecyclerAdapter? = null

    private var playerListener: PlayListener? = null
    private var stateListener: StateListener? = null

    // Currently playing views
    private lateinit var currentlyListeningContainer: View
    private lateinit var noContentText: View
    private lateinit var recentTitle: View
    private lateinit var favTitle: View
    private lateinit var finishedTitle: View
    private lateinit var recentNothing: View
    private lateinit var favNothing: View
    private lateinit var finishedNothing: View
    private lateinit var currentImg: ImageView
    private lateinit var currTitle: TextView
    private lateinit var currAuthor: TextView
    private lateinit var narrVal: TextView
    private lateinit var lenVal: TextView


    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.home_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        
        val database = AudioDatabase.getDatabase(requireContext())
        val repository = AudioRepository(
            database.getAudioBookDao(),
            database.getAudioFileDao(),
            database.getBookmarkDao(),
            database.getCollectionDao()
        )
        viewModel = ViewModelProvider(this, HomeViewModelFactory(repository))[HomeViewModel::class.java]

        val recentlyAddedView = view.findViewById<RecyclerView>(R.id.recently_added_view)
        val favoritesView = view.findViewById<RecyclerView>(R.id.recycler_fav)
        val finishedView = view.findViewById<RecyclerView>(R.id.recycler_view3)

        currentImg = view.findViewById(R.id.currentImg)
        currTitle = view.findViewById(R.id.currTitle)
        currAuthor = view.findViewById(R.id.currAuthor)
        narrVal = view.findViewById(R.id.narrVal)
        lenVal = view.findViewById(R.id.lenVal)

        val listener = object: AudioRecyclerAdapter.OnItemClickListener {
            override fun onItemClick(book: AudioBook) {
                PlayerInstance.getInstance().play(book)
                findNavController().navigate(R.id.navigation_player)
            }
        }

        recentlyAddedView.apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false)
            adapterRecent = AudioRecyclerAdapter()
            adapterRecent!!.addOnClickListener(listener)
            adapter = adapterRecent
        }

        favoritesView.apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false)
            adapterFavs = AudioRecyclerAdapter()
            adapterFavs!!.addOnClickListener(listener)
            adapter = adapterFavs
        }

        finishedView.apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false)
            adapterFinished = AudioRecyclerAdapter()
            adapterFinished!!.addOnClickListener(listener)
            adapter = adapterFinished
        }

        currentlyListeningContainer = view.findViewById(R.id.cc)
        noContentText = view.findViewById(R.id.no_content_text)
        recentTitle = view.findViewById(R.id.recent)
        favTitle = view.findViewById(R.id.favourites)
        finishedTitle = view.findViewById(R.id.finished)
        recentNothing = view.findViewById(R.id.recent_nothing)
        favNothing = view.findViewById(R.id.fav_nothing)
        finishedNothing = view.findViewById(R.id.finished_nothing)
        currentImg = view.findViewById(R.id.currentImg)

        viewModel.recentlyAdded.observe(viewLifecycleOwner) { books ->
            adapterRecent?.setAudioBooks(books)
            recentlyAddedView.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
            recentNothing.visibility = if (books.isEmpty()) View.VISIBLE else View.GONE
        }

        viewModel.favorites.observe(viewLifecycleOwner) { books ->
            adapterFavs?.setAudioBooks(books)
            favoritesView.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
            favNothing.visibility = if (books.isEmpty()) View.VISIBLE else View.GONE
        }

        viewModel.finished.observe(viewLifecycleOwner) { books ->
            adapterFinished?.setAudioBooks(books)
            finishedView.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
            finishedNothing.visibility = if (books.isEmpty()) View.VISIBLE else View.GONE
        }

        viewModel.lastPlayed.observe(viewLifecycleOwner) { book ->
            val player = PlayerInstance.getInstance()
            if (player.getCurrentBook() == null && book != null) {
                updateUI(book, State.READY_TO_PLAY)
            }
        }
        
        setupListeners()
    }

    private fun checkEmptyState() {
        // Removed as per request to keep titles visible and show "Nothing yet" instead of global empty state
    }

    override fun onResume() {
        super.onResume()
        val player = PlayerInstance.getInstance()
        updateUI(player.getCurrentBook(), player.state)
    }

    private fun setupListeners() {
        val player = PlayerInstance.getInstance()

        playerListener = object : PlayListener {
            override fun onProgressUpdate(file: AudioFile, book: AudioBook, elapsedTime: Float, duration: Float) {
                activity?.runOnUiThread {
                    updateRemainingTime(book)
                }
            }

            override fun onBookStarted(file: AudioFile, book: AudioBook) {
                activity?.runOnUiThread {
                    updateUI(book, player.state)
                }
            }
        }

        stateListener = StateListener { state ->
            activity?.runOnUiThread {
                updateUI(player.getCurrentBook(), state)
            }
        }

        player.addPlayListener(playerListener!!)
        player.addStateListener(stateListener!!)
    }

    private fun updateUI(book: AudioBook?, state: State) {
        if (book == null) {
            currentlyListeningContainer.visibility = View.GONE
            return
        }

        currentlyListeningContainer.visibility = View.VISIBLE
        // Update Currently Playing section
        currTitle.text = book.name
        currAuthor.text = book.author
        narrVal.text = book.narrator
        updateRemainingTime(book)

        loadCover(book.albumArtURL, currentImg)
    }

    private fun updateRemainingTime(book: AudioBook) {
        val player = PlayerInstance.getInstance()
        val currentFile = player.getCurrentFile()
        val currentPos = player.getCurrentPosition()

        var totalRemaining = 0f
        var foundCurrent = false

        for (file in book.audioFileList) {
            if (foundCurrent) {
                totalRemaining += file.durationinSecs
            } else if (currentFile != null && file.path == currentFile.path) {
                val remainingInFile = file.durationinSecs - currentPos
                totalRemaining += if (remainingInFile > 0) remainingInFile else 0f
                foundCurrent = true
            }
        }

        // If not found (maybe not started yet), show total duration
        if (!foundCurrent) {
            totalRemaining = book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
        }

        lenVal.text = formatDuration(totalRemaining)
    }

    private fun loadCover(url: String, imageView: ImageView) {
        if (url.isEmpty()) {
            imageView.setImageResource(R.drawable.book_default)
            return
        }

        try {
            val bitmap = if (url.startsWith("content://")) {
                val uri = Uri.parse(url)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(requireContext().contentResolver, uri))
                } else {
                    @Suppress("DEPRECATION")
                    MediaStore.Images.Media.getBitmap(requireContext().contentResolver, uri)
                }
            } else {
                val filePath = if (url.startsWith("file://")) url.substring(7) else url
                val file = File(filePath)
                if (file.exists()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file))
                    } else {
                        BitmapFactory.decodeFile(filePath)
                    }
                } else null
            }

            if (bitmap != null) {
                imageView.setImageBitmap(bitmap)
            } else {
                imageView.setImageResource(R.drawable.book_default)
            }
        } catch (e: Exception) {
            imageView.setImageResource(R.drawable.book_default)
        }
    }

    private fun formatDuration(seconds: Float): String {
        val totalSeconds = seconds.toInt()
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        return if (hours > 0) "${hours}hr ${minutes}min" else "${minutes}min"
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt()
        return String.format(Locale.US, "%.1f %s", bytes / Math.pow(1024.0, digitGroups.toDouble()), units[digitGroups])
    }

    override fun onDestroyView() {
        super.onDestroyView()
        playerListener?.let { PlayerInstance.getInstance().removePlayListener(it) }
        stateListener?.let { PlayerInstance.getInstance().removeStateListener(it) }
    }

    class HomeViewModelFactory(private val repository: AudioRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(HomeViewModel::class.java)) {
                return HomeViewModel(repository) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }

    companion object {
        fun newInstance() : HomeFragment{
            return HomeFragment()
        }
    }
}
