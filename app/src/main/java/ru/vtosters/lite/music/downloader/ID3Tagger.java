package ru.vtosters.lite.music.downloader;

import android.util.Log;

import com.mpatric.mp3agic.ID3v23Tag;
import com.mpatric.mp3agic.Mp3File;
import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Artist;

import java.io.File;
import java.util.stream.Collectors;

import ru.vtosters.hooks.other.Preferences;

public class ID3Tagger {
    public static boolean tag(File file, MusicTrack track) {
        File oldFile = new File(file.getAbsolutePath() + ".tagtmp");
        if (oldFile.exists() && !oldFile.delete()) {
            Log.e("ID3Tagger", "Failed to remove stale temp file");
            return false;
        }
        if (!file.renameTo(oldFile)) {
            Log.e("ID3Tagger", "Failed to rename file");
            return false;
        }

        boolean tagged = false;
        try {
            var mp3File = new Mp3File(oldFile);
            var id3v2Tag = new ID3v23Tag();

            if (track.L == null || track.I == null) {
                id3v2Tag.setArtist(track.C);
            } else {
                var artists = track.L.stream().map(Artist::w1).collect(Collectors.joining(Preferences.metadataSeparator()));
                id3v2Tag.setArtist(artists);
                id3v2Tag.setAlbum(track.I.getTitle());
            }

            id3v2Tag.setTitle(Mp3Downloader.getTitle(track));
            mp3File.setId3v2Tag(id3v2Tag);
            mp3File.save(file.getAbsolutePath());
            tagged = file.isFile() && file.length() > 0;
        } catch (Exception error) {
            Log.e("ID3Tagger", "Failed to tag file", error);
        }

        if (!tagged) {
            if (file.exists() && !file.delete()) {
                Log.e("ID3Tagger", "Failed to remove partial tagged file");
            }
            if (!oldFile.renameTo(file)) {
                Log.e("ID3Tagger", "Failed to restore untagged file");
            }
            return false;
        }
        if (!oldFile.delete()) {
            Log.e("ID3Tagger", "Failed to delete temp file");
        }
        return true;
    }
}
