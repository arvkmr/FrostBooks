package com.krossreg.frostbooksplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.WalkthroughActivity

class Walkthrough2Fragment : Fragment() {


    //Provides a method for creating new instances of the fragment, a factory method.
    companion object {
        fun newInstance() : Walkthrough2Fragment{
            return Walkthrough2Fragment()
        }
    }

    //this creates the view for the fragment
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val view = inflater.inflate(R.layout.walkthrough_2, container, false)

        // Setup skip button
        val skipBtn = view.findViewById<TextView>(R.id.skip2)
        skipBtn.setOnClickListener {
            (activity as? WalkthroughActivity)?.finishWalkthrough()
        }

        // Setup next button
        val nextBtn = view.findViewById<TextView>(R.id.next2)
        nextBtn.setOnClickListener {
            (activity as? WalkthroughActivity)?.navigateToThirdStep()
        }

        return view
    }
}
