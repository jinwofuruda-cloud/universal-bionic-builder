package com.hiweny.geminiagent;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

public class ChatDbHelper extends SQLiteOpenHelper {
    private static final String DB_NAME = "mcp_chats.db";
    private static final int DB_VER = 1;

    public ChatDbHelper(Context ctx) {
        super(ctx, DB_NAME, null, DB_VER);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE sessions (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "title TEXT NOT NULL, " +
                "updated_at INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE messages (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "session_id INTEGER NOT NULL, " +
                "role TEXT NOT NULL, " +
                "content TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    }

    public long createSession(String title) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("title", title == null || title.trim().isEmpty() ? "Sesi Baru" : title.trim());
        cv.put("updated_at", System.currentTimeMillis());
        return db.insert("sessions", null, cv);
    }

    public void touchSession(long sessionId, String maybeTitle) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("updated_at", System.currentTimeMillis());
        if (maybeTitle != null && !maybeTitle.trim().isEmpty()) {
            String t = maybeTitle.trim().replace('\n', ' ');
            if (t.length() > 42) t = t.substring(0, 42) + "...";
            cv.put("title", t);
        }
        db.update("sessions", cv, "id=?", new String[]{String.valueOf(sessionId)});
    }

    public void deleteSession(long sessionId) {
        SQLiteDatabase db = getWritableDatabase();
        db.delete("messages", "session_id=?", new String[]{String.valueOf(sessionId)});
        db.delete("sessions", "id=?", new String[]{String.valueOf(sessionId)});
    }

    public List<String[]> listSessions() {
        List<String[]> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = db.rawQuery(
                "SELECT s.id, s.title, s.updated_at, " +
                "(SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id) " +
                "FROM sessions s ORDER BY s.updated_at DESC", null);
        while (c.moveToNext()) {
            out.add(new String[]{
                    String.valueOf(c.getLong(0)),
                    c.getString(1),
                    String.valueOf(c.getLong(2)),
                    String.valueOf(c.getInt(3))
            });
        }
        c.close();
        return out;
    }

    public void addMessage(long sessionId, String role, String content) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("session_id", sessionId);
        cv.put("role", role);
        cv.put("content", content);
        cv.put("created_at", System.currentTimeMillis());
        db.insert("messages", null, cv);
        ContentValues up = new ContentValues();
        up.put("updated_at", System.currentTimeMillis());
        db.update("sessions", up, "id=?", new String[]{String.valueOf(sessionId)});
    }

    public List<String[]> getMessages(long sessionId) {
        List<String[]> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = db.rawQuery(
                "SELECT role, content FROM messages WHERE session_id=? ORDER BY id ASC",
                new String[]{String.valueOf(sessionId)});
        while (c.moveToNext()) {
            out.add(new String[]{c.getString(0), c.getString(1)});
        }
        c.close();
        return out;
    }

    public void clearMessages(long sessionId) {
        SQLiteDatabase db = getWritableDatabase();
        db.delete("messages", "session_id=?", new String[]{String.valueOf(sessionId)});
    }
}
