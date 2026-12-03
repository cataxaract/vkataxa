package ru.vtosters.lite.music.spotify;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import ru.vtosters.lite.music.wave.TrackMatcher;

/**
 * IMP-4: streaming Exportify/GDPR CSV parser.
 *
 * <p>Stable source ids: Spotify track id from Track URI (or a Spotify/track id column), then
 * ISRC, then meta:sha1(artist|title|duration). The item key used by ImportProgressDb remains
 * meta-based for CSV rows (see SpotifyTrack.csv), so old paused jobs still match; the stable id
 * is used by SpotifySyncStore so row insertion/reorder no longer breaks the CSV mapping.</p>
 *
 * <p>The reader supports BOM, quoted fields, escaped quotes and multiline fields, does not load
 * the whole file into a String, and returns a partial result with warnings instead of discarding
 * everything on truncation. A partial CSV must not trigger mirror deletions.</p>
 */
public final class CsvPlaylistParser {
    private static final int MAX_BYTES = 32 * 1024 * 1024;
    private static final int MAX_TRACKS = 20_000;
    private static final int MAX_WARNINGS = 12;
    private static final int HEADER_SCAN_ROWS = 8;

    private CsvPlaylistParser() {
    }

    public static final class Result {
        public final String name;
        public final List<SpotifyTrack> tracks;
        public final CsvSnapshot snapshot;

        Result(String name, List<SpotifyTrack> tracks, CsvSnapshot snapshot) {
            this.name = name;
            this.tracks = tracks;
            this.snapshot = snapshot;
        }
    }

    public static Result parse(String fileName, InputStream input) throws Exception {
        String name = playlistName(fileName);
        CountingInputStream counter = new CountingInputStream(input);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        DigestInputStream digestInput = new DigestInputStream(counter, digest);
        PushbackReader reader = new PushbackReader(
                new InputStreamReader(digestInput, StandardCharsets.UTF_8), 2);

        int first = reader.read();
        if (first != -1 && first != '\uFEFF') {
            reader.unread(first);
        }

        Builder builder = new Builder();
        RecordReader records = new RecordReader(reader, counter, builder);
        List<List<String>> buffered = new ArrayList<>();
        List<String> record;
        while (buffered.size() < HEADER_SCAN_ROWS) {
            record = records.next();
            if (record == null) {
                break;
            }
            buffered.add(record);
        }
        if (buffered.isEmpty()) {
            throw new IllegalArgumentException("CSV пустой");
        }

        Header header = null;
        for (int i = 0; i < buffered.size(); i++) {
            Header candidate = Header.from(buffered.get(i));
            if (candidate != null && candidate.valid()) {
                candidate.row = i;
                header = candidate;
                break;
            }
        }
        if (header == null) {
            header = Header.positional();
        }

        List<SpotifyTrack> tracks = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        List<String> order = new ArrayList<>();

        int start = header.row < 0 ? 0 : header.row + 1;
        for (int i = start; i < buffered.size(); i++) {
            process(buffered.get(i), header, tracks, seenIds, order, builder);
        }
        while (!builder.limitReached && (record = records.next()) != null) {
            process(record, header, tracks, seenIds, order, builder);
        }

        if (tracks.isEmpty()) {
            throw new IllegalArgumentException("В CSV не найдено треков");
        }

        String hash = hex(digest.digest());
        boolean partial = builder.partial || builder.invalid > 0;
        CsvSnapshot snapshot = new CsvSnapshot(
                name, hash, builder.rowCount, order, builder.warnings, partial,
                builder.duplicates, builder.episodes, builder.localFiles, builder.invalid);
        return new Result(name, tracks, snapshot);
    }

    private static void process(List<String> row, Header header, List<SpotifyTrack> tracks,
                                Set<String> seenIds, List<String> order, Builder builder) {
        if (builder.limitReached) {
            return;
        }
        builder.rowCount++;
        int maxIndex = Math.max(header.titleIndex, header.artistIndex);
        if (row.size() <= maxIndex) {
            builder.invalid++;
            builder.warn("строка " + builder.rowCount + ": мало колонок");
            return;
        }

        String uri = field(row, header.uriIndex);
        String lowerUri = uri.toLowerCase(Locale.ROOT);
        if (lowerUri.startsWith("spotify:episode:")) {
            builder.episodes++;
            builder.warn("строка " + builder.rowCount + ": эпизод пропущен");
            return;
        }
        if (lowerUri.startsWith("spotify:local:") || lowerUri.startsWith("file:")) {
            builder.localFiles++;
            builder.warn("строка " + builder.rowCount + ": локальный трек пропущен");
            return;
        }

        String title = clean(row.get(header.titleIndex));
        String artist = clean(row.get(header.artistIndex));
        if (title.isEmpty() || artist.isEmpty()) {
            builder.invalid++;
            builder.warn("строка " + builder.rowCount + ": нет названия/исполнителя");
            return;
        }

        int durationMs = header.durationIndex >= 0
                ? parseDuration(field(row, header.durationIndex)) : 0;
        String sourceId = stableId(
                uri,
                field(row, header.spotifyIdIndex),
                field(row, header.isrcIndex),
                artist,
                title,
                durationMs
        );
        if (sourceId.isEmpty()) {
            builder.invalid++;
            builder.warn("строка " + builder.rowCount + ": нет стабильного id");
            return;
        }
        if (!seenIds.add(sourceId)) {
            builder.duplicates++;
            builder.warn("строка " + builder.rowCount + ": дубль " + shortId(sourceId));
            return;
        }

        order.add(sourceId);
        tracks.add(new SpotifyTrack(sourceId, title, artist, durationMs, false, "track", true));
        if (tracks.size() >= MAX_TRACKS) {
            builder.partial = true;
            builder.limitReached = true;
            builder.warn("достигнут лимит " + MAX_TRACKS + " треков");
        }
    }

    private static String stableId(String uri, String spotifyId, String isrc,
                                   String artist, String title, int durationMs) {
        String value = clean(uri);
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("spotify:track:")) {
            return stripQuery(value.substring("spotify:track:".length()));
        }
        int openSpotify = lower.indexOf("open.spotify.com/track/");
        if (openSpotify >= 0) {
            String id = value.substring(openSpotify + "open.spotify.com/track/".length());
            int slash = id.indexOf('/');
            if (slash >= 0) {
                id = id.substring(0, slash);
            }
            return stripQuery(id);
        }
        if (!value.isEmpty() && !value.contains(":")) {
            return stripQuery(value);
        }

        String id = clean(spotifyId);
        if (id.toLowerCase(Locale.ROOT).startsWith("spotify:track:")) {
            id = id.substring("spotify:track:".length());
        }
        if (!id.isEmpty() && !id.contains(":")) {
            return stripQuery(id);
        }

        String code = clean(isrc).toUpperCase(Locale.ROOT);
        if (!code.isEmpty()) {
            return "isrc:" + code;
        }

        return "meta:" + sha1(TrackMatcher.normalize(artist) + "|"
                + TrackMatcher.normalize(title) + "|" + (durationMs / 1000));
    }

    private static String stripQuery(String value) {
        int query = value.indexOf('?');
        return (query >= 0 ? value.substring(0, query) : value).trim();
    }

    private static String shortId(String id) {
        return id.length() <= 18 ? id : id.substring(0, 18) + "…";
    }

    private static String field(List<String> row, int index) {
        return index >= 0 && index < row.size() ? row.get(index) : "";
    }

    private static String playlistName(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return "Spotify CSV";
        }
        int dot = fileName.lastIndexOf('.');
        String name = dot > 0 ? fileName.substring(0, dot) : fileName;
        name = name.replace('_', ' ').trim();
        return name.isEmpty() ? "Spotify CSV" : name;
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    private static int parseDuration(String value) {
        if (value == null) {
            return 0;
        }
        String trimmed = value.trim();
        if (trimmed.contains(":")) {
            String[] parts = trimmed.split(":");
            try {
                long total = 0;
                for (String part : parts) {
                    total = total * 60 + Long.parseLong(part.trim());
                }
                return (int) Math.min(total * 1000, Integer.MAX_VALUE);
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isDigit(c)) {
                digits.append(c);
            } else if (digits.length() > 0) {
                break;
            }
        }
        if (digits.length() == 0) {
            return 0;
        }
        try {
            long parsed = Long.parseLong(digits.toString());
            if (parsed < 10_000) {
                parsed *= 1000;
            }
            return (int) Math.min(parsed, Integer.MAX_VALUE);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String sha1(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return hex(bytes);
        } catch (Throwable ignored) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private static String hex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            builder.append(digits[(b >> 4) & 0x0f]).append(digits[b & 0x0f]);
        }
        return builder.toString();
    }

    private static final class Header {
        int row = -1;
        int titleIndex = 0;
        int artistIndex = 1;
        int durationIndex = -1;
        int uriIndex = -1;
        int spotifyIdIndex = -1;
        int isrcIndex = -1;

        static Header from(List<String> row) {
            Header header = new Header();
            int title = -1;
            int artist = -1;
            for (int c = 0; c < row.size(); c++) {
                String value = clean(row.get(c)).toLowerCase(Locale.ROOT);
                boolean uri = value.contains("uri") && !value.contains("artist");
                if (uri) {
                    if (header.uriIndex < 0) header.uriIndex = c;
                } else if (header.spotifyIdIndex < 0
                        && (value.equals("spotify id") || value.equals("track id")
                        || value.equals("id"))) {
                    header.spotifyIdIndex = c;
                } else if (header.isrcIndex < 0 && value.equals("isrc")) {
                    header.isrcIndex = c;
                } else if (title < 0 && (value.equals("track name") || value.equals("title")
                        || value.equals("name"))) {
                    title = c;
                } else if (artist < 0 && (value.contains("artist name")
                        || value.equals("artist") || value.equals("artists"))) {
                    artist = c;
                } else if (header.durationIndex < 0 && value.contains("duration")) {
                    header.durationIndex = c;
                }
            }
            if (title < 0) {
                return null;
            }
            if (artist < 0) {
                for (int c = 0; c < row.size(); c++) {
                    String value = clean(row.get(c)).toLowerCase(Locale.ROOT);
                    if (!value.contains("uri") && value.contains("artist")) {
                        artist = c;
                        break;
                    }
                }
            }
            if (artist < 0) {
                return null;
            }
            header.titleIndex = title;
            header.artistIndex = artist;
            return header;
        }

        static Header positional() {
            return new Header();
        }

        boolean valid() {
            return titleIndex >= 0 && artistIndex >= 0;
        }
    }

    private static final class Builder {
        final List<String> warnings = new ArrayList<>();
        int rowCount;
        int duplicates;
        int episodes;
        int localFiles;
        int invalid;
        boolean partial;
        boolean limitReached;

        void warn(String warning) {
            if (warnings.size() < MAX_WARNINGS) {
                warnings.add(warning);
            } else if (warnings.size() == MAX_WARNINGS) {
                warnings.add("…");
            }
        }
    }

    private static final class RecordReader {
        private final PushbackReader reader;
        private final CountingInputStream counter;
        private final Builder builder;

        RecordReader(PushbackReader reader, CountingInputStream counter, Builder builder) {
            this.reader = reader;
            this.counter = counter;
            this.builder = builder;
        }

        List<String> next() throws IOException {
            List<String> fields = new ArrayList<>();
            StringBuilder field = new StringBuilder();
            boolean quoted = false;
            boolean any = false;

            while (true) {
                if (counter.count() > MAX_BYTES) {
                    builder.partial = true;
                    builder.limitReached = true;
                    builder.warn("файл больше " + (MAX_BYTES / (1024 * 1024)) + " МБ — читаем начало");
                    if (any || field.length() > 0 || !fields.isEmpty()) {
                        fields.add(field.toString());
                        return fields;
                    }
                    return null;
                }

                int value = reader.read();
                if (value == -1) {
                    if (quoted) {
                        builder.partial = true;
                        builder.warn("незакрытая кавычка в конце файла");
                    }
                    if (any || field.length() > 0 || !fields.isEmpty()) {
                        fields.add(field.toString());
                        return fields;
                    }
                    return null;
                }

                char c = (char) value;
                any = true;
                if (quoted) {
                    if (c == '"') {
                        int next = reader.read();
                        if (next == '"') {
                            field.append('"');
                        } else {
                            quoted = false;
                            if (next != -1) {
                                reader.unread(next);
                            }
                        }
                    } else {
                        field.append(c);
                    }
                } else if (c == '"') {
                    quoted = true;
                } else if (c == ',') {
                    fields.add(field.toString());
                    field.setLength(0);
                } else if (c == '\n' || c == '\r') {
                    if (c == '\r') {
                        int next = reader.read();
                        if (next != '\n' && next != -1) {
                            reader.unread(next);
                        }
                    }
                    fields.add(field.toString());
                    if (isBlank(fields)) {
                        fields.clear();
                        field.setLength(0);
                        any = false;
                        continue;
                    }
                    return fields;
                } else if (c != '\uFEFF') {
                    field.append(c);
                }
            }
        }

        private static boolean isBlank(List<String> fields) {
            return fields.size() == 1 && fields.get(0).trim().isEmpty();
        }
    }

    private static final class CountingInputStream extends FilterInputStream {
        private long count;

        CountingInputStream(InputStream input) {
            super(input);
        }

        long count() {
            return count;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value != -1) {
                count++;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                count += read;
            }
            return read;
        }
    }
}
