package com.krossreg.krossbooksmanagerplayer.ui

import androidx.lifecycle.ViewModelProvider
import android.os.Bundle
import androidx.fragment.app.Fragment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.krossreg.krossbooksmanagerplayer.R

class BookShelfFragment : Fragment() {

    companion object {
        fun newInstance() = BookShelfFragment()
    }

    private lateinit var viewModel: BookShelfViewModel

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.book_shelf_fragment, container, false)
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)
        viewModel = ViewModelProvider(this).get(BookShelfViewModel::class.java)
        // TODO: Use the ViewModel
    }

}