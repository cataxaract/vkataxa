package ru.vtosters.lite.music.spotify;

public final class SpotifyTrack {
    public final String id;
    public final String title;
    public final String artist;
    public final int durationMs;
    public final boolean local;
    public final String type;
    /** CSV rows use meta item keys even when a stable Spotify/ISRC id is available. */
    public final boolean csv;

    public SpotifyTrack(String id, String title, String artist, int durationMs, boolean local, String type) {
        this(id, title, artist, durationMs, local, type, false);
    }

    public SpotifyTrack(String id, String title, String artist, int durationMs, boolean local, String type,
                        boolean csv) {
        this.id = id;
        this.title = title;
        this.artist = artist;
        this.durationMs = durationMs;
        this.local = local;
        this.type = type;
        this.csv = csv;
    }

    public int durationSeconds() {
        return durationMs / 1000;
    }

    public boolean usable() {
        if ("local".equals(type)) {
            return id != null && !id.isEmpty()
                    && title != null && !title.isEmpty();
        }
        if (csv) {
            return id != null && !id.isEmpty()
                    && title != null && !title.isEmpty()
                    && artist != null && !artist.isEmpty();
        }
        return !local && "track".equals(type) && id != null && !id.isEmpty()
                && title != null && !title.isEmpty()
                && artist != null && !artist.isEmpty();
    }
}
