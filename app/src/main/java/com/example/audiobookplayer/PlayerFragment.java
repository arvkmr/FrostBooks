package com.example.audiobookplayer;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import java.util.ArrayList;
import java.util.List;

public class PlayerFragment extends Fragment {
    private static final String TAG = "PlayerFragment";
    
    private AudioPlayerService audioPlayerService;
    private boolean isBound = false;
    private RecyclerView chapterRecyclerView;
    private ChapterAdapter chapterAdapter;
    private List<Chapter> chapters;
    
    private Button playButton;
    private Button pauseButton;
    private TextView titleText;
    private TextView authorText;
    
    private ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            AudioPlayerService.LocalBinder binder = (AudioPlayerService.LocalBinder) service;
            audioPlayerService = binder.getService();
            isBound = true;
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            isBound = false;
        }
    };
    
    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Bind to the audio service
        Intent intent = new Intent(getActivity(), AudioPlayerService.class);
        getActivity().bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE);
    }
    
    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.player_fragment, container, false);
        
        // Initialize views
        playButton = view.findViewById(R.id.play_button);
        pauseButton = view.findViewById(R.id.pause_button);
        titleText = view.findViewById(R.id.trackTitle);
        authorText = view.findViewById(R.id.trackauthor);
        
        // Set up chapter recycler view
        chapterRecyclerView = view.findViewById(R.id.chaprecycler_view);
        chapters = new ArrayList<>();
        // Add some sample chapters
        chapters.add(new Chapter("Chapter 1", 0, 300));
        chapters.add(new Chapter("Chapter 2", 300, 600));
        chapters.add(new Chapter("Chapter 3", 600, 900));
        
        chapterAdapter = new ChapterAdapter(chapters);
        chapterRecyclerView.setLayoutManager(new LinearLayoutManager(getContext()));
        chapterRecyclerView.setAdapter(chapterAdapter);
        
        // Set up button listeners
        playButton.setOnClickListener(v -> {
            if (isBound) {
                audioPlayerService.playAudio("/path/to/audio/file.mp3");
            }
        });
        
        pauseButton.setOnClickListener(v -> {
            if (isBound) {
                audioPlayerService.pauseAudio();
            }
        });
        
        return view;
    }
    
    @Override
    public void onDestroy() {
        super.onDestroy();
        if (isBound) {
            getActivity().unbindService(serviceConnection);
            isBound = false;
        }
    }
}