package com.krossreg.krossbooksmanagerplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.krossreg.krossbooksmanagerplayer.R

class Walkthrough2Fragment : Fragment() {


    //Provides a method for creating new instances of the fragment, a factory method.
    companion object {
        fun newInstance() : Walkthrough2Fragment{
            return Walkthrough2Fragment()
        }
    }

    //this creates the view for the fragment
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?,savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.walkthrough_2,container,false)
    }
}