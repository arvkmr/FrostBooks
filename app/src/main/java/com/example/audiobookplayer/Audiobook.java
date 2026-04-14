package com.example.audiobookplayer;

import java.util.ArrayList;
import java.util.List;

public class Audiobook {
    private String title;
    private String author;
    private String coverPath;
    private String audioPath;
    private int duration;
    private List<Chapter> chapters;
    private boolean isFavorite;
    private boolean isFinished;
    private int progress;
    
    public Audiobook(String title, String author, String coverPath, String audioPath, int duration) {
        this.title = title;
        this.author = author;
        this.coverPath = coverPath;
        this.audioPath = audioPath;
        this.duration = duration;
        this.chapters = new ArrayList<>();
        this.isFavorite = false;
        this.isFinished = false;
        this.progress = 0;
    }
    
    // Getters and setters
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    
    public String getAuthor() { return author; }
    public void setAuthor(String author) { this.author = author; }
    
    public String getCoverPath() { return coverPath; }
    public void setCoverPath(String coverPath) { this.coverPath = coverPath; }
    
    public String getAudioPath() { return audioPath; }
    public void setAudioPath(String audioPath) { this.audioPath = audioPath; }
    
    public int getDuration() { return duration; }
    public void setDuration(int duration) { this.duration = duration; }
    
    public List<Chapter> getChapters() { return chapters; }
    public void setChapters(List<Chapter> chapters) { this.chapters = chapters; }
    
    public boolean isFavorite() { return isFavorite; }
    public void setFavorite(boolean favorite) { isFavorite = favorite; }
    
    public boolean isFinished() { return isFinished; }
    public void setFinished(boolean finished) { isFinished = finished; }
    
    public int getProgress() { return progress; }
    public void setProgress(int progress) { this.progress = progress; }
}

