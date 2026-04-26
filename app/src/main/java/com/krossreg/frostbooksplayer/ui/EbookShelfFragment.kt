package com.krossreg.frostbooksplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.navigation.fragment.findNavController
import com.krossreg.frostbooksplayer.MainActivity
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.EbookEntity

class EbookShelfFragment : Fragment(), EbookRecyclerAdapter.OnItemClickListener {

    private lateinit var viewModel: EbookShelfViewModel
    private lateinit var adapter: EbookRecyclerAdapter
    private var recyclerView: RecyclerView? = null
    private var titleText: TextView? = null
    private var btnToggleLayout: ImageButton? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.book_shelf_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        titleText = view.findViewById(R.id.breadcrumb_trail)
        titleText?.text = getString(R.string.title_ebooks)
        
        // Hide back button for root shelf
        view.findViewById<ImageButton>(R.id.back_button)?.visibility = View.GONE
        
        btnToggleLayout = view.findViewById(R.id.btn_toggle_layout)
        btnToggleLayout?.visibility = View.GONE

        recyclerView = view.findViewById(R.id.bookshelfrecyclerview)
        recyclerView?.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context)
        
        adapter = EbookRecyclerAdapter()
        adapter.setOnItemClickListener(this)
        recyclerView?.adapter = adapter

        val database = (activity as? MainActivity)?.database
        if (database != null) {
            val ebookDao = database.getEbookDao()
            viewModel = ViewModelProvider(this, EbookShelfViewModelFactory(ebookDao))[EbookShelfViewModel::class.java]

            viewModel.allEbooks.observe(viewLifecycleOwner) { ebooks ->
                adapter.setEbooks(ebooks)
            }
        }
    }

    override fun onItemClick(ebook: EbookEntity) {
        val bundle = Bundle().apply {
            putInt("ebook_id", ebook.id)
        }
        findNavController().navigate(R.id.action_ebooks_to_reader, bundle)
    }
}
