package com.example.audiobookplayer;

import android.os.Bundle;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import java.util.ArrayList;
import java.util.List;

public class BookmarksFragment extends Fragment {
    private RecyclerView bookmarksRecyclerView;
    private BookmarkAdapter bookmarkAdapter;
    private List<Bookmark> bookmarkList;
    
    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.bookmarks_fragment, container, false);
        
        bookmarksRecyclerView = view.findViewById(R.id.bookmarks_recycler_view);
        bookmarkList = new ArrayList<>();
        
        // Initialize with sample data
        bookmarkList.add(new Bookmark("Chapter 1", 300, "First chapter bookmark"));
        bookmarkList.add(new Bookmark("Chapter 3", 900, "Middle chapter bookmark"));
        
        bookmarkAdapter = new BookmarkAdapter(bookmarkList);
        bookmarksRecyclerView.setLayoutManager(new LinearLayoutManager(getContext()));
        bookmarksRecyclerView.setAdapter(bookmarkAdapter);
        
        return view;
    }
}
