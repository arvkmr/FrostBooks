package com.krossreg.krossbooksmanagerplayer.ui

import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.fragment.app.Fragment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.krossreg.krossbooksmanagerplayer.PlayerInstance
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.AudioFile
import com.krossreg.krossbooksmanagerplayer.core.PlayListener
import kotlinx.android.synthetic.main.player_fragment.*


/**
 * A simple [Fragment] subclass.
 * Use the [PlayerFragment.newInstance] factory method to
 * create an instance of this fragment.
 */
class PlayerFragment : Fragment() , PlayListener  {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val player = PlayerInstance.getInstance()
        player.addPlayListener(this)

    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        // Inflate the layout for this fragment
        return inflater.inflate(R.layout.player_fragment, container, false)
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
    }

    override fun onBookStarted(file: AudioFile, book: AudioBook) {
        author.text = book.author
        if(book.albumArtURL.isNotEmpty()) {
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
}