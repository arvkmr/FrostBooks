package com.krossreg.krossbooksmanagerplayer.ui

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.Observer
import androidx.recyclerview.widget.RecyclerView
import com.google.gson.Gson
import com.krossreg.krossbooksmanagerplayer.PlayerInstance
import com.krossreg.krossbooksmanagerplayer.R
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.AudioFile
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookAndFiles
import com.krossreg.krossbooksmanagerplayer.core.db.AudioDatabase
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import java.util.*


class HomeFragment : Fragment() {

    companion object {
        fun newInstance() : HomeFragment{
            return HomeFragment()
        }
    }

    private var adapterRecent: AudioRecyclerAdapter? = null
    private var adapterFavs: AudioRecyclerAdapter? = null
    private var adapterFinished: AudioRecyclerAdapter? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.home_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        fetchAudioBooks()

        val recentlyAddedView = view.findViewById<RecyclerView>(R.id.recently_added_view)
        val recyclerView2 = view.findViewById<RecyclerView>(R.id.recycler_view2)
        val recyclerView3 = view.findViewById<RecyclerView>(R.id.recycler_view3)

        val listener = object: AudioRecyclerAdapter.OnItemClickListener {
            override fun onItemClick(book: AudioBook) {
                PlayerInstance.getInstance().play(book)

            }
        }
        //viewModel = ViewModelProvider(this)[HomeViewModel::class.java]
        recentlyAddedView.apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false)
            adapterRecent = AudioRecyclerAdapter()
            adapterRecent!!.addOnClickListener(listener)
            adapter = adapterRecent

        }
        recyclerView2.apply{
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false)
            adapterFavs = AudioRecyclerAdapter()
            adapterFavs!!.addOnClickListener(listener)
            adapter = adapterFavs
        }

        recyclerView3.apply{
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false)
            adapterFinished = AudioRecyclerAdapter()
            adapterFinished!!.addOnClickListener(listener)
            adapter = adapterFinished
        }
    }


    private fun fetchAudioBooks() {

        val database by lazy { AudioDatabase.getDatabase(requireContext()) }
        val repository by lazy { AudioRepository( database.getAudioBookDao() , database.getAudioFileDao(), database.getBookmarkDao(), database.getCollectionDao() ) }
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
                audBook.size = 0
                //adding the necessary audiofiles
                for(a_file in a_book.bookFiles)
                {
                    val audioFile = AudioFile(a_file.id.toLong(),
                        a_file.index!!,a_file.path,a_file.name,a_file.durationInSecs,a_file.elapsedSeconds, a_file.audioBookId, a_file.size)
                    audBook.audioFileList.add(audioFile)
                    audBook.size = audBook.size + a_file.size
                }
                allAudioBooks.add(audBook)

            }

            val gson = Gson()
            val json= gson.toJson(allAudioBooks)
            Log.e("Files in db are", json)

            while (allAudioBooks.isNotEmpty()) {
                val book = allAudioBooks.removeFirst()
                if(book.isLiked){
                    adapterRecent?.addAudioBook(book)
                }
                if (book.isFinished) {
                    adapterFinished?.addAudioBook(book)
                }
                // 1 month old is not new
                if(book.addedOn + 2592000000 > System.currentTimeMillis()){
                    adapterRecent?.addAudioBook(book)
                }

            }

        })
    }

}