package ru.vtosters.lite.music.downloader;

import android.util.Log;

import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Playlist;
import ru.vtosters.lite.music.interfaces.Callback;

import java.io.File;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class PlaylistDownloader {
    public static void downloadPlaylist(List<MusicTrack> playlist, String playlistName, String path, Callback callback) {
        var outDir = new File(path);
        if (!outDir.exists())
            if (outDir.mkdirs()) Log.v("PlaylistDownloader", "Directory created");
            else Log.e("PlaylistDownloader", "Directory creation failed");
        start(playlist, callback, false, null, path);
    }

    public static void cachePlaylist(List<MusicTrack> playlist, Callback callback, Playlist playlistId) {
        start(playlist, callback, true, playlistId, null);
    }

    private static void start(List<MusicTrack> playlist, Callback callback, boolean cache,
                              Playlist playlistId, String path) {
        if (playlist == null || playlist.isEmpty()) {
            callback.onSuccess();
            return;
        }
        Callback delegate = new AggregateCallback(playlist.size(), callback);
        for (MusicTrack track : playlist) {
            Callback.CompletableFutureCallback future = new Callback.CompletableFutureCallback(delegate);
            if (cache) {
                TrackDownloader.cacheTrack(track, future, playlistId);
            } else {
                TrackDownloader.downloadTrack(track, path, future);
            }
        }
    }

    public static final class AggregateCallback implements Callback {
        private final int total;
        private final Callback origin;
        private final AtomicInteger completed = new AtomicInteger();
        private final AtomicReference<Throwable> firstError = new AtomicReference<>();
        private final AtomicInteger finished = new AtomicInteger();

        public AggregateCallback(int total, Callback origin) {
            this.total = total;
            this.origin = origin;
        }

        @Override
        public void onProgress(int progress) {
        }

        @Override
        public void onSuccess() {
            int done = completed.incrementAndGet();
            if (done < total) {
                origin.onProgress(done);
            }
            finish(done);
        }

        @Override
        public void onFailure(Throwable error) {
            firstError.compareAndSet(null, error);
            int done = completed.incrementAndGet();
            if (done < total) {
                origin.onProgress(done);
            }
            finish(done);
        }

        private void finish(int done) {
            if (done != total || !finished.compareAndSet(0, 1)) {
                return;
            }
            Throwable error = firstError.get();
            if (error == null) {
                origin.onSuccess();
            } else {
                origin.onFailure(error);
            }
        }

        @Override
        public void onSizeReceived(long size, long header) {
        }
    }
}
