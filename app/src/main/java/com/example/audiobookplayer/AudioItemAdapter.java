package com.example.audiobookplayer;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import java.util.List;

public class AudioItemAdapter extends RecyclerView.Adapter<AudioItemAdapter.AudioItemViewHolder> {
    private List<Audiobook> audiobookList;
    
    public AudioItemAdapter(List<Audiobook> audiobookList) {
        this.audiobookList = audiobookList;
    }
    
    @NonNull
    @Override
    public AudioItemViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext()).inflate(R.layout.audio_item, parent, false);
        return new AudioItemViewHolder(view);
    }
    
    @Override
    public void onBindViewHolder(@NonNull AudioItemViewHolder holder, int position) {
        Audiobook audiobook = audiobookList.get(position);
        holder.titleText.setText(audiobook.getTitle());
        holder.authorText.setText(audiobook.getAuthor());
        // In a real app, you would load the cover image here
    }
    
    @Override
    public int getItemCount() {
        return audiobookList.size();
    }
    
    public static class AudioItemViewHolder extends RecyclerView.ViewHolder {
        TextView titleText;
        TextView authorText;
        ImageView coverImage;
        
        public AudioItemViewHolder(@NonNull View itemView) {
            super(itemView);
            titleText = itemView.findViewById(R.id.audio_title);
            authorText = itemView.findViewById(R.id.audio_author);
            coverImage = itemView.findViewById(R.id.audio_cover);
        }
    }
}
