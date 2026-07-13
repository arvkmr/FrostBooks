package com.krossreg.frostbooksplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.krossreg.frostbooksplayer.R

class SelectionActionsBottomSheet : BottomSheetDialogFragment() {

    private var selectedBookIds: Set<Long> = emptySet()
    private var listener: SelectionActionsListener? = null

    interface SelectionActionsListener {
        fun onCreateNewCollection(selectedBookIds: Set<Long>)
        fun onAddToExistingCollection(selectedBookIds: Set<Long>)
    }

    companion object {
        private const val ARG_SELECTED_IDS = "selected_ids"

        fun newInstance(selectedIds: Set<Long>): SelectionActionsBottomSheet {
            return SelectionActionsBottomSheet().apply {
                arguments = Bundle().apply {
                    putLongArray(ARG_SELECTED_IDS, selectedIds.toLongArray())
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selectedBookIds = arguments?.getLongArray(ARG_SELECTED_IDS)?.toSet() ?: emptySet()
        listener = parentFragment as? SelectionActionsListener
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.bottom_sheet_selection_actions, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        view.findViewById<View>(R.id.create_new_collection).setOnClickListener {
            listener?.onCreateNewCollection(selectedBookIds)
            dismiss()
        }

        view.findViewById<View>(R.id.add_to_existing_collection).setOnClickListener {
            listener?.onAddToExistingCollection(selectedBookIds)
            dismiss()
        }
    }
}
