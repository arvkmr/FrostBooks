package com.krossreg.krossbooksmanagerplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.krossreg.krossbooksmanagerplayer.R

class Walkthrough1Fragment : Fragment() {

    //Provides a method for creating new instances of the fragment, a factory method.
    companion object {
        fun newInstance() : Walkthrough1Fragment{
            return Walkthrough1Fragment()
        }
    }

    //this creates the view for the fragment
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?,savedInstanceState: Bundle?): View? {
        val   view =inflater.inflate(R.layout.walkthrough_1, container, false);

        return view;
    }

}