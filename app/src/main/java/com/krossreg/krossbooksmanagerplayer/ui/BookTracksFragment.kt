package com.krossreg.krossbooksmanagerplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import com.krossreg.krossbooksmanagerplayer.R

class BookTracksFragment : Fragment() {

      //companion object is used to kinda have properties similar to the static object and can be used
      // to perform preprocessing befor creating a instance
    companion object{
          fun newInstance() = BookTracksFragment()
    }

   //create the view /UI of the fragment using the structuring done in the .xml file
    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.book_tracks, container, false)
    }

    //no idea how this fits in the rest of it.
    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)


    }
}