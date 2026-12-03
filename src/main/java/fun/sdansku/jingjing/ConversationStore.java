package fun.sdansku.jingjing;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/** App-local rolling conversation history. Database operations are synchronous. */
public final class ConversationStore extends SQLiteOpenHelper {
    private static final String DATABASE_NAME = "jingjing_conversations.db";
    private static final int DATABASE_VERSION = 1;
    private static final String TAG = "JingjingConv";
    private static final int MAX_TURNS_PER_SESSION = 20;
    private static final int MAX_CONTENT_LENGTH = 4000;
    private static final int MAX_SESSION_KEY_LENGTH = 400;
    private static final String TABLE = "conversation_turns";
    private static final String SESSION_WHERE = "session_key = ?";

    public ConversationStore(Context context) {
        super(context.getApplicationContext(), DATABASE_NAME, null, DATABASE_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        // A single row keeps the pair together during reads, pruning, and deletion.
        db.execSQL("CREATE TABLE " + TABLE + " ("
                + "_id INTEGER PRIMARY KEY, "
                + "session_key TEXT NOT NULL, "
                + "user_content TEXT NOT NULL, "
                + "assistant_content TEXT NOT NULL)");
        db.execSQL("CREATE INDEX conversation_turns_session_id ON "
                + TABLE + " (session_key, _id)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // Idempotent and non-destructive: converge the schema without dropping rows.
        if (newVersion > oldVersion) {
            // Same definition as onCreate, guarded so re-running on a healthy db is a no-op.
            db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                    + "_id INTEGER PRIMARY KEY, "
                    + "session_key TEXT NOT NULL, "
                    + "user_content TEXT NOT NULL, "
                    + "assistant_content TEXT NOT NULL)");
            db.execSQL("CREATE INDEX IF NOT EXISTS conversation_turns_session_id ON "
                    + TABLE + " (session_key, _id)");
            Log.i(TAG, "conv_db upgrade " + oldVersion + " -> " + newVersion);
        } else if (oldVersion > newVersion) {
            // No data-shape change to apply when the schema moves backwards; keep rows as-is.
            Log.i(TAG, "conv_db downgrade " + oldVersion + " -> " + newVersion);
        }
    }

    /** Returns role/content objects in chronological order, user first in each turn. */
    public JSONArray history(String session) {
        String key = normalizeSession(session);
        JSONArray messages = new JSONArray();
        Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT user_content, assistant_content FROM ("
                        + "SELECT _id, user_content, assistant_content FROM " + TABLE
                        + " WHERE " + SESSION_WHERE + " ORDER BY _id DESC LIMIT "
                        + MAX_TURNS_PER_SESSION + ") ORDER BY _id ASC",
                new String[]{key});
        try {
            while (cursor.moveToNext()) {
                messages.put(message("user", cursor.getString(0)));
                messages.put(message("assistant", cursor.getString(1)));
            }
        } finally {
            cursor.close();
        }
        return messages;
    }

    /** Stores both messages and prunes old turns in the same transaction. */
    public void addTurn(String session, String user, String assistant) {
        String key = normalizeSession(session);
        ContentValues values = new ContentValues(3);
        values.put("session_key", key);
        values.put("user_content", capContent(user));
        values.put("assistant_content", capContent(assistant));

        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.insertOrThrow(TABLE, null, values);
            db.execSQL("DELETE FROM " + TABLE + " WHERE " + SESSION_WHERE
                            + " AND _id < (SELECT _id FROM " + TABLE
                            + " WHERE " + SESSION_WHERE + " ORDER BY _id DESC LIMIT 1 OFFSET "
                            + (MAX_TURNS_PER_SESSION - 1) + ")",
                    new Object[]{key, key});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /** Deletes all turns for the normalized session key. */
    public void clear(String session) {
        String key = normalizeSession(session);
        getWritableDatabase().delete(TABLE, SESSION_WHERE, new String[]{key});
    }

    private static String normalizeSession(String session) {
        if (session == null) {
            throw new IllegalArgumentException("Session key must not be null");
        }
        String key = ScopeKey.normalize(session);
        if (key == null || key.isEmpty() || key.length() > MAX_SESSION_KEY_LENGTH
                || key.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid session key");
        }
        return key;
    }

    private static String capContent(String content) {
        if (content == null) {
            throw new IllegalArgumentException("Message content must not be null");
        }
        if (content.length() <= MAX_CONTENT_LENGTH) {
            return content;
        }
        int end = MAX_CONTENT_LENGTH;
        if (Character.isHighSurrogate(content.charAt(end - 1))
                && Character.isLowSurrogate(content.charAt(end))) {
            end--;
        }
        return content.substring(0, end);
    }

    private static JSONObject message(String role, String content) {
        try {
            return new JSONObject().put("role", role).put("content", content);
        } catch (JSONException e) {
            throw new IllegalStateException("Could not encode conversation message", e);
        }
    }
}
