package com.krossreg.krossbooksmanagerplayer.ui

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.common.primitives.UnsignedInts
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
    //intialising the layout type and the adapter for the recycler view
    private var layoutManager: RecyclerView.LayoutManager? = null
    private var adapter: RecyclerView.Adapter<AudioRecyclerAdapter.ViewHolder>? = null

    private lateinit var viewModel: HomeViewModel

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.home_fragment, container, false)
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)


        viewModel = ViewModelProvider(this).get(HomeViewModel::class.java)
          recycler_view.apply {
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

        var allAudioBooks:MutableList<AudioBook> = mutableListOf()
        repository.books.observe(this, Observer {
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

                //adding the necessary audiofiles
                for(a_file in a_book.bookFiles)
                {
                    val audioFile = AudioBookFile(
                        UnsignedInts.toLong(a_file.id),
                        a_file.index!!,a_file.path,a_file.name,a_file.durationInSecs,a_file.elapsedSeconds, a_file.audioBookId)
                    audBook.audioBookFileList.add(audioFile)

                }
                allAudioBooks.add(audBook)

            }
            val gson = Gson()
            val json= gson.toJson(allAudioBooks)
            Log.e("Files in db are", json)

        })
    }

}