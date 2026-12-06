package ru.vtosters.lite.music.cache.db;

import android.annotation.SuppressLint;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;
import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Playlist;
import org.json.JSONException;
import org.json.JSONObject;
import ru.vtosters.lite.music.cache.MusicCacheImpl;
import ru.vtosters.lite.music.cache.helpers.PlaylistHelper;
import ru.vtosters.lite.music.cache.helpers.TracklistHelper;
import ru.vtosters.lite.utils.music.MusicCacheStorageUtils;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.List;

import static ru.vtosters.lite.utils.music.MusicCacheStorageUtils.*;

public class PlaylistCacheDb extends SQLiteOpenHelper implements AutoCloseable {
    public PlaylistCacheDb(Context context) {
        super(context, Constants.DB_NAME, null, Constants.DV_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL(Constants.CREATE_QUERY);
        db.execSQL(Constants.CREATE_PLAYLIST_TRACKS_QUERY);
    }

    private static Playlist fromCursor(Cursor cur) throws JSONException {
        @SuppressLint("Range")
        String photoString = cur.getString(cur.getColumnIndex(Constants.COLUMN_PHOTO));
        JSONObject photo = null;

        try {
            photo = new JSONObject(photoString);
        } catch (JSONException e) {
            // ok and
        }

        @SuppressLint("Range")
        JSONObject playlist = PlaylistHelper.generatePlaylist(
                cur.getInt(cur.getColumnIndex(Constants.COLUMN_ID)),
                cur.getInt(cur.getColumnIndex(Constants.COLUMN_OWNER_ID)),
                Boolean.parseBoolean(cur.getString(cur.getColumnIndex(Constants.COLUMN_IS_EXPLICIT))),
                cur.getString(cur.getColumnIndex(Constants.COLUMN_TITLE)),
                cur.getString(cur.getColumnIndex(Constants.COLUMN_DESCRIPTION)),
                photo);

        Log.d("Playlist", "generated " + Playlist.U.a(playlist).v1());

        return Playlist.U.a(playlist);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // BUG-54: never drop cached playlists/tracks; legacy rows stay with account NULL.
        if (oldVersion < 2) {
            db.execSQL(Constants.CREATE_PLAYLIST_TRACKS_QUERY_IF_NOT_EXISTS);
        }
        if (oldVersion < 3) {
            addColumnIfMissing(db, Constants.TABLE_NAME, Constants.COLUMN_ACCOUNT);
            addColumnIfMissing(db, Constants.TABLE_PLAYLIST_TRACKS, Constants.COLUMN_ACCOUNT);
        }
    }

    private static void addColumnIfMissing(SQLiteDatabase db, String table, String column) {
        try (Cursor cursor = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            int nameIndex = cursor.getColumnIndex("name");
            while (cursor.moveToNext()) {
                if (column.equals(cursor.getString(nameIndex))) {
                    return;
                }
            }
        }
        db.execSQL("ALTER TABLE " + table + " ADD COLUMN " + column + " INTEGER");
    }

    public void addPlaylist(int id, int ownerId, boolean isExplicit, String title, String description,
                            JSONObject photo, int account) {
        ContentValues values = new ContentValues();
        values.put(Constants.COLUMN_ID, id);
        values.put(Constants.COLUMN_OWNER_ID, ownerId);
        values.put(Constants.COLUMN_IS_EXPLICIT, isExplicit);
        values.put(Constants.COLUMN_TITLE, title);
        values.put(Constants.COLUMN_DESCRIPTION, description);
        values.put(Constants.COLUMN_PHOTO, String.valueOf(photo));
        values.put(Constants.COLUMN_ACCOUNT, account);

        getWritableDatabase().insert(Constants.TABLE_NAME, null, values);
    }

    private void deletePlaylist(int id, int ownerId, int account) {
        getWritableDatabase().delete(Constants.TABLE_NAME,
                Constants.COLUMN_ID + " = ? AND " + Constants.COLUMN_OWNER_ID + " = ? AND "
                        + Constants.COLUMN_ACCOUNT + " = ?",
                new String[]{String.valueOf(id), String.valueOf(ownerId), String.valueOf(account)});
    }

    public boolean isCachedPlaylist(int id, int ownerId, int account) {
        Cursor cursor = getReadableDatabase().query(Constants.TABLE_NAME,
                new String[]{Constants.COLUMN_ID},
                Constants.COLUMN_ID + " = ? AND " + Constants.COLUMN_OWNER_ID + " = ? AND "
                        + Constants.COLUMN_ACCOUNT + " = ?",
                new String[]{String.valueOf(id), String.valueOf(ownerId), String.valueOf(account)},
                null, null, null);
        boolean exists = cursor.getCount() > 0;
        cursor.close();
        return exists;
    }

    public long getPlaylistsCount(int account) {
        return DatabaseUtils.queryNumEntries(getReadableDatabase(), Constants.TABLE_NAME,
                Constants.COLUMN_ACCOUNT + " = ?", new String[]{String.valueOf(account)});
    }

    public void deletePlaylistWithTracks(String playlistId, int account) {
        SQLiteDatabase db = getWritableDatabase();
        String[] parts = playlistId.split("_");
        int id = Integer.parseInt(parts[1]);
        int ownerId = Integer.parseInt(parts[0]);

        // Get all tracks in the playlist
        List<MusicTrack> tracks = getTracksInPlaylist(playlistId, account);

        // Delete the playlist
        deletePlaylist(id, ownerId, account);

        // Delete each track from the playlist_tracks table
        removePlaylistThumb(playlistId);
        for (MusicTrack track : tracks) {
            String trackId = track.y1();
            removeTrackFromPlaylist(playlistId, trackId, account);

            if (!isTrackInAnyOtherPlaylist(trackId, playlistId, account)) {
                MusicCacheImpl.removeTrack(trackId);
                Log.d("Playlist", "removed " + trackId);
            }
        }

        // Delete all entries from the playlist_tracks table for this playlist and account
        db.delete(Constants.TABLE_PLAYLIST_TRACKS,
                Constants.COLUMN_PLAYLIST_ID + " = ? AND " + Constants.COLUMN_ACCOUNT + " = ?",
                new String[]{playlistId, String.valueOf(account)});
    }

    private boolean isTrackInAnyOtherPlaylist(String trackId, String playlistId, int account) {
        SQLiteDatabase db = getReadableDatabase();
        Cursor cursor = db.query(
                Constants.TABLE_PLAYLIST_TRACKS,
                null,
                Constants.COLUMN_TRACK_ID + " = ? AND " + Constants.COLUMN_PLAYLIST_ID + " != ? AND "
                        + Constants.COLUMN_ACCOUNT + " = ?",
                new String[]{trackId, playlistId, String.valueOf(account)},
                null, null, null
        );
        boolean exists = cursor.getCount() > 0;
        cursor.close();
        return exists;
    }

    public List<Playlist> getAllPlaylists(int account) {
        Cursor cursor = getReadableDatabase().query(Constants.TABLE_NAME, null,
                Constants.COLUMN_ACCOUNT + " = ?", new String[]{String.valueOf(account)},
                null, null, null);
        List<Playlist> playlists = getPlaylistsWithCursor(cursor);
        cursor.close();
        return playlists;
    }

    public Playlist getPlaylistById(int id, int ownerId, int account) {
        SQLiteDatabase db = getReadableDatabase();
        Cursor cursor = db.query(Constants.TABLE_NAME, null,
                Constants.COLUMN_ID + " = ? AND " + Constants.COLUMN_OWNER_ID + " = ? AND "
                        + Constants.COLUMN_ACCOUNT + " = ?",
                new String[]{String.valueOf(id), String.valueOf(ownerId), String.valueOf(account)},
                null, null, null);
        Playlist playlist = null;
        if (cursor.moveToFirst()) {
            try {
                playlist = fromCursor(cursor);
            } catch (JSONException e) {
                throw new RuntimeException(e);
            }
        }
        cursor.close();
        return playlist;
    }

    private List<Playlist> getPlaylistsWithCursor(Cursor cur) {
        List<Playlist> playlists = new ArrayList<>();
        while (cur.moveToNext()) {
            try {
                playlists.add(fromCursor(cur));
            } catch (JSONException e) {
                throw new RuntimeException(e);
            }
        }
        return playlists;
    }

    public long getTracksCountInPlaylist(String playlistId, int account) {
        SQLiteDatabase db = getReadableDatabase();
        Cursor cursor = db.query(
                Constants.TABLE_PLAYLIST_TRACKS,
                new String[]{Constants.COLUMN_TRACK_ID},
                Constants.COLUMN_PLAYLIST_ID + " = ? AND " + Constants.COLUMN_ACCOUNT + " = ?",
                new String[]{playlistId, String.valueOf(account)},
                null, null, null
        );

        long count = cursor.getCount();
        cursor.close();
        return count;
    }

    public List<String> getAllPlaylistIds(int account) {
        SQLiteDatabase db = getReadableDatabase();
        List<String> playlistIds = new ArrayList<>();
        Cursor cursor = db.query(
                Constants.TABLE_NAME,
                new String[]{Constants.COLUMN_ID, Constants.COLUMN_OWNER_ID},
                Constants.COLUMN_ACCOUNT + " = ?", new String[]{String.valueOf(account)},
                null, null, null
        );

        if (cursor.moveToFirst()) {
            do {
                String playlistId = cursor.getString(cursor.getColumnIndexOrThrow(Constants.COLUMN_OWNER_ID)) + "_" + cursor.getString(cursor.getColumnIndexOrThrow(Constants.COLUMN_ID));
                playlistIds.add(playlistId);
            } while (cursor.moveToNext());
        }

        cursor.close();
        return playlistIds;
    }

    public boolean isPlaylistsDbEmpty(int account) {
        SQLiteDatabase db = getReadableDatabase();
        Cursor cursor = db.rawQuery("SELECT EXISTS(SELECT 1 FROM " + Constants.TABLE_NAME
                + " WHERE " + Constants.COLUMN_ACCOUNT + " = ? LIMIT 1)",
                new String[]{String.valueOf(account)});
        cursor.moveToFirst();
        boolean isEmpty = cursor.getInt(0) == 0;
        cursor.close();
        return isEmpty;
    }

    public void addTrackToPlaylist(String playlistId, String trackId, int account) {
        ContentValues values = new ContentValues();
        values.put(Constants.COLUMN_PLAYLIST_ID, playlistId);
        values.put(Constants.COLUMN_TRACK_ID, trackId);
        values.put(Constants.COLUMN_ACCOUNT, account);
        getWritableDatabase().insert(Constants.TABLE_PLAYLIST_TRACKS, null, values);
    }

    public void removeTrackFromPlaylist(String playlistId, String trackId, int account) {
        getWritableDatabase().delete(Constants.TABLE_PLAYLIST_TRACKS,
                Constants.COLUMN_PLAYLIST_ID + " = ? AND " + Constants.COLUMN_TRACK_ID + " = ? AND "
                        + Constants.COLUMN_ACCOUNT + " = ?",
                new String[]{playlistId, trackId, String.valueOf(account)});
    }

    public boolean isPlaylistEmpty(String playlistId, int account) {
        SQLiteDatabase db = getReadableDatabase();
        Cursor cursor = db.rawQuery("SELECT EXISTS(SELECT 1 FROM " + Constants.TABLE_PLAYLIST_TRACKS
                + " WHERE " + Constants.COLUMN_PLAYLIST_ID + " = ? AND "
                + Constants.COLUMN_ACCOUNT + " = ? LIMIT 1)",
                new String[]{playlistId, String.valueOf(account)});
        cursor.moveToFirst();
        boolean isEmpty = cursor.getInt(0) == 0;
        cursor.close();
        return isEmpty;
    }

    public boolean isTrackInPlaylist(String playlistId, String trackId, int account) {
        try (Cursor cursor = getReadableDatabase().query(
                Constants.TABLE_PLAYLIST_TRACKS,
                new String[]{Constants.COLUMN_TRACK_ID},
                Constants.COLUMN_PLAYLIST_ID + " = ? AND " + Constants.COLUMN_TRACK_ID + " = ? AND "
                        + Constants.COLUMN_ACCOUNT + " = ?",
                new String[]{playlistId, trackId, String.valueOf(account)},
                null, null, null)) {
            return cursor.moveToFirst();
        }
    }

    public boolean isTrackReferenced(String trackId, int account) {
        try (Cursor cursor = getReadableDatabase().query(
                Constants.TABLE_PLAYLIST_TRACKS,
                new String[]{Constants.COLUMN_TRACK_ID},
                Constants.COLUMN_TRACK_ID + " = ? AND " + Constants.COLUMN_ACCOUNT + " = ?",
                new String[]{trackId, String.valueOf(account)},
                null, null, null)) {
            return cursor.moveToFirst();
        }
    }

    public List<MusicTrack> getTracksInPlaylist(String playlistId, int account) {
        SQLiteDatabase db = getReadableDatabase();
        Cursor cursor = db.query(
                Constants.TABLE_PLAYLIST_TRACKS,
                new String[]{Constants.COLUMN_TRACK_ID},
                Constants.COLUMN_PLAYLIST_ID + " = ? AND " + Constants.COLUMN_ACCOUNT + " = ?",
                new String[]{playlistId, String.valueOf(account)},
                null, null, null
        );

        List<MusicTrack> tracks = new ArrayList<>();
        while (cursor.moveToNext()) {
            @SuppressLint("Range")
            String trackId = cursor.getString(cursor.getColumnIndex(Constants.COLUMN_TRACK_ID));
            MusicTrack track = TracklistHelper.getTrack(trackId);

            Log.d("Playlist", "add " + trackId + " to playlist " + playlistId);

            if (track != null) {
                tracks.add(track);
            }
        }

        cursor.close();
        return tracks;
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.setForeignKeyConstraintsEnabled(true);
    }

    @Retention(RetentionPolicy.SOURCE)
    public @interface Constants {
        int DV_VERSION = 0x3;
        String DB_NAME = "vt_lite_cache_playlists.db";
        String TABLE_NAME = "playlists";

        //columns
        String COLUMN_ID = "id";
        String COLUMN_OWNER_ID = "owner_id";
        String COLUMN_IS_EXPLICIT = "is_explicit";
        String COLUMN_TITLE = "title";
        String COLUMN_DESCRIPTION = "description";
        String COLUMN_PHOTO = "photo";
        String COLUMN_ACCOUNT = "account";

        // tracks
        String COLUMN_TRACK_ID = "track_id";
        String TABLE_PLAYLIST_TRACKS = "playlist_tracks";
        String COLUMN_PLAYLIST_ID = "playlist_id";

        //queries
        String CREATE_QUERY = "create table " + TABLE_NAME
                + "("
                + COLUMN_ID + " INTEGER PRIMARY KEY autoincrement,"
                + COLUMN_OWNER_ID + " INTEGER not null,"
                + COLUMN_IS_EXPLICIT + " TEXT not null,"
                + COLUMN_TITLE + " TEXT not null,"
                + COLUMN_DESCRIPTION + " TEXT not null,"
                + COLUMN_PHOTO + " TEXT not null,"
                + COLUMN_ACCOUNT + " INTEGER"
                + ")";

        String CREATE_PLAYLIST_TRACKS_QUERY = "create table " + TABLE_PLAYLIST_TRACKS + "("
                + COLUMN_PLAYLIST_ID + " TEXT not null,"
                + COLUMN_TRACK_ID + " TEXT not null,"
                + COLUMN_ACCOUNT + " INTEGER"
                + ")";

        String CREATE_PLAYLIST_TRACKS_QUERY_IF_NOT_EXISTS = "create table if not exists "
                + TABLE_PLAYLIST_TRACKS + "("
                + COLUMN_PLAYLIST_ID + " TEXT not null,"
                + COLUMN_TRACK_ID + " TEXT not null,"
                + COLUMN_ACCOUNT + " INTEGER"
                + ")";

        String DROP_QUERY = "drop table if exists " + TABLE_NAME;
    }
}
