package com.krossreg.frostbooksplayer.ui.history

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.frostbooksplayer.R
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class HistoryFragment : Fragment() {
    private val viewModel: HistoryViewModel by viewModels()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.history_fragment, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val recyclerView = view.findViewById<RecyclerView>(R.id.history_recycler)
        val emptyState = view.findViewById<View>(R.id.history_empty_state)
        val adapter = HistoryAdapter(::openSession)

        recyclerView.layoutManager = LinearLayoutManager(requireContext())
        recyclerView.adapter = adapter
        recyclerView.itemAnimator = null

        view.findViewById<View>(R.id.history_back).setOnClickListener {
            findNavController().popBackStack()
        }

        viewModel.days.observe(viewLifecycleOwner) { days ->
            adapter.submitList(days)
            recyclerView.isVisible = days.isNotEmpty()
            emptyState.isVisible = days.isEmpty()
        }
    }

    private fun openSession(entry: HistoryDayEntry) {
        if (!entry.isAvailable) return
        when (entry.kind) {
            HistoryActivityKind.AUDIOBOOK -> {
                val args = Bundle().apply { putLong("bookId", entry.contentId) }
                findNavController().navigate(R.id.navigation_tracks, args)
            }
            HistoryActivityKind.EBOOK_TTS,
            HistoryActivityKind.EBOOK_READING -> {
                val args = Bundle().apply { putInt("ebook_id", entry.contentId.toInt()) }
                findNavController().navigate(R.id.navigation_ebook_reader, args)
            }
        }
    }
}
