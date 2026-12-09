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
public final class MusicRecentApi extends PlayerListener.a {
    private static final String TAG = "MusicRecent";
    private static final int MAX_RECENT = 20;
    private static final MusicRecentApi INSTANCE = new MusicRecentApi();

    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean registered;
    private int lastAccount;
    private String lastPlaylist = "";
    private static final String TRACK_COUNTS = "music_home_track_counts_";
    private static final int MIN_LISTEN_MS = 10_000;
    private String playbackId;
    private int playbackAccount;
    private boolean counted;
    private boolean countScheduled;
    private final Runnable countPlayback = () -> {
        countScheduled = false;
        HookGuard.safe(TAG, this::countCurrentTrack);
    };

    private MusicRecentApi() {
    }

    public static void watchPlayback() {
        INSTANCE.main.post(() -> {
            if (!INSTANCE.registered) {
                INSTANCE.registered = SmartShuffleListenerBridge.register(INSTANCE);
            }
            HookGuard.safe(TAG, INSTANCE::recordPlayback);
        });
    }

    @Override
    public void a(PlayState state, TrackInfo info) {
        main.post(() -> HookGuard.safe(TAG, this::recordPlayback));
    }

    @Override
    public void a(TrackInfo info) {
        main.post(() -> HookGuard.safe(TAG, this::recordPlayback));
    }

    private void recordPlayback() {
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_RECENT)
                && !FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_HOME_SECTIONS)) {
            return;
        }
        int account = AccountManagerUtils.getUserId();
        if (account <= 0) {
            return;
        }
        Player player = SmartShuffleQueueBridge.player();
        if (FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_HOME_SECTIONS)) {
            watchCurrentTrack(account, player);
        }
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

    private void watchCurrentTrack(int account, Player player) {
        TrackInfo info = player == null ? null : player.n();
        String id = info == null || info.f() == null ? null : info.f().v1();
        if (playbackAccount != account || !java.util.Objects.equals(playbackId, id)) {
            cancelTrackCount();
            playbackAccount = account;
            playbackId = id;
            counted = false;
        }
        if (id == null || player.l() != PlayState.PLAYING || counted) {
            cancelTrackCount();
        } else if (!countScheduled) {
            scheduleTrackCount(MIN_LISTEN_MS);
        }
    }

    private void cancelTrackCount() {
        main.removeCallbacks(countPlayback);
        countScheduled = false;
    }

    private void scheduleTrackCount(int delay) {
        countScheduled = main.postDelayed(countPlayback, delay);
    }

    private void countCurrentTrack() {
        Player player = SmartShuffleQueueBridge.player();
        TrackInfo info = player == null ? null : player.n();
        int account = AccountManagerUtils.getUserId();
        if (counted || account != playbackAccount || info == null || info.f() == null
                || !java.util.Objects.equals(playbackId, info.f().v1()) || player.l() != PlayState.PLAYING
                || !FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_HOME_SECTIONS)) return;
        var track = info.e();
        if (track == null || track.D1()) return;
        String id = track.y1();
        if (id == null || id.isEmpty()) return;
        if (info.g() < MIN_LISTEN_MS) {
            scheduleTrackCount(MIN_LISTEN_MS - Math.max(0, info.g()));
            return;
        }
        counted = true;
        JSONObject counts = trackCounts(account);
        try {
            counts.put(id, counts.optLong(id) + 1);
            List<String> sorted = rank(counts);
            if (sorted.size() > 256) counts.remove(sorted.get(sorted.size() - 1));
            Preferences.getPreferences().edit().putString(TRACK_COUNTS + account, counts.toString()).apply();
        } catch (JSONException error) {
            VtLog.w(TAG, "Could not save listening counts");
        }
    }

    public static List<String> mostPlayedTracks(int account) {
        return rank(trackCounts(account));
    }

    private static JSONObject trackCounts(int account) {
        try {
            return new JSONObject(Preferences.getPreferences().getString(TRACK_COUNTS + account, "{}"));
        } catch (JSONException error) {
            return new JSONObject();
        }
    }

    private static List<String> rank(JSONObject counts) {
        List<String> sorted = new ArrayList<>();
        counts.keys().forEachRemaining(sorted::add);
        sorted.sort(java.util.Comparator.comparingLong((String id) -> counts.optLong(id)).reversed()
                .thenComparing(java.util.Comparator.naturalOrder()));
        return sorted;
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
