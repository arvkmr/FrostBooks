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
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

public class HomeFragment extends Fragment {
    private RecyclerView recentlyAddedRecyclerView;
    private RecyclerView favoritesRecyclerView;
    private RecyclerView finishedRecyclerView;
    private AudioItemAdapter recentlyAddedAdapter;
    private AudioItemAdapter favoritesAdapter;
    private AudioItemAdapter finishedAdapter;
    private List<Audiobook> recentlyAddedList;
    private List<Audiobook> favoritesList;
    private List<Audiobook> finishedList;
    
    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.home_fragment, container, false);
        
        // Initialize views
        recentlyAddedRecyclerView = view.findViewById(R.id.recently_added_view);
        favoritesRecyclerView = view.findViewById(R.id.recycler_view2);
        finishedRecyclerView = view.findViewById(R.id.recycler_view3);
        
        // Initialize data lists
        recentlyAddedList = new ArrayList<>();
        favoritesList = new ArrayList<>();
        finishedList = new ArrayList<>();
        
        // Populate with sample data
        recentlyAddedList.add(new Audiobook("Pride and Prejudice", "Jane Austen", "", "/sdcard/audiobooks/pride_and_prejudice.mp3", 3600));
        recentlyAddedList.add(new Audiobook("The Great Gatsby", "F. Scott Fitzgerald", "", "/sdcard/audiobooks/great_gatsby.mp3", 4200));
        
        favoritesList.add(new Audiobook("To Kill a Mockingbird", "Harper Lee", "", "/sdcard/audiobooks/to_kill_a_mockingbird.mp3", 3900));
        
        finishedList.add(new Audiobook("1984", "George Orwell", "", "/sdcard/audiobooks/1984.mp3", 4500));
        
        // Set up adapters
        recentlyAddedAdapter = new AudioItemAdapter(recentlyAddedList);
        favoritesAdapter = new AudioItemAdapter(favoritesList);
        finishedAdapter = new AudioItemAdapter(finishedList);
        
        recentlyAddedRecyclerView.setLayoutManager(new LinearLayoutManager(getContext(), LinearLayoutManager.HORIZONTAL, false));
        favoritesRecyclerView.setLayoutManager(new LinearLayoutManager(getContext(), LinearLayoutManager.HORIZONTAL, false));
        finishedRecyclerView.setLayoutManager(new LinearLayoutManager(getContext(), LinearLayoutManager.HORIZONTAL, false));
        
        recentlyAddedRecyclerView.setAdapter(recentlyAddedAdapter);
        favoritesRecyclerView.setAdapter(favoritesAdapter);
        finishedRecyclerView.setAdapter(finishedAdapter);
        
        return view;
    }
}
