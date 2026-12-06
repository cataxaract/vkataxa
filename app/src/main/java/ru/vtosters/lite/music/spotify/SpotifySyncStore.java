package ru.vtosters.lite.music.spotify;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;
import ru.vtosters.lite.utils.AccountManagerUtils;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class SpotifySyncStore {
    private static final Object LOCK = new Object();
    private static final String FILE = "spotify_sync.json";

    private SpotifySyncStore() {
    }

    public static final class Entry {
        /** BUG-55: owner of this mapping is the account that launched the import. */
        public int account;
        public String spotifyId;
        public String name;
        public int vkOwnerId;
        public int vkPlaylistId;
        public long lastSync;
        /** True only when the app created this playlist for the import; user playlists stay safe. */
        public boolean created;
        /** MU-20: SHA-256 of the last CSV that produced this mapping (empty for Spotify API). */
        public String csvHash = "";
        public Map<String, String> tracks = new LinkedHashMap<>();

        public boolean valid() {
            return spotifyId != null && vkOwnerId != 0 && vkPlaylistId != 0;
        }
    }

    public static List<Entry> all(Context context) {
        int account = AccountManagerUtils.getUserId();
        if (account == 0) {
            return new ArrayList<>();
        }
        synchronized (LOCK) {
            List<Entry> result = new ArrayList<>();
            for (Entry entry : read(context).values()) {
                if (entry.account == account) {
                    result.add(entry);
                }
            }
            return result;
        }
    }

    public static Entry get(Context context, String spotifyId) {
        int account = AccountManagerUtils.getUserId();
        if (account == 0) {
            return null;
        }
        synchronized (LOCK) {
            Entry entry = read(context).get(account + "|" + spotifyId);
            return entry != null && entry.account == account ? entry : null;
        }
    }

    public static void put(Context context, Entry entry) {
        if (entry == null) {
            return;
        }
        int account = entry.account > 0 ? entry.account : AccountManagerUtils.getUserId();
        if (account == 0) {
            return;
        }
        entry.account = account;
        synchronized (LOCK) {
            Map<String, Entry> map = read(context);
            map.put(account + "|" + entry.spotifyId, entry);
            write(context, map);
        }
    }

    public static void remove(Context context, String spotifyId) {
        int account = AccountManagerUtils.getUserId();
        if (account == 0) {
            return;
        }
        synchronized (LOCK) {
            Map<String, Entry> map = read(context);
            map.remove(account + "|" + spotifyId);
            write(context, map);
        }
    }

    private static File file(Context context) {
        return new File(context.getFilesDir(), FILE);
    }

    private static Map<String, Entry> read(Context context) {
        Map<String, Entry> result = new LinkedHashMap<>();
        File file = file(context);
        if (!file.exists()) {
            return result;
        }

        try (FileInputStream input = new FileInputStream(file)) {
            byte[] data = new byte[(int) file.length()];
            int read = input.read(data);
            if (read <= 0) {
                return result;
            }

            JSONObject root = new JSONObject(new String(data, 0, read, StandardCharsets.UTF_8));
            JSONArray items = root.optJSONArray("playlists");
            if (items == null) {
                return result;
            }

            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) {
                    continue;
                }

                Entry entry = new Entry();
                entry.account = item.optInt("account", 0);
                entry.spotifyId = item.optString("spotify_id", "");
                entry.name = item.optString("name", "");
                entry.vkOwnerId = item.optInt("vk_owner_id", 0);
                entry.vkPlaylistId = item.optInt("vk_playlist_id", 0);
                entry.lastSync = item.optLong("last_sync", 0L);
                entry.created = item.optBoolean("created", false);
                entry.csvHash = item.optString("csv_hash", "");

                JSONObject tracks = item.optJSONObject("tracks");
                if (tracks != null) {
                    java.util.Iterator<String> keys = tracks.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        entry.tracks.put(key, tracks.optString(key, ""));
                    }
                }

                if (!entry.spotifyId.isEmpty()) {
                    result.put(entry.account + "|" + entry.spotifyId, entry);
                }
            }
        } catch (Exception ignored) {
        }

        return result;
    }

    private static void write(Context context, Map<String, Entry> map) {
        try {
            JSONArray items = new JSONArray();
            for (Entry entry : map.values()) {
                JSONObject item = new JSONObject();
                item.put("account", entry.account);
                item.put("spotify_id", entry.spotifyId);
                item.put("name", entry.name);
                item.put("vk_owner_id", entry.vkOwnerId);
                item.put("vk_playlist_id", entry.vkPlaylistId);
                item.put("last_sync", entry.lastSync);
                item.put("created", entry.created);
                item.put("csv_hash", entry.csvHash == null ? "" : entry.csvHash);

                JSONObject tracks = new JSONObject();
                for (Map.Entry<String, String> track : entry.tracks.entrySet()) {
                    tracks.put(track.getKey(), track.getValue());
                }
                item.put("tracks", tracks);
                items.put(item);
            }

            JSONObject root = new JSONObject();
            root.put("playlists", items);

            try (FileOutputStream output = new FileOutputStream(file(context))) {
                output.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }
}
