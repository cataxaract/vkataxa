package ru.vtosters.lite.music.downloader;

import android.util.Log;

import com.vk.dto.music.MusicTrack;

import java.io.File;

import bruhcollective.itaysonlab.libvkx.client.LibVKXClient;
import com.vk.dto.music.Playlist;
import ru.vtosters.lite.concurrent.VTExecutors;
import ru.vtosters.lite.music.cache.MusicCacheImpl;
import ru.vtosters.lite.music.cache.delegate.PlaylistCacheDbDelegate;
import ru.vtosters.lite.music.interfaces.Callback;
import ru.vtosters.lite.utils.AccountManagerUtils;
import ru.vtosters.lite.utils.AndroidUtils;
import ru.vtosters.lite.utils.IOUtils;
import ru.vtosters.lite.utils.music.MusicCacheStorageUtils;
import ru.vtosters.lite.utils.music.MusicTrackUtils;

public final class TrackDownloader {

    private TrackDownloader() { }

    public static void downloadTrack(MusicTrack track, String path, Callback callback) {
        File outDir = new File(path);
        if (!outDir.exists()) {
            if (outDir.mkdir()) {
                Log.v("TrackDownloader", "Directory created");
            } else {
                Log.e("TrackDownloader", "Directory creation failed");
            }
        }
        File outputFile = new File(outDir, IOUtils.getValidFileName(MusicTrackUtils.getArtists(track) + " - " + Mp3Downloader.getTitle(track)) + ".mp3");

        VTExecutors.getMusicDownloadExecutor().submit(() -> new Mp3Downloader(outputFile).download(track, callback, null));
    }

    public static void cacheTrack(MusicTrack track, Callback callback, Playlist playlist) {
        String trackId = LibVKXClient.asId(track);
        if (MusicCacheImpl.isCachedTrack(trackId)) {
            // BUG-54: the file is shared, but playlist membership is account-scoped.
            int account = AccountManagerUtils.getUserId();
            if (account != 0 && playlist != null) {
                PlaylistCacheDbDelegate.addTrackToPlaylist(
                        AndroidUtils.getGlobalContext(), playlist.v1(), trackId, account);
            }
            callback.onSuccess();
            return;
        }

        File outputFile = MusicCacheStorageUtils.getTrackFile(trackId);

        VTExecutors.getMusicDownloadExecutor().submit(() -> new CachedDownloader(new Mp3Downloader(outputFile)).download(track, callback, playlist));
    }
}
