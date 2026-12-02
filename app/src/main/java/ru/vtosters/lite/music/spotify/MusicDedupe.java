// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.spotify;

import com.vk.api.sdk.exceptions.VKApiExecutionException;
import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Playlist;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import ru.vtosters.lite.core.log.VtLog;
import ru.vtosters.lite.core.net.RateLimiter;
import ru.vtosters.lite.utils.music.MusicTrackUtils;

/**
 * MU-14: read-only duplicate report for "Моя музыка" and selected VK playlists.
 * Exact duplicates are grouped by VK track id ({@link MusicTrack#y1()}); near duplicates are
 * grouped by normalized artist/title/duration. No add/delete/search calls are made here.
 */
public final class MusicDedupe {
    private static final int MAX_EXAMPLES = 5;
    private static final String TAG = "VKataxaMusic";

    public enum Kind {
        MY_MUSIC,
        PLAYLIST
    }

    public enum Status {
        OK,
        ERROR,
        CAPTCHA,
        FLOOD,
        ACCOUNT_CHANGED,
        NOT_SCANNED
    }

    private MusicDedupe() {
    }

    /**
     * Returns selectable areas without reading their tracks. Only playlist metadata is loaded.
     */
    public static List<LibrarySection> librarySections() throws Exception {
        int account = VkPlaylistApi.currentUserId();
        List<LibrarySection> result = new ArrayList<>();
        result.add(LibrarySection.myMusic(account));

        List<Playlist> playlists = VkPlaylistApi.getUserPlaylists(account);
        if (playlists != null) {
            Set<String> seen = new LinkedHashSet<>();
            for (Playlist playlist : playlists) {
                if (playlist == null) {
                    continue;
                }
                int[] ids = parsePlaylistId(playlist.v1());
                if (ids == null) {
                    continue;
                }
                String key = ids[0] + "_" + ids[1];
                if (!seen.add(key)) {
                    continue;
                }
                String name = playlist.g == null || playlist.g.isEmpty()
                        ? "Плейлист" : playlist.g;
                result.add(LibrarySection.playlist(account, name, ids[0], ids[1]));
            }
        }
        return result;
    }

    /**
     * Legacy scan of all areas. Keeps the old contract: the first read error is thrown.
     */
    public static Report scan() throws Exception {
        int account = VkPlaylistApi.currentUserId();
        List<LibrarySection> selected = librarySections();
        List<Section> sections = new ArrayList<>();
        for (LibrarySection ref : selected) {
            sections.add(readSection(ref, account));
        }
        return new Report(sections, account, true, null);
    }

    /**
     * Read-only scan of explicitly selected areas. Only the selected areas are read.
     * Per-area failures are reported; account change and VK 9/14 stop the scan without retries.
     */
    public static Report scanSelection(List<LibrarySection> selected, int account) {
        Map<String, LibrarySection> unique = new LinkedHashMap<>();
        if (selected != null) {
            for (LibrarySection ref : selected) {
                if (ref != null && !unique.containsKey(ref.key())) {
                    unique.put(ref.key(), ref);
                }
            }
        }
        List<LibrarySection> refs = new ArrayList<>(unique.values());
        List<Section> sections = new ArrayList<>();
        if (refs.isEmpty()) {
            return new Report(sections, account, true, null);
        }
        if (account <= 0) {
            for (LibrarySection ref : refs) {
                sections.add(failed(ref, Status.ERROR, "Аккаунт не определён"));
            }
            return new Report(sections, account, false, "Аккаунт не определён");
        }
        if (VkPlaylistApi.currentUserId() != account) {
            for (LibrarySection ref : refs) {
                sections.add(failed(ref, Status.ACCOUNT_CHANGED, "Аккаунт сменился"));
            }
            return new Report(sections, account, false, "Аккаунт сменился");
        }

        String stopReason = null;
        for (int i = 0; i < refs.size(); i++) {
            LibrarySection ref = refs.get(i);
            if (ref.account != account) {
                stopReason = "Аккаунт сменился";
                sections.add(failed(ref, Status.ACCOUNT_CHANGED, stopReason));
                addNotScanned(refs, i + 1, sections);
                break;
            }
            try {
                sections.add(readSection(ref, account));
            } catch (VkPlaylistApi.AccountChangedException error) {
                stopReason = "Аккаунт сменился во время чтения";
                sections.add(failed(ref, Status.ACCOUNT_CHANGED, stopReason));
                addNotScanned(refs, i + 1, sections);
                break;
            } catch (VKApiExecutionException error) {
                int code = error.d();
                if (RateLimiter.isCaptcha(code)) {
                    stopReason = "VK captcha (error 14): проверка остановлена";
                    sections.add(failed(ref, Status.CAPTCHA, stopReason));
                    addNotScanned(refs, i + 1, sections);
                    break;
                }
                if (RateLimiter.isFloodControl(code)) {
                    stopReason = "VK flood control (error 9): проверка остановлена";
                    sections.add(failed(ref, Status.FLOOD, stopReason));
                    addNotScanned(refs, i + 1, sections);
                    break;
                }
                sections.add(failed(ref, Status.ERROR, "VK API error " + code));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                stopReason = "Проверка прервана";
                sections.add(failed(ref, Status.ERROR, stopReason));
                addNotScanned(refs, i + 1, sections);
                break;
            } catch (Exception error) {
                if (error instanceof RateLimiter.CaptchaRequiredException) {
                    stopReason = "VK captcha (error 14): проверка остановлена";
                    sections.add(failed(ref, Status.CAPTCHA, stopReason));
                    addNotScanned(refs, i + 1, sections);
                    break;
                }
                VtLog.w(TAG, "dedupe section failed: " + ref.kind + " " + ref.ownerId + "_" + ref.playlistId, error);
                String message = error.getMessage() == null
                        ? error.getClass().getSimpleName() : error.getMessage();
                sections.add(failed(ref, Status.ERROR, message));
            }
        }

        boolean complete = stopReason == null && sections.size() == refs.size();
        if (complete) {
            for (Section section : sections) {
                if (section.status != Status.OK) {
                    complete = false;
                    break;
                }
            }
        }
        if (!complete && stopReason == null) {
            stopReason = "Часть областей не проверена";
        }
        return new Report(sections, account, complete, stopReason);
    }

    private static Section readSection(LibrarySection ref, int account) throws Exception {
        List<MusicTrack> tracks = ref.myMusic
                ? VkPlaylistApi.getMyMusic(account)
                : VkPlaylistApi.getPlaylistTracks(account, ref.ownerId, ref.playlistId);
        if (VkPlaylistApi.currentUserId() != account) {
            throw new VkPlaylistApi.AccountChangedException();
        }
        return analyze(ref.name, account, ref.ownerId, ref.playlistId, ref.myMusic, tracks,
                Status.OK, null);
    }

    private static Section failed(LibrarySection ref, Status status, String error) {
        return new Section(ref.name, ref.account, ref.ownerId, ref.playlistId, ref.myMusic, 0,
                new ArrayList<>(), new ArrayList<>(), status, error);
    }

    private static void addNotScanned(List<LibrarySection> refs, int from, List<Section> sections) {
        for (int i = from; i < refs.size(); i++) {
            sections.add(failed(refs.get(i), Status.NOT_SCANNED, "Область не проверена"));
        }
    }

    private static Section analyze(String name, int account, int ownerId, int playlistId,
                                   boolean myMusic, List<MusicTrack> tracks,
                                   Status status, String error) {
        if (tracks == null) {
            tracks = new ArrayList<>();
        }

        Map<String, List<MusicTrack>> byUid = new LinkedHashMap<>();
        Map<String, List<MusicTrack>> byMeta = new LinkedHashMap<>();
        for (MusicTrack track : tracks) {
            if (track == null) {
                continue;
            }
            String uid = track.y1();
            if (uid != null && !uid.isEmpty()) {
                byUid.computeIfAbsent(uid, ignored -> new ArrayList<>()).add(track);
            }
            String artistKey = normalize(MusicTrackUtils.getArtists(track));
            String titleKey = normalize(track.f);
            if (!artistKey.isEmpty() || !titleKey.isEmpty()) {
                String meta = artistKey + "|" + titleKey + "|" + track.h;
                byMeta.computeIfAbsent(meta, ignored -> new ArrayList<>()).add(track);
            }
        }

        List<Group> exact = new ArrayList<>();
        for (List<MusicTrack> group : byUid.values()) {
            if (group.size() > 1) {
                exact.add(new Group(group));
            }
        }

        List<Group> similar = new ArrayList<>();
        for (List<MusicTrack> group : byMeta.values()) {
            if (group.size() < 2) {
                continue;
            }
            Set<String> uids = new LinkedHashSet<>();
            for (MusicTrack track : group) {
                uids.add(track.y1());
            }
            if (uids.size() > 1) {
                similar.add(new Group(group));
            }
        }

        return new Section(name, account, ownerId, playlistId, myMusic, tracks.size(),
                exact, similar, status, error);
    }

    public static String display(MusicTrack track) {
        String title = track.f == null ? "" : track.f;
        String artists = MusicTrackUtils.getArtists(track);
        if (artists == null || artists.isEmpty()) {
            return title;
        }
        return artists + " — " + title;
    }

    private static String normalize(String value) {
        if (value == null) {
            return "";
        }
        String lower = value.toLowerCase(Locale.ROOT);
        StringBuilder result = new StringBuilder(lower.length());
        boolean space = false;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                result.append(c);
                space = false;
            } else if (!space && result.length() > 0) {
                result.append(' ');
                space = true;
            }
        }
        return result.toString().trim();
    }

    private static int[] parsePlaylistId(String value) {
        if (value == null) {
            return null;
        }
        int separator = value.indexOf('_');
        if (separator <= 0 || separator == value.length() - 1) {
            return null;
        }
        try {
            return new int[]{
                    Integer.parseInt(value.substring(0, separator)),
                    Integer.parseInt(value.substring(separator + 1))
            };
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static final class LibrarySection {
        public final Kind kind;
        public final int account;
        public final String name;
        public final int ownerId;
        public final int playlistId;
        public final boolean myMusic;
        private final String key;

        private LibrarySection(Kind kind, int account, String name, int ownerId, int playlistId) {
            this.kind = kind;
            this.account = account;
            this.name = name;
            this.ownerId = ownerId;
            this.playlistId = playlistId;
            this.myMusic = kind == Kind.MY_MUSIC;
            this.key = kind + ":" + account + ":" + ownerId + ":" + playlistId;
        }

        static LibrarySection myMusic(int account) {
            return new LibrarySection(Kind.MY_MUSIC, account, "Моя музыка", account, 0);
        }

        static LibrarySection playlist(int account, String name, int ownerId, int playlistId) {
            return new LibrarySection(Kind.PLAYLIST, account, name, ownerId, playlistId);
        }

        public boolean isMyMusic() {
            return kind == Kind.MY_MUSIC;
        }

        public String key() {
            return key;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof LibrarySection
                    && key.equals(((LibrarySection) other).key);
        }

        @Override
        public int hashCode() {
            return key.hashCode();
        }

        @Override
        public String toString() {
            return name;
        }
    }

    public static final class Group {
        public final List<MusicTrack> tracks;

        Group(List<MusicTrack> tracks) {
            this.tracks = tracks;
        }
    }

    public static final class Section {
        public final String name;
        /** BUG-53: account that was active when this section was scanned. */
        public final int account;
        public final int ownerId;
        public final int playlistId;
        public final boolean myMusic;
        public final int total;
        public final List<Group> exact;
        public final List<Group> similar;
        public final Status status;
        public final String error;

        Section(String name, int account, int ownerId, int playlistId, boolean myMusic, int total,
                List<Group> exact, List<Group> similar, Status status, String error) {
            this.name = name;
            this.account = account;
            this.ownerId = ownerId;
            this.playlistId = playlistId;
            this.myMusic = myMusic;
            this.total = total;
            this.exact = exact;
            this.similar = similar;
            this.status = status;
            this.error = error;
        }

        public boolean isComplete() {
            return status == Status.OK;
        }

        public String statusText() {
            switch (status) {
                case OK:
                    return "проверено";
                case CAPTCHA:
                    return "остановлено: captcha";
                case FLOOD:
                    return "остановлено: flood control";
                case ACCOUNT_CHANGED:
                    return "аккаунт сменился";
                case NOT_SCANNED:
                    return "не проверено";
                default:
                    return "ошибка";
            }
        }

        public int exactGroups() {
            return exact.size();
        }

        public int extra() {
            int result = 0;
            for (Group group : exact) {
                result += group.tracks.size() - 1;
            }
            return result;
        }

        public int similarGroups() {
            return similar.size();
        }
    }

    public static final class Report {
        public final List<Section> sections;
        public final int account;
        public final boolean complete;
        public final String stopReason;

        Report(List<Section> sections, int account, boolean complete, String stopReason) {
            this.sections = sections;
            this.account = account;
            this.complete = complete;
            this.stopReason = stopReason;
        }

        public boolean partial() {
            return !complete;
        }

        public String toText() {
            StringBuilder result = new StringBuilder();
            int totalTracks = 0;
            int totalExact = 0;
            int totalExtra = 0;
            int totalSimilar = 0;

            for (Section section : sections) {
                if (!section.isComplete()) {
                    continue;
                }
                totalTracks += section.total;
                totalExact += section.exactGroups();
                totalExtra += section.extra();
                totalSimilar += section.similarGroups();

                result.append(section.name).append(": ")
                        .append(section.total).append(" треков · точных дублей ")
                        .append(section.exactGroups()).append(" (лишних ")
                        .append(section.extra()).append(") · похожих групп ")
                        .append(section.similarGroups()).append('\n');
                appendExamples(result, "точный", section.exact);
                appendExamples(result, "похоже", section.similar);
                result.append('\n');
            }

            for (Section section : sections) {
                if (section.isComplete()) {
                    continue;
                }
                result.append(section.name).append(": ").append(section.statusText());
                if (section.error != null && !section.error.isEmpty()) {
                    result.append(" (").append(section.error).append(')');
                }
                result.append('\n');
            }

            result.append("Итого: ").append(totalTracks).append(" треков · точных групп ")
                    .append(totalExact).append(" · лишних ").append(totalExtra)
                    .append(" · похожих групп ").append(totalSimilar).append('\n');
            if (complete) {
                result.append("Отметь треки для удаления; по умолчанию ничего не выбрано.");
            } else {
                result.append("Проверка неполная: ")
                        .append(stopReason == null ? "часть областей не проверена" : stopReason)
                        .append('.');
            }
            return result.toString();
        }

        private static void appendExamples(StringBuilder result, String prefix, List<Group> groups) {
            for (int i = 0; i < groups.size() && i < MAX_EXAMPLES; i++) {
                Group group = groups.get(i);
                result.append("  ").append(prefix).append(": ")
                        .append(display(group.tracks.get(0)))
                        .append(" ×").append(group.tracks.size()).append('\n');
            }
        }
    }
}
