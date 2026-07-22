package com.krossreg.frostbooksplayer.ui.walkthrough

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.fragment.app.Fragment
import com.krossreg.frostbooksplayer.R

class Walkthrough3Fragment : Fragment() {

    companion object {
        fun newInstance() = Walkthrough3Fragment()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val view = inflater.inflate(R.layout.walkthrough_3, container, false)
        view.findViewById<Button>(R.id.finish_walkthrough_btn).setOnClickListener {
            (activity as? WalkthroughActivity)?.finishWalkthrough()
        }
        return view
    }
}
