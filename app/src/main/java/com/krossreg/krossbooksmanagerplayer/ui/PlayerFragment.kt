package com.krossreg.krossbooksmanagerplayer.ui

import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.krossreg.krossbooksmanagerplayer.PlayerInstance
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.AudioFile
import com.krossreg.krossbooksmanagerplayer.core.PlayListener
import com.krossreg.krossbooksmanagerplayer.core.State
import com.krossreg.krossbooksmanagerplayer.core.StateListener
import kotlinx.android.synthetic.main.player_fragment.*
import android.widget.Toast

/**
 * A simple [Fragment] subclass.
 * Use the [PlayerFragment.newInstance] factory method to
 * create an instance of this fragment.
 */
class PlayerFragment : Fragment(), PlayListener, StateListener {

    private lateinit var player: com.krossreg.krossbooksmanagerplayer.core.AudioBookPlayer

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        player = PlayerInstance.getInstance()
        player.addPlayListener(this)
        player.addStateListener(this)
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.player_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        
        // Setup button click listeners
        stopBtn.setOnClickListener {
            if (player.state == State.PLAYING) {
                player.pause()
            } else {
                player.play()
            }
        }
        
        backBtn.setOnClickListener {
            player.seekCurrentBookBy(-15f)
        }
        
        forwardBtn.setOnClickListener {
            player.seekCurrentBookBy(15f)
        }
        
        // Skip button (leftRotate) is used for skipping
        leftRotate.setOnClickListener {
            player.skip()
        }
        
        rightRotate.setOnClickListener {
            // Previous track functionality
            player.previous()
        }
        
        bookmark.setOnClickListener {
            val currentBook = player.getCurrentBook()
            val currentFile = player.getCurrentFile()
            val currentPosition = player.getCurrentPosition()
            
            Toast.makeText(
                context, 
                "Bookmark created at ${String.format("%.1f", currentPosition)}s", 
                Toast.LENGTH_SHORT
            ).show()
            
            val bookmark = player.createBookmark("My bookmark")
            val bookmarkEntity = Bookmark.toEntity(bookmark)
            
            val database = AudioDatabase.getDatabase(requireContext())
            val repository = AudioRepository(
                database.getAudioBookDao(),
                database.getAudioFileDao(),
                database.getBookmarkDao()
            )
            
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                repository.insertBookmark(bookmarkEntity)
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        player.removePlayListener(this)
        player.removeStateListener(this)
    }

    companion object {
        @JvmStatic
        fun newInstance() = PlayerFragment()
    }

    override fun onProgressUpdate(
        file: AudioFile,
        book: AudioBook,
        elapsedTime: Float,
        duration: Float
    ) {
        progressBar.progress = elapsedTime.toInt()
        progressBar.max = duration.toInt()
        
        // Update time display
        trackStart.text = formatTime(elapsedTime)
        trackEnd.text = formatTime(duration)
    }

    override fun onBookStarted(file: AudioFile, book: AudioBook) {
        bookTitle.text = book.name
        author.text = book.author
        
        if (book.albumArtURL.isNotEmpty()) {
            val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ImageDecoder.decodeBitmap(
                    ImageDecoder.createSource(
                        requireContext().contentResolver,
                        Uri.parse(book.albumArtURL)
                    )
                )
            } else {
                MediaStore.Images.Media.getBitmap(
                    requireContext().contentResolver,
                    Uri.parse(book.albumArtURL)
                )
            }
            coverImg.setImageBitmap(bitmap)
        }
    }

    override fun onStateChanged(state: State) {
        // Update play/pause button based on state
        stopBtn.setImageResource(
            if (state == State.PLAYING) R.drawable.ic_btn_pause else R.drawable.ic_btn_play
        )
    }

    private fun formatTime(seconds: Float): String {
        val totalSeconds = seconds.toInt()
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val secs = totalSeconds % 60
        
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, secs)
        } else {
            String.format("%d:%02d", minutes, secs)
        }
    }
}