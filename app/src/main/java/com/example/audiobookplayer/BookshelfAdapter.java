package com.example.audiobookplayer;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import java.util.List;

public class BookshelfAdapter extends RecyclerView.Adapter<BookshelfAdapter.BookshelfViewHolder> {
    private List<Audiobook> audiobookList;
    
    public BookshelfAdapter(List<Audiobook> audiobookList) {
        this.audiobookList = audiobookList;
    }
    
    @NonNull
    @Override
    public BookshelfViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext()).inflate(R.layout.bookshelf_item, parent, false);
        return new BookshelfViewHolder(view);
    }
    
    @Override
    public void onBindViewHolder(@NonNull BookshelfViewHolder holder, int position) {
        Audiobook audiobook = audiobookList.get(position);
        holder.titleText.setText(audiobook.getTitle());
        holder.authorText.setText(audiobook.getAuthor());
        // In a real app, you would load the cover image here
    }
    
    @Override
    public int getItemCount() {
        return audiobookList.size();
    }
    
    public static class BookshelfViewHolder extends RecyclerView.ViewHolder {
        TextView titleText;
        TextView authorText;
        ImageView coverImage;
        
        public BookshelfViewHolder(@NonNull View itemView) {
            super(itemView);
            titleText = itemView.findViewById(R.id.playlistTitle);
            authorText = itemView.findViewById(R.id.playlistBooks);
            coverImage = itemView.findViewById(R.id.playlistImg);
        }
    }
}
