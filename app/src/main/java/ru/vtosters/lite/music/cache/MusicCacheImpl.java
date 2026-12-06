package ru.vtosters.lite.music.cache;

import android.os.RemoteException;
import android.text.TextUtils;

import com.vk.dto.music.MusicTrack;

import java.util.ArrayList;
import java.util.List;

import bruhcollective.itaysonlab.libvkx.ILibVkxService;
import bruhcollective.itaysonlab.libvkx.client.LibVKXClient;
import bruhcollective.itaysonlab.libvkx.client.LibVKXClientImpl;
import com.vk.dto.music.Playlist;
import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.music.cache.delegate.MusicCacheDbDelegate;
import ru.vtosters.lite.music.cache.delegate.PlaylistCacheDbDelegate;
import ru.vtosters.lite.utils.AccountManagerUtils;
import ru.vtosters.lite.utils.AndroidUtils;
import ru.vtosters.lite.utils.music.MusicCacheStorageUtils;
import ru.vtosters.lite.utils.music.MusicCacheValidator;
import ru.vtosters.lite.utils.music.MusicTrackUtils;

public class MusicCacheImpl {
    public static void addTrack(MusicTrack track) {
        MusicCacheDbDelegate.addTrack(
                AndroidUtils.getGlobalContext(),
                track.y1(),
                track.I != null ? track.I.getId() + "" : "-1",
                track.f,
                !TextUtils.isEmpty(track.g) ? track.g : "",
                MusicTrackUtils.getArtists(track),
                track.I != null ? track.I.getTitle() : "",
                track.K,
                track.h,
                track.I != null && track.I.u1() != null);
    }

    public static void removeTrack(String trackId) {
        MusicCacheDbDelegate.removeTrack(AndroidUtils.getGlobalContext(), trackId);
        MusicCacheStorageUtils.removeTrackDirById(trackId);
    }

    public static List<MusicTrack> getAllOwnTracks() {
        return PlaylistCacheDbDelegate.getTracksInPlaylist(AndroidUtils.getGlobalContext(), AccountManagerUtils.getUserId() + "_-1");
    }

    public static List<MusicTrack> getPlaylistSongs(String owner_id, String playlist_id) {
        return PlaylistCacheDbDelegate.getTracksInPlaylist(AndroidUtils.getGlobalContext(), owner_id + "_" + playlist_id); // get songs from playlist
    }

    public static Playlist getPlaylist(String playlist_id, String owner_id) {
        return getPlaylistById(owner_id + "_" + playlist_id); // get playlist from db
    }

    public static List<Playlist> getPlaylists()  {
        return PlaylistCacheDbDelegate.getAllPlaylists(AndroidUtils.getGlobalContext()); // get all cached playlists
    }

    public static Playlist getPlaylistById(String query) {
        return PlaylistCacheDbDelegate.getPlaylistById(AndroidUtils.getGlobalContext(), query); // get playlist from db
    }

    public static boolean hasPlaylist() {
        return !PlaylistCacheDbDelegate.isPlaylistsDbEmpty(AndroidUtils.getGlobalContext()); // has playlists or not
    }

    public static long getTracksCount() {
        return !LibVKXClient.isIntegrationEnabled()
                ? PlaylistCacheDbDelegate.getTracksCountInPlaylist(AndroidUtils.getGlobalContext(),AccountManagerUtils.getUserId() + "_-1")
                : LibVKXClient.getInstance().runOnServiceSync(
                new LibVKXClientImpl.LibVKXActionGeneric<Long>() {
                    @Override
                    public Long run(ILibVkxService service) {
                        try {
                            return (long) service.getCache().size();
                        } catch (RemoteException e) {
                            e.fillInStackTrace();
                            return defaultValue();
                        }
                    }

                    @Override
                    public Long defaultValue() {
                        return 0L;
                    }
                });
    }

    public static boolean isCachedTrack(String trackId) {
        if (!MusicCacheDbDelegate.isCachedTrack(AndroidUtils.getGlobalContext(), trackId)) {
            return false;
        }
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_OFFLINE_READY)) {
            return true;
        }
        return MusicCacheValidator.getReadyFile(trackId) != null;
    }

    public static boolean isReadyTrack(String trackId) {
        return MusicCacheDbDelegate.isCachedTrack(AndroidUtils.getGlobalContext(), trackId)
                && MusicCacheValidator.getReadyFile(trackId) != null;
    }

    public static List<MusicTrack> filterReady(List<MusicTrack> tracks) {
        if (tracks == null || !FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_OFFLINE_READY)
                || LibVKXClient.isIntegrationEnabled()) {
            return tracks;
        }
        List<MusicTrack> ready = new ArrayList<>();
        for (MusicTrack track : tracks) {
            if (track != null && MusicCacheValidator.getReadyFile(track.y1()) != null) {
                ready.add(track);
            }
        }
        return ready;
    }

    public static boolean isEmpty() {
        return !LibVKXClient.isIntegrationEnabled() && getTracksCount() == 0L;
    }

    public static void clear() {
        MusicCacheDbDelegate.drop(AndroidUtils.getGlobalContext());
        PlaylistCacheDbDelegate.drop(AndroidUtils.getGlobalContext());
        MusicCacheStorageUtils.clear();
    }
}