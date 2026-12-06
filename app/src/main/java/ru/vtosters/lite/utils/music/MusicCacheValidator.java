// SPDX-License-Identifier: MIT
package ru.vtosters.lite.utils.music;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;

import ru.vtosters.lite.core.log.VtLog;

public final class MusicCacheValidator {
    private static final String TAG = "MusicCache";
    private static final long MIN_SIZE = 512L;
    private static final int MAX_SCAN = 128 * 1024;

    private MusicCacheValidator() {
    }

    public static File getReadyFile(String trackId) {
        if (trackId == null) {
            return null;
        }
        File file = MusicCacheStorageUtils.getTrackFile(trackId);
        if (isReady(file)) {
            return file;
        }
        File parent = file.getParentFile();
        File legacy = parent == null ? null : new File(parent, "track_old.mp3");
        if (isReady(legacy)) {
            if (legacy.renameTo(file) || isReady(file)) {
                VtLog.i(TAG, "recovered legacy tagged file for " + trackId);
                return file;
            }
            VtLog.w(TAG, "cannot recover legacy file for " + trackId);
        }
        return null;
    }

    public static boolean isReady(File file) {
        if (file == null || !file.isFile() || file.length() < MIN_SIZE) {
            return false;
        }
        try (FileInputStream input = new FileInputStream(file)) {
            long audioStart = 0L;
            byte[] header = new byte[10];
            int read = input.read(header);
            if (read == 10 && header[0] == 'I' && header[1] == 'D' && header[2] == '3') {
                audioStart = 10L + syncSafe(header, 6);
            } else {
                input.getChannel().position(0L);
            }
            if (audioStart >= file.length()) {
                return false;
            }
            if (audioStart > 0) {
                input.getChannel().position(audioStart);
            }
            int limit = (int) Math.min(MAX_SCAN, file.length() - audioStart);
            byte[] buffer = new byte[limit];
            int length = input.read(buffer);
            for (int i = 0; i + 1 < length; i++) {
                int first = buffer[i] & 0xFF;
                int second = buffer[i + 1] & 0xFF;
                if (first == 0xFF && (second & 0xE0) == 0xE0) {
                    return true;
                }
            }
        } catch (IOException error) {
            VtLog.w(TAG, "cannot validate " + file.getName(), error);
        }
        return false;
    }

    private static int syncSafe(byte[] data, int offset) {
        return ((data[offset] & 0x7F) << 21)
                | ((data[offset + 1] & 0x7F) << 14)
                | ((data[offset + 2] & 0x7F) << 7)
                | (data[offset + 3] & 0x7F);
    }
}
