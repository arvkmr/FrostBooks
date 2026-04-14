package com.example.audiobookplayer;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.util.ArrayList;
import java.util.List;

public class DatabaseHelper extends SQLiteOpenHelper {
    private static final String DATABASE_NAME = "AudiobookDB";
    private static final int DATABASE_VERSION = 1;
    
    // Tables
    private static final String TABLE_AUDIOBOOKS = "audiobooks";
    private static final String TABLE_CHAPTERS = "chapters";
    private static final String TABLE_BOOKMARKS = "bookmarks";
    
    // Audiobook columns
    private static final String COLUMN_AUDIOBOOK_ID = "id";
    private static final String COLUMN_AUDIOBOOK_TITLE = "title";
    private static final String COLUMN_AUDIOBOOK_AUTHOR = "author";
    private static final String COLUMN_AUDIOBOOK_COVER_PATH = "cover_path";
    private static final String COLUMN_AUDIOBOOK_AUDIO_PATH = "audio_path";
    private static final String COLUMN_AUDIOBOOK_DURATION = "duration";
    private static final String COLUMN_AUDIOBOOK_IS_FAVORITE = "is_favorite";
    private static final String COLUMN_AUDIOBOOK_IS_FINISHED = "is_finished";
    private static final String COLUMN_AUDIOBOOK_PROGRESS = "progress";
    
    // Chapter columns
    private static final String COLUMN_CHAPTER_ID = "id";
    private static final String COLUMN_CHAPTER_AUDIOBOOK_ID = "audiobook_id";
    private static final String COLUMN_CHAPTER_TITLE = "title";
    private static final String COLUMN_CHAPTER_START_TIME = "start_time";
    private static final String COLUMN_CHAPTER_END_TIME = "end_time";
    private static final String COLUMN_CHAPTER_IS_COMPLETED = "is_completed";
    
    // Bookmark columns
    private static final String COLUMN_BOOKMARK_ID = "id";
    private static final String COLUMN_BOOKMARK_AUDIOBOOK_ID = "audiobook_id";
    private static final String COLUMN_BOOKMARK_TITLE = "title";
    private static final String COLUMN_BOOKMARK_TIME = "time";
    private static final String COLUMN_BOOKMARK_DESCRIPTION = "description";
    
    public DatabaseHelper(Context context) {
        super(context, DATABASE_NAME, null, DATABASE_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        // Create audiobooks table
        String CREATE_AUDIOBOOKS_TABLE = "CREATE TABLE " + TABLE_AUDIOBOOKS + "(" 
                + COLUMN_AUDIOBOOK_ID + " INTEGER PRIMARY KEY AUTOINCREMENT," 
                + COLUMN_AUDIOBOOK_TITLE + " TEXT NOT NULL," 
                + COLUMN_AUDIOBOOK_AUTHOR + " TEXT NOT NULL," 
                + COLUMN_AUDIOBOOK_COVER_PATH + " TEXT," 
                + COLUMN_AUDIOBOOK_AUDIO_PATH + " TEXT," 
                + COLUMN_AUDIOBOOK_DURATION + " INTEGER," 
                + COLUMN_AUDIOBOOK_IS_FAVORITE + " INTEGER DEFAULT 0," 
                + COLUMN_AUDIOBOOK_IS_FINISHED + " INTEGER DEFAULT 0," 
                + COLUMN_AUDIOBOOK_PROGRESS + " INTEGER DEFAULT 0" + ");";
        
        // Create chapters table
        String CREATE_CHAPTERS_TABLE = "CREATE TABLE " + TABLE_CHAPTERS + "(" 
                + COLUMN_CHAPTER_ID + " INTEGER PRIMARY KEY AUTOINCREMENT," 
                + COLUMN_CHAPTER_AUDIOBOOK_ID + " INTEGER," 
                + COLUMN_CHAPTER_TITLE + " TEXT NOT NULL," 
                + COLUMN_CHAPTER_START_TIME + " INTEGER," 
                + COLUMN_CHAPTER_END_TIME + " INTEGER," 
                + COLUMN_CHAPTER_IS_COMPLETED + " INTEGER DEFAULT 0," 
                + "FOREIGN KEY(" + COLUMN_CHAPTER_AUDIOBOOK_ID + ") REFERENCES " + TABLE_AUDIOBOOKS + "(" + COLUMN_AUDIOBOOK_ID + ")" + ");";
        
        // Create bookmarks table
        String CREATE_BOOKMARKS_TABLE = "CREATE TABLE " + TABLE_BOOKMARKS + "(" 
                + COLUMN_BOOKMARK_ID + " INTEGER PRIMARY KEY AUTOINCREMENT," 
                + COLUMN_BOOKMARK_AUDIOBOOK_ID + " INTEGER," 
                + COLUMN_BOOKMARK_TITLE + " TEXT NOT NULL," 
                + COLUMN_BOOKMARK_TIME + " INTEGER," 
                + COLUMN_BOOKMARK_DESCRIPTION + " TEXT," 
                + "FOREIGN KEY(" + COLUMN_BOOKMARK_AUDIOBOOK_ID + ") REFERENCES " + TABLE_AUDIOBOOKS + "(" + COLUMN_AUDIOBOOK_ID + ")" + ");";
        
        db.execSQL(CREATE_AUDIOBOOKS_TABLE);
        db.execSQL(CREATE_CHAPTERS_TABLE);
        db.execSQL(CREATE_BOOKMARKS_TABLE);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // Drop older tables if they exist
        db.execSQL("DROP TABLE IF EXISTS " + TABLE_AUDIOBOOKS);
        db.execSQL("DROP TABLE IF EXISTS " + TABLE_CHAPTERS);
        db.execSQL("DROP TABLE IF EXISTS " + TABLE_BOOKMARKS);
        
        // Create tables again
        onCreate(db);
    }
    
    // Audiobook methods
    public long addAudiobook(Audiobook audiobook) {
        SQLiteDatabase db = this.getWritableDatabase();
        ContentValues values = new ContentValues();
        values.put(COLUMN_AUDIOBOOK_TITLE, audiobook.getTitle());
        values.put(COLUMN_AUDIOBOOK_AUTHOR, audiobook.getAuthor());
        values.put(COLUMN_AUDIOBOOK_COVER_PATH, audiobook.getCoverPath());
        values.put(COLUMN_AUDIOBOOK_AUDIO_PATH, audiobook.getAudioPath());
        values.put(COLUMN_AUDIOBOOK_DURATION, audiobook.getDuration());
        values.put(COLUMN_AUDIOBOOK_IS_FAVORITE, audiobook.isFavorite() ? 1 : 0);
        values.put(COLUMN_AUDIOBOOK_IS_FINISHED, audiobook.isFinished() ? 1 : 0);
        values.put(COLUMN_AUDIOBOOK_PROGRESS, audiobook.getProgress());
        
        long id = db.insert(TABLE_AUDIOBOOKS, null, values);
        db.close();
        return id;
    }
    
    public Audiobook getAudiobook(long id) {
        SQLiteDatabase db = this.getReadableDatabase();
        Cursor cursor = db.query(TABLE_AUDIOBOOKS, null, COLUMN_AUDIOBOOK_ID + "=?", 
                new String[]{String.valueOf(id)}, null, null, null);
        
        Audiobook audiobook = null;
        if (cursor.moveToFirst()) {
            audiobook = new Audiobook(
                    cursor.getString(cursor.getColumnIndex(COLUMN_AUDIOBOOK_TITLE)),
                    cursor.getString(cursor.getColumnIndex(COLUMN_AUDIOBOOK_AUTHOR)),
                    cursor.getString(cursor.getColumnIndex(COLUMN_AUDIOBOOK_COVER_PATH)),
                    cursor.getString(cursor.getColumnIndex(COLUMN_AUDIOBOOK_AUDIO_PATH)),
                    cursor.getInt(cursor.getColumnIndex(COLUMN_AUDIOBOOK_DURATION))
            );
            audiobook.setFavorite(cursor.getInt(cursor.getColumnIndex(COLUMN_AUDIOBOOK_IS_FAVORITE)) == 1);
            audiobook.setFinished(cursor.getInt(cursor.getColumnIndex(COLUMN_AUDIOBOOK_IS_FINISHED)) == 1);
            audiobook.setProgress(cursor.getInt(cursor.getColumnIndex(COLUMN_AUDIOBOOK_PROGRESS)));
        }
        
        cursor.close();
        db.close();
        return audiobook;
    }
    
    public List<Audiobook> getAllAudiobooks() {
        List<Audiobook> audiobookList = new ArrayList<>();
        SQLiteDatabase db = this.getReadableDatabase();
        Cursor cursor = db.rawQuery("SELECT * FROM " + TABLE_AUDIOBOOKS, null);
        
        if (cursor.moveToFirst()) {
            do {
                Audiobook audiobook = new Audiobook(
                        cursor.getString(cursor.getColumnIndex(COLUMN_AUDIOBOOK_TITLE)),
                        cursor.getString(cursor.getColumnIndex(COLUMN_AUDIOBOOK_AUTHOR)),
                        cursor.getString(cursor.getColumnIndex(COLUMN_AUDIOBOOK_COVER_PATH)),
                        cursor.getString(cursor.getColumnIndex(COLUMN_AUDIOBOOK_AUDIO_PATH)),
                        cursor.getInt(cursor.getColumnIndex(COLUMN_AUDIOBOOK_DURATION))
                );
                audiobook.setFavorite(cursor.getInt(cursor.getColumnIndex(COLUMN_AUDIOBOOK_IS_FAVORITE)) == 1);
                audiobook.setFinished(cursor.getInt(cursor.getColumnIndex(COLUMN_AUDIOBOOK_IS_FINISHED)) == 1);
                audiobook.setProgress(cursor.getInt(cursor.getColumnIndex(COLUMN_AUDIOBOOK_PROGRESS)));
                audiobookList.add(audiobook);
            } while (cursor.moveToNext());
        }
        
        cursor.close();
        db.close();
        return audiobookList;
    }
    
    public int updateAudiobook(Audiobook audiobook) {
        SQLiteDatabase db = this.getWritableDatabase();
        ContentValues values = new ContentValues();
        values.put(COLUMN_AUDIOBOOK_TITLE, audiobook.getTitle());
        values.put(COLUMN_AUDIOBOOK_AUTHOR, audiobook.getAuthor());
        values.put(COLUMN_AUDIOBOOK_COVER_PATH, audiobook.getCoverPath());
        values.put(COLUMN_AUDIOBOOK_AUDIO_PATH, audiobook.getAudioPath());
        values.put(COLUMN_AUDIOBOOK_DURATION, audiobook.getDuration());
        values.put(COLUMN_AUDIOBOOK_IS_FAVORITE, audiobook.isFavorite() ? 1 : 0);
        values.put(COLUMN_AUDIOBOOK_IS_FINISHED, audiobook.isFinished() ? 1 : 0);
        values.put(COLUMN_AUDIOBOOK_PROGRESS, audiobook.getProgress());
        
        int result = db.update(TABLE_AUDIOBOOKS, values, COLUMN_AUDIOBOOK_ID + "=?", 
                new String[]{String.valueOf(audiobook.hashCode())});
        db.close();
        return result;
    }
    
    public void deleteAudiobook(long id) {
        SQLiteDatabase db = this.getWritableDatabase();
        db.delete(TABLE_AUDIOBOOKS, COLUMN_AUDIOBOOK_ID + "=?", new String[]{String.valueOf(id)});
        db.close();
    }
    
    // Chapter methods
    public long addChapter(Chapter chapter, long audiobookId) {
        SQLiteDatabase db = this.getWritableDatabase();
        ContentValues values = new ContentValues();
        values.put(COLUMN_CHAPTER_AUDIOBOOK_ID, audiobookId);
        values.put(COLUMN_CHAPTER_TITLE, chapter.getTitle());
        values.put(COLUMN_CHAPTER_START_TIME, chapter.getStartTime());
        values.put(COLUMN_CHAPTER_END_TIME, chapter.getEndTime());
        values.put(COLUMN_CHAPTER_IS_COMPLETED, chapter.isCompleted() ? 1 : 0);
        
        long id = db.insert(TABLE_CHAPTERS, null, values);
        db.close();
        return id;
    }
    
    public List<Chapter> getChaptersForAudiobook(long audiobookId) {
        List<Chapter> chapterList = new ArrayList<>();
        SQLiteDatabase db = this.getReadableDatabase();
        Cursor cursor = db.rawQuery("SELECT * FROM " + TABLE_CHAPTERS + " WHERE " + COLUMN_CHAPTER_AUDIOBOOK_ID + "=?", 
                new String[]{String.valueOf(audiobookId)});
        
        if (cursor.moveToFirst()) {
            do {
                Chapter chapter = new Chapter(
                        cursor.getString(cursor.getColumnIndex(COLUMN_CHAPTER_TITLE)),
                        cursor.getInt(cursor.getColumnIndex(COLUMN_CHAPTER_START_TIME)),
                        cursor.getInt(cursor.getColumnIndex(COLUMN_CHAPTER_END_TIME))
                );
                chapter.setCompleted(cursor.getInt(cursor.getColumnIndex(COLUMN_CHAPTER_IS_COMPLETED)) == 1);
                chapterList.add(chapter);
            } while (cursor.moveToNext());
        }
        
        cursor.close();
        db.close();
        return chapterList;
    }
    
    // Bookmark methods
    public long addBookmark(Bookmark bookmark, long audiobookId) {
        SQLiteDatabase db = this.getWritableDatabase();
        ContentValues values = new ContentValues();
        values.put(COLUMN_BOOKMARK_AUDIOBOOK_ID, audiobookId);
        values.put(COLUMN_BOOKMARK_TITLE, bookmark.getTitle());
        values.put(COLUMN_BOOKMARK_TIME, bookmark.getTime());
        values.put(COLUMN_BOOKMARK_DESCRIPTION, bookmark.getDescription());
        
        long id = db.insert(TABLE_BOOKMARKS, null, values);
        db.close();
        return id;
    }
    
    public List<Bookmark> getBookmarksForAudiobook(long audiobookId) {
        List<Bookmark> bookmarkList = new ArrayList<>();
        SQLiteDatabase db = this.getReadableDatabase();
        Cursor cursor = db.rawQuery("SELECT * FROM " + TABLE_BOOKMARKS + " WHERE " + COLUMN_BOOKMARK_AUDIOBOOK_ID + "=?", 
                new String[]{String.valueOf(audiobookId)});
        
        if (cursor.moveToFirst()) {
            do {
                Bookmark bookmark = new Bookmark(
                        cursor.getString(cursor.getColumnIndex(COLUMN_BOOKMARK_TITLE)),
                        cursor.getInt(cursor.getColumnIndex(COLUMN_BOOKMARK_TIME)),
                        cursor.getString(cursor.getColumnIndex(COLUMN_BOOKMARK_DESCRIPTION))
                );
                bookmarkList.add(bookmark);
            } while (cursor.moveToNext());
        }
        
        cursor.close();
        db.close();
        return bookmarkList;
    }
}