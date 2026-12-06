package ru.vtosters.hooks.music;

import java.io.File;

import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.core.log.VtLog;
import ru.vtosters.lite.core.music.MusicRepository;
import ru.vtosters.lite.music.repository.MusicRepositoryImpl;
import ru.vtosters.lite.utils.music.MusicCacheStorageUtils;
import ru.vtosters.lite.utils.music.MusicCacheValidator;

public class MusicCacheFilesHook {
    private static final String TAG = "MusicCache";

    private static MusicRepository repo() {
        return MusicRepositoryImpl.get();
    }

    public static File getTrackFile(String trackId) {
        return HookGuard.safe(TAG, null, () -> {
            if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_OFFLINE_READY)) {
                return MusicCacheStorageUtils.getTrackFile(trackId);
            }
            File ready = MusicCacheValidator.getReadyFile(trackId);
            if (ready != null) {
                VtLog.i(TAG, "offline hit " + trackId);
                return ready;
            }
            return MusicCacheStorageUtils.getTrackFile(trackId);
        });
    }

    public static boolean isTrackExist(String trackId) {
        return HookGuard.safe(TAG, false, () -> repo().isCachedTrack(trackId));
    }
}
