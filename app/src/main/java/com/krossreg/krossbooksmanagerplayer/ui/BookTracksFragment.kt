package com.krossreg.krossbooksmanagerplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.krossbooksmanagerplayer.PlayerInstance
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.core.AudioBookPlayer

class BookTracksFragment : Fragment() {

    private lateinit var player: AudioBookPlayer
    private var adapter: ChapterRecyclerAdapter? = null

    companion object{
          fun newInstance() = BookTracksFragment()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        player = PlayerInstance.getInstance()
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
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity, androidx.recyclerview.widget.LinearLayoutManager.VERTICAL, false)
            adapter = this@BookTracksFragment.adapter
        }

        val currentBook = player.getCurrentBook()
        if (currentBook != null) {
            adapter?.setChapters(currentBook.audioFileList)
        }

        adapter?.setOnItemClick { chapter ->
            val book = player.getCurrentBook()
            if (book != null) {
                val index = book.audioFileList.indexOf(chapter)
                if (index != -1) {
                    player.playTrack(index)
                }
            }
        }
    }
}