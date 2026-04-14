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

public class BookshelfFragment extends Fragment {
    private RecyclerView bookshelfRecyclerView;
    private BookshelfAdapter bookshelfAdapter;
    private List<Audiobook> audiobookList;
    
    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.book_shelf_fragment, container, false);
        
        bookshelfRecyclerView = view.findViewById(R.id.bookshelf_recycler_view);
        audiobookList = new ArrayList<>();
        
        // Initialize with sample data
        audiobookList.add(new Audiobook("Pride and Prejudice", "Jane Austen", "", "/sdcard/audiobooks/pride_and_prejudice.mp3", 3600));
        audiobookList.add(new Audiobook("The Great Gatsby", "F. Scott Fitzgerald", "", "/sdcard/audiobooks/great_gatsby.mp3", 4200));
        audiobookList.add(new Audiobook("To Kill a Mockingbird", "Harper Lee", "", "/sdcard/audiobooks/to_kill_a_mockingbird.mp3", 3900));
        
        bookshelfAdapter = new BookshelfAdapter(audiobookList);
        bookshelfRecyclerView.setLayoutManager(new LinearLayoutManager(getContext()));
        bookshelfRecyclerView.setAdapter(bookshelfAdapter);
        
        return view;
    }
}
