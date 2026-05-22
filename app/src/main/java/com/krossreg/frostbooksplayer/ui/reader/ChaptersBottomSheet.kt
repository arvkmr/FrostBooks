package com.krossreg.frostbooksplayer.ui.reader

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.Chapter

interface ChapterSelectionListener {
    fun onChapterSelected(index: Int)
}

class ChaptersBottomSheet : BottomSheetDialogFragment() {

    private lateinit var viewModel: EbookReaderViewModel
    private var listener: ChapterSelectionListener? = null

    override fun onAttach(context: Context) {
        super.onAttach(context)
        listener = parentFragment as? ChapterSelectionListener
            ?: context as? ChapterSelectionListener
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Access the same ViewModel instance as the parent Fragment
        viewModel = ViewModelProvider(requireParentFragment())[EbookReaderViewModel::class.java]
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.bottom_sheet_chapters, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val recyclerView = view.findViewById<RecyclerView>(R.id.chapters_recycler_view)
        recyclerView.layoutManager = LinearLayoutManager(context)
        
        val chapters = viewModel.chapters.value ?: emptyList()
        val currentIndex = viewModel.currentChapterIndex.value ?: -1

        recyclerView.adapter = ChaptersAdapter(chapters, currentIndex) { index ->
            listener?.onChapterSelected(index)
            dismiss()
        }
        
        // Scroll to current chapter
        if (currentIndex != -1) {
            recyclerView.scrollToPosition(currentIndex)
        }
    }

    override fun onStart() {
        super.onStart()
        // Expand the bottom sheet to full height by default
        val dialog = dialog as? BottomSheetDialog
        val bottomSheet = dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        bottomSheet?.let {
            val behavior = BottomSheetBehavior.from(it)
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
            behavior.skipCollapsed = true
        }
    }

    private class ChaptersAdapter(
        private val chapters: List<Chapter>,
        private val currentIndex: Int,
        private val onClick: (Int) -> Unit
    ) : RecyclerView.Adapter<ChaptersAdapter.ViewHolder>() {

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val titleText: TextView = view.findViewById(R.id.chapter_title)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_chapter, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val chapter = chapters[position]
            holder.titleText.text = chapter.title
            
            if (position == currentIndex) {
                holder.titleText.setTextColor(holder.itemView.context.getColor(R.color.colorPrimary100))
            } else {
                holder.titleText.setTextColor(holder.itemView.context.getColor(R.color.colorNeutral100))
            }

            holder.itemView.setOnClickListener {
                onClick(position)
            }
        }

        override fun getItemCount() = chapters.size
    }
}
