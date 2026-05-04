package com.krossreg.frostbooksplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.fragment.app.Fragment
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.WalkthroughActivity

class Walkthrough3Fragment : Fragment() {


    //Provides a method for creating new instances of the fragment, a factory method.
    companion object {
        fun newInstance() : Walkthrough3Fragment{
            return Walkthrough3Fragment()
        }
    }

    //this creates the view for the fragment
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val view = inflater.inflate(R.layout.walkthrough_3, container, false)

        // Setup add audiobook button to finish walkthrough
        val addBtn = view.findViewById<Button>(R.id.add_audiobtn)
        addBtn.setOnClickListener {
            (activity as? WalkthroughActivity)?.finishWalkthrough()
        }

        return view
    }
}
