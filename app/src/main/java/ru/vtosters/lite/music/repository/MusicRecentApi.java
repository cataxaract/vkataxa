// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.repository;

import com.vk.core.network.Network;
import com.vk.core.util.DeviceIdProvider;
import com.vk.dto.music.Playlist;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONObject;
import ru.vtosters.lite.utils.AccountManagerUtils;
import ru.vtosters.lite.utils.AndroidUtils;
import ru.vtosters.sponsorpost.utils.GzipDecompressor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.vk.core.network.Network.ClientType.CLIENT_API;
import static ru.vtosters.hooks.DateHook.getLocale;
import static ru.vtosters.lite.proxy.ProxyUtils.getApi;

/**
 * Server-side "recent" catalog used by the music home screen. The endpoint returns playlist
 * objects in the same catalog format as the native music feed.
 */
final class MusicRecentApi {
    private static final int MAX_RECENT = 20;

    private MusicRecentApi() {
    }

    static List<Playlist> fetch() throws Exception {
        String requestUrl = "https://" + getApi() + "/method/catalog.getAudio"
                + "?v=5.119"
                + "&https=1"
                + "&need_blocks=1"
                + "&lang=" + getLocale()
                + "&device_id=" + DeviceIdProvider.d(AndroidUtils.getGlobalContext())
                + "&url=" + "https://vk.com/audio?section=recent";

        Request request = new Request.a()
                .b(requestUrl)
                .a("Accept-Encoding", "gzip")
                .a("Authorization", "Bearer " + AccountManagerUtils.getUserToken())
                .a("User-Agent", Network.l.c().a())
                .a("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                .a();

        try (Response response = Network.b(CLIENT_API).a(request).execute()) {
            String raw = GzipDecompressor.decompressResponse(response);
            JSONObject root = new JSONObject(raw).optJSONObject("response");
            return root == null ? new ArrayList<>() : parse(root);
        }
    }

    private static List<Playlist> parse(JSONObject response) {
        Map<String, Playlist> byId = new LinkedHashMap<>();
        addPlaylists(response.optJSONArray("playlists"), byId);
        // The recent endpoint returns tracks; their album object is the only playlist-like
        // context available from the server. Deduplicate by owner/id and keep recent order.
        addAlbums(response.optJSONArray("audios"), byId);

        JSONObject catalog = response.optJSONObject("catalog");
        JSONArray sections = catalog == null ? null : catalog.optJSONArray("sections");
        if (sections != null) {
            for (int i = 0; i < sections.length(); i++) {
                JSONObject section = sections.optJSONObject(i);
                if (section == null) {
                    continue;
                }
                addPlaylists(section.optJSONArray("playlists"), byId);
                JSONArray blocks = section.optJSONArray("blocks");
                if (blocks == null) {
                    continue;
                }
                for (int b = 0; b < blocks.length(); b++) {
                    JSONObject block = blocks.optJSONObject(b);
                    if (block != null) {
                        addPlaylists(block.optJSONArray("playlists"), byId);
                    }
                }
            }
        }

        List<String> orderedIds = new ArrayList<>();
        collectPlaylistIds(sections, orderedIds);
        List<Playlist> result;
        if (orderedIds.isEmpty()) {
            result = new ArrayList<>(byId.values());
        } else {
            result = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String id : orderedIds) {
                Playlist playlist = byId.get(id);
                if (playlist != null && seen.add(id)) {
                    result.add(playlist);
                }
            }
        }

        if (result.size() > MAX_RECENT) {
            return new ArrayList<>(result.subList(0, MAX_RECENT));
        }
        return result;
    }

    private static void addAlbums(JSONArray audios, Map<String, Playlist> out) {
        if (audios == null) {
            return;
        }
        for (int i = 0; i < audios.length(); i++) {
            JSONObject audio = audios.optJSONObject(i);
            JSONObject album = audio == null ? null : audio.optJSONObject("album");
            if (album == null) {
                continue;
            }
            try {
                JSONObject json = new JSONObject(album.toString());
                if (!json.has("type")) {
                    json.put("type", 0);
                }
                if (!json.has("album_type")) {
                    json.put("album_type", "playlist");
                }
                if (!json.has("photo") && json.has("thumb")) {
                    json.put("photo", json.opt("thumb"));
                }
                Playlist playlist = new Playlist(json);
                String id = playlist.v1();
                if (id != null && !id.isEmpty()) {
                    out.putIfAbsent(id, playlist);
                }
            } catch (Throwable ignored) {
                // ignore malformed album entry; recent order is preserved for the rest
            }
        }
    }

    private static void addPlaylists(JSONArray array, Map<String, Playlist> out) {
        if (array == null) {
            return;
        }
        for (int i = 0; i < array.length(); i++) {
            JSONObject json = array.optJSONObject(i);
            if (json == null) {
                continue;
            }
            try {
                Playlist playlist = new Playlist(json);
                String id = playlist.v1();
                if (id != null && !id.isEmpty()) {
                    out.putIfAbsent(id, playlist);
                }
            } catch (Throwable ignored) {
                // ignore malformed playlist entry; the rest of the section still loads
            }
        }
    }

    private static void collectPlaylistIds(JSONArray sections, List<String> out) {
        if (sections == null) {
            return;
        }
        for (int i = 0; i < sections.length(); i++) {
            JSONObject section = sections.optJSONObject(i);
            JSONArray blocks = section == null ? null : section.optJSONArray("blocks");
            if (blocks == null) {
                continue;
            }
            for (int b = 0; b < blocks.length(); b++) {
                JSONObject block = blocks.optJSONObject(b);
                JSONArray ids = block == null ? null : block.optJSONArray("playlists_ids");
                if (ids == null) {
                    continue;
                }
                for (int n = 0; n < ids.length(); n++) {
                    String id = ids.optString(n, "");
                    if (!id.isEmpty()) {
                        out.add(id);
                    }
                }
            }
        }
    }
}
