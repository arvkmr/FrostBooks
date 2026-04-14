package com.example.audiobookplayer;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import java.util.List;

public class BookmarkAdapter extends RecyclerView.Adapter<BookmarkAdapter.BookmarkViewHolder> {
    private List<Bookmark> bookmarkList;
    
    public BookmarkAdapter(List<Bookmark> bookmarkList) {
        this.bookmarkList = bookmarkList;
    }
    
    @NonNull
    @Override
    public BookmarkViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext()).inflate(R.layout.bookmark_item, parent, false);
        return new BookmarkViewHolder(view);
    }
    
    @Override
    public void onBindViewHolder(@NonNull BookmarkViewHolder holder, int position) {
        Bookmark bookmark = bookmarkList.get(position);
        holder.titleText.setText(bookmark.getTitle());
        holder.timeText.setText(String.valueOf(bookmark.getTime()));
        holder.descriptionText.setText(bookmark.getDescription());
    }
    
    @Override
    public int getItemCount() {
        return bookmarkList.size();
    }
    
    public static class BookmarkViewHolder extends RecyclerView.ViewHolder {
        TextView titleText;
        TextView timeText;
        TextView descriptionText;
        
        public BookmarkViewHolder(@NonNull View itemView) {
            super(itemView);
            titleText = itemView.findViewById(R.id.bookmark_title);
            timeText = itemView.findViewById(R.id.bookmark_time);
            descriptionText = itemView.findViewById(R.id.bookmark_description);
        }
    }
}
