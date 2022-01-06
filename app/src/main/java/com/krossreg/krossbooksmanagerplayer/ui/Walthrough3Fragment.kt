package com.krossreg.krossbooksmanagerplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.krossreg.krossbooksmanagerplayer.R

class Walkthrough3Fragment : Fragment() {


    //Provides a method for creating new instances of the fragment, a factory method.
    companion object {
        fun newInstance() : Walkthrough3Fragment{
            return Walkthrough3Fragment()
        }
    }

    //this creates the view for the fragment
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.walkthrough_3,container,false)
    }
}