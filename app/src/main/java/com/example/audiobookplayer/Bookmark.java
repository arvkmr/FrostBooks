package com.example.audiobookplayer;

import java.util.ArrayList;
import java.util.List;

public class Bookmark {
    private String title;
    private int time;
    private String description;
    
    public Bookmark(String title, int time, String description) {
        this.title = title;
        this.time = time;
        this.description = description;
    }
    
    // Getters and setters
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    
    public int getTime() { return time; }
    public void setTime(int time) { this.time = time; }
    
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
}
