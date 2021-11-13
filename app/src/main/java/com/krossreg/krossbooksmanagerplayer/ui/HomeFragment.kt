package com.krossreg.krossbooksmanagerplayer.ui

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.Observer
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.gson.Gson
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.AudioBookFile
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookAndFiles
import com.krossreg.krossbooksmanagerplayer.core.db.AudioDatabase
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import kotlinx.android.synthetic.main.home_fragment.*


class HomeFragment : Fragment() {

    companion object {
        fun newInstance() = HomeFragment()
    }
    //initializing the layout type and the adapter for the recycler view
    private var layoutManager: RecyclerView.LayoutManager? = null
    private var adapter: RecyclerView.Adapter<AudioRecyclerAdapter.ViewHolder>? = null

    private lateinit var viewModel: HomeViewModel

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.home_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        fetchAudioBooks()


        //viewModel = ViewModelProvider(this)[HomeViewModel::class.java]
        recently_added_view.apply {
            layoutManager = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
            adapter = AudioRecyclerAdapter()
        }
        recycler_view2.apply{
            layoutManager = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
            adapter = AudioRecyclerAdapter()
        }

        recycler_view3.apply{
            layoutManager = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
            adapter = AudioRecyclerAdapter()
        }
    }


    fun fetchAudioBooks() {

        val database by lazy { AudioDatabase.getDatabase(requireContext()) }
        val repository by lazy { AudioRepository( database.getAudioBookDao() , database.getAudioFileDao() ) }
        var audioBooks: List<AudioBookAndFiles>

        val allAudioBooks:MutableList<AudioBook> = mutableListOf()
        repository.books.observe(viewLifecycleOwner, Observer {
            audioBooks = repository.books.value!!

            for(a_book in audioBooks)
            {
                val audBook = AudioBook()
                audBook.audioBookId = a_book.book.audioBookId
                audBook.author = a_book.book.author
                audBook.genre = a_book.book.genre
                audBook.albumArt = a_book.book.image
                audBook.albumArtURL = a_book.book.imageURL
                audBook.narrator = a_book.book.narrator
                audBook.year = a_book.book.year
                audBook.source = a_book.book.source
                audBook.narrator = a_book.book.narrator
                audBook.isLiked = a_book.book.isLiked
                audBook.addedOn = a_book.book.addedOn
                audBook.isFinished = a_book.book.isFinished
                //adding the necessary audiofiles
                for(a_file in a_book.bookFiles)
                {
                    val audioFile = AudioBookFile(a_file.id.toLong(),
                        a_file.index!!,a_file.path,a_file.name,a_file.durationInSecs,a_file.elapsedSeconds, a_file.audioBookId)
                    audBook.audioBookFileList.add(audioFile)

                }
                allAudioBooks.add(audBook)

            }
            while (audioBooks.isNotEmpty()) {
                audioBooks.first()

            }
            val gson = Gson()
            val json= gson.toJson(allAudioBooks)
            Log.e("Files in db are", json)

        })
    }

}