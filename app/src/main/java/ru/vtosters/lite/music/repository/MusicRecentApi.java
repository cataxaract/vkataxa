// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.repository;

import android.os.Handler;
import android.os.Looper;

import com.vk.api.audio.AudioGetPlaylist;
import com.vk.api.base.ApiCallback;
import com.vk.api.sdk.exceptions.VKApiExecutionException;
import com.vk.dto.music.Playlist;
import com.vk.music.common.MusicPlaybackLaunchContext;
import com.vk.music.player.PlayState;
import com.vk.music.player.PlayerListener;
import com.vk.music.player.TrackInfo;
import com.vtosters.lite.audio.SmartShuffleListenerBridge;
import com.vtosters.lite.audio.player.Player;
import com.vtosters.lite.audio.player.SmartShuffleQueueBridge;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import ru.vtosters.hooks.other.Preferences;
import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.core.log.VtLog;
import ru.vtosters.lite.utils.AccountManagerUtils;

/** Recent launches of actual playlists, keyed by the playback context supplied by VK. */
final class MusicRecentApi extends PlayerListener.a {
    private static final String TAG = "MusicRecent";
    private static final int MAX_RECENT = 20;
    private static final MusicRecentApi INSTANCE = new MusicRecentApi();

    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean registered;
    private int lastAccount;
    private String lastPlaylist = "";

    private MusicRecentApi() {
    }

    static void watchPlayback() {
        INSTANCE.main.post(() -> {
            if (!INSTANCE.registered) {
                INSTANCE.registered = SmartShuffleListenerBridge.register(INSTANCE);
            }
            HookGuard.safe(TAG, INSTANCE::recordPlayback);
        });
    }

    @Override
    public void a(PlayState state, TrackInfo info) {
        if (state == PlayState.PLAYING) {
            main.post(() -> HookGuard.safe(TAG, this::recordPlayback));
        }
    }

    @Override
    public void a(TrackInfo info) {
        main.post(() -> HookGuard.safe(TAG, this::recordPlayback));
    }

    private void recordPlayback() {
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_RECENT)) {
            return;
        }
        int account = AccountManagerUtils.getUserId();
        if (account <= 0) {
            return;
        }
        Player player = SmartShuffleQueueBridge.player();
        if (player == null || player.l() != PlayState.PLAYING) {
            return;
        }
        MusicPlaybackLaunchContext context = player.j();
        String id = context == null ? "" : context.u1();
        if (account == lastAccount && id.equals(lastPlaylist)) {
            return;
        }
        lastAccount = account;
        lastPlaylist = id;
        String[] parts = id.split("_", -1);
        if (parts.length != 2) {
            return;
        }
        int owner;
        int playlistId;
        try {
            owner = Integer.parseInt(parts[0]);
            playlistId = Integer.parseInt(parts[1]);
        } catch (NumberFormatException ignored) {
            return;
        }
        if (owner == 0 || playlistId <= 0) {
            return;
        }
        long startedAt = System.currentTimeMillis();
        new AudioGetPlaylist.b(playlistId, owner, null).b(true).a(1).a().a(new ApiCallback<AudioGetPlaylist.c>() {
            @Override
            public void a(AudioGetPlaylist.c result) {
                if (result != null && isPlaylist(result.b) && id.equals(result.b.v1())) {
                    MusicRepositoryImpl.instance().recordRecentPlaylist(account, result.b, startedAt);
                    VtLog.i(TAG, "confirmed playlist playback for recent history");
                }
            }

            @Override
            public void a(VKApiExecutionException error) {
                // A failed metadata lookup does not change history or repeat the request.
                VtLog.w(TAG, "playlist metadata failed, VK code " + error.d());
            }
        }).a();
    }

    static List<Playlist> load(int account) {
        List<Playlist> playlists = new ArrayList<>();
        JSONArray entries = saved(account);
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            JSONObject json = entry == null ? null : entry.optJSONObject("playlist");
            if (json == null) {
                continue;
            }
            try {
                Playlist playlist = new Playlist(json);
                if (isPlaylist(playlist)) {
                    playlists.add(playlist);
                }
            } catch (Exception ignored) {
                // Ignore an invalid saved item.
            }
        }
        return playlists;
    }

    static void save(int account, Playlist playlist, long startedAt) throws JSONException {
        JSONArray before = saved(account);
        JSONArray after = new JSONArray();
        JSONObject candidate = new JSONObject().put("playlist", playlist.J()).put("started_at", startedAt);
        boolean added = false;
        for (int i = 0; i < before.length() && after.length() < MAX_RECENT; i++) {
            JSONObject entry = before.optJSONObject(i);
            JSONObject json = entry == null ? null : entry.optJSONObject("playlist");
            if (json == null) {
                continue;
            }
            String id = json.optInt("owner_id") + "_" + json.optInt("id");
            if (playlist.v1().equals(id)) {
                if (entry.optLong("started_at") >= startedAt) {
                    return;
                }
                continue;
            }
            if (!added && entry.optLong("started_at") <= startedAt) {
                after.put(candidate);
                added = true;
            }
            if (after.length() < MAX_RECENT) {
                after.put(entry);
            }
        }
        if (!added && after.length() < MAX_RECENT) {
            after.put(candidate);
        }
        Preferences.getPreferences().edit().putString(key(account), after.toString()).apply();
    }

    private static boolean isPlaylist(Playlist playlist) {
        return playlist != null && playlist.a > 0 && !playlist.u1()
                && ("playlist".equals(playlist.d) || "collection".equals(playlist.d));
    }

    private static JSONArray saved(int account) {
        try {
            return new JSONArray(Preferences.getPreferences().getString(key(account), "[]"));
        } catch (JSONException ignored) {
            return new JSONArray();
        }
    }

    private static String key(int account) {
        return "music_recent_launched_playlists_" + account;
    }
}
