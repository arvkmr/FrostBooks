package com.krossreg.krossbooksmanagerplayer.ui

import androidx.lifecycle.ViewModelProvider
import android.os.Bundle
import androidx.fragment.app.Fragment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.krossreg.krossbooksmanagerplayer.R

class BookMarksFragment : Fragment() {

    companion object {
        fun newInstance() = BookMarksFragment()
    }

    private lateinit var viewModel: BookMarksViewModel

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.book_marks_fragment, container, false)
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)
        viewModel = ViewModelProvider(this).get(BookMarksViewModel::class.java)
        // TODO: Use the ViewModel
    }

}