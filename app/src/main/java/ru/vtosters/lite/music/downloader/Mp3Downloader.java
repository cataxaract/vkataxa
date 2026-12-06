package ru.vtosters.lite.music.downloader;

import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;
import android.util.Log;

import com.google.android.exoplayer2.source.hls.playlist.e;
import com.google.android.exoplayer2.source.hls.playlist.f;
import com.google.android.exoplayer2.source.hls.playlist.f.a;
import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Playlist;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import ru.vtosters.hooks.other.Preferences;
import ru.vtosters.lite.music.converter.ts.MpegDemuxer;
import ru.vtosters.lite.music.interfaces.Callback;
import ru.vtosters.lite.music.interfaces.ITrackDownloader;
import ru.vtosters.lite.utils.IOUtils;
import ru.vtosters.lite.utils.music.MusicCacheValidator;

public final class Mp3Downloader implements ITrackDownloader {
    private static final String TAG = "Mp3Downloader";

    private final File outputFile;

    public Mp3Downloader(File outputFile) {
        this.outputFile = outputFile;
    }

    @Override
    public void download(MusicTrack track, Callback callback, Playlist playlist) {
        try {
            String uri = track.D;
            if (TextUtils.isEmpty(uri)) {
                callback.onFailure(new IOException("link error: " + track.y1()));
                return;
            }

            if (uri.contains("master.m3u8?siren=1")) {
                String content = IOUtils.readAllLines(new URL(uri).openStream());
                String replacement = content.split("\n")[2].trim();
                uri = uri.replace("master.m3u8?siren=1", replacement);
            }

            var tsParser = new com.google.android.exoplayer2.source.hls.playlist.h(e.a(uri));
            var baseUri = uri.substring(0, uri.lastIndexOf("/") + 1);
            var segments = ((f) tsParser.a(Uri.parse(baseUri), IOUtils.openStream(uri))).o;

            File part = new File(outputFile.getAbsolutePath() + ".part");
            boolean published = false;
            try {
                byte[] buff = getMergedTs(baseUri, segments, callback);
                if (buff.length == 0) {
                    throw new IOException("empty stream");
                }
                MpegDemuxer.convert(buff, part.getAbsolutePath());
                if (Preferences.getBoolValue("setMetaData", false) && !ID3Tagger.tag(part, track)) {
                    Log.w(TAG, "metadata tagging failed, keeping audio");
                }
                if (!MusicCacheValidator.isReady(part)) {
                    throw new IOException("downloaded file is not a valid mp3");
                }
                if (!replace(part, outputFile)) {
                    throw new IOException("cannot publish mp3");
                }
                published = true;
            } finally {
                if (!published && part.exists()) {
                    part.delete();
                }
            }
            callback.onSuccess();
        } catch (IOException | GeneralSecurityException | RuntimeException error) {
            Log.e(TAG, "download failed: " + track.y1(), error);
            callback.onFailure(error);
        }
    }

    private static boolean replace(File source, File target) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Files.move(source.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                return true;
            } catch (Exception error) {
                Log.w(TAG, "atomic move failed, falling back to rename", error);
            }
        }
        return source.renameTo(target);
    }

    private static byte[] getMergedTs(String baseUri, List<a> segments, Callback callback) throws IOException, GeneralSecurityException {
        byte[] total = new byte[0];

        int size = segments.size();
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS7Padding");

        int progress = 0;
        for (var segment : segments) {
            var buff = IOUtils.readFully(IOUtils.openStream(baseUri + segment.a/*url*/));
            if (!TextUtils.isEmpty(segment.g)) {
                var cipherKey = new SecretKeySpec(IOUtils.readFully(IOUtils.openStream(segment.g)), "AES");
                var cipherBytes = segment.h.getBytes();
                //if IV doesn't pass, it must be created manually
                if (cipherBytes.length != 16) cipherBytes = new byte[16];
                var cipherIv = new IvParameterSpec(cipherBytes);
                cipher.init(Cipher.DECRYPT_MODE, cipherKey, cipherIv);
                buff = cipher.doFinal(buff);
            }

            // copy on write
            final int len = total.length, n = buff.length;
            byte[] newBytes = Arrays.copyOf(total, len + n);
            System.arraycopy(buff, 0, newBytes, len, n);
            total = newBytes;

            callback.onProgress(10 + Math.round(80.0F * (++progress) / size));
        }
        return total;
    }

    static String getTitle(MusicTrack track) {
        return track.f + (!TextUtils.isEmpty(track.g) ? '(' + track.g + ')' : "");
    }
}
