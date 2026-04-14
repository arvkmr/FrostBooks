package com.example.audiobookplayer;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import java.util.List;

public class ChapterAdapter extends RecyclerView.Adapter<ChapterAdapter.ChapterViewHolder> {
    private List<Chapter> chapterList;
    
    public ChapterAdapter(List<Chapter> chapterList) {
        this.chapterList = chapterList;
    }
    
    @NonNull
    @Override
    public ChapterViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext()).inflate(R.layout.chapter_item, parent, false);
        return new ChapterViewHolder(view);
    }
    
    @Override
    public void onBindViewHolder(@NonNull ChapterViewHolder holder, int position) {
        Chapter chapter = chapterList.get(position);
        holder.titleText.setText(chapter.getTitle());
        holder.durationText.setText(String.valueOf(chapter.getDuration()) + " sec");
        holder.startTimeText.setText(String.valueOf(chapter.getStartTime()) + " sec");
    }
    
    @Override
    public int getItemCount() {
        return chapterList.size();
    }
    
    public static class ChapterViewHolder extends RecyclerView.ViewHolder {
        TextView titleText;
        TextView durationText;
        TextView startTimeText;
        
        public ChapterViewHolder(@NonNull View itemView) {
            super(itemView);
            titleText = itemView.findViewById(R.id.chapter_title);
            durationText = itemView.findViewById(R.id.chapter_duration);
            startTimeText = itemView.findViewById(R.id.chapter_start_time);
        }
    }
}
