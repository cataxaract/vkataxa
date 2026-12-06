package ru.vtosters.lite.music.spotify;

import android.content.Context;
import android.util.Log;

import com.vk.api.sdk.exceptions.VKApiExecutionException;
import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Playlist;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import ru.vtosters.lite.core.log.VtLog;
import ru.vtosters.lite.core.net.CaptchaChallenge;
import ru.vtosters.lite.core.net.RateLimiter;
import ru.vtosters.lite.music.wave.TrackMatcher;
import ru.vtosters.lite.utils.CaptchaImageLoader;
import ru.vtosters.lite.utils.music.MusicTrackUtils;

public final class SpotifyImportService {
    private static final String TAG = "VKataxaImport";
    private static final AtomicLong OPERATION_SEQ = new AtomicLong();
    private static final ConcurrentHashMap<String, Long> ACTIVE_OPERATIONS =
            new ConcurrentHashMap<>();
    private static final int SEARCH_COUNT = 10;
    private static final int MATCH_BATCH = 10;
    private static final long MISS_RETRY_TTL_MS = 7L * 24 * 60 * 60 * 1000;

    private SpotifyImportService() {
    }

    public interface Progress {
        void onProgress(int done, int total, String status);
    }

    public interface Callback {
        void onDone(Result result);

        void onError(Throwable error);
    }

    public static final class Result {
        public int matched;
        public int approximate;
        public int notFound;
        public int added;
        public int removed;
        public int skipped;
        public int failed;
        public boolean created;
        public boolean localImport;
        public String playlistName;
        public int ownerId;
        public int playlistId;
        public final List<String> notFoundTracks = new ArrayList<>();

        public String summary() {
            if (localImport) {
                StringBuilder builder = new StringBuilder("Добавлено в «Мою музыку»: ").append(added);
                if (skipped > 0) {
                    builder.append(", уже было: ").append(skipped);
                }
                if (notFound > 0) {
                    builder.append(", не найдено: ").append(notFound);
                }
                if (failed > 0) {
                    builder.append(", ошибок: ").append(failed);
                }
                return builder.toString();
            }

            if (created) {
                return "Импортировано: " + matched + " треков"
                        + (approximate > 0 ? ", приблизительно " + approximate : "")
                        + (notFound > 0 ? ", не найдено " + notFound : "");
            }

            StringBuilder builder = new StringBuilder("Синхронизировано");
            if (added > 0 || removed > 0) {
                builder.append(": +").append(added);
                if (removed > 0) {
                    builder.append(" / -").append(removed);
                }
            } else {
                builder.append(": изменений нет");
            }
            if (skipped > 0) {
                builder.append(", уже было ").append(skipped);
            }
            if (notFound > 0) {
                builder.append(", не найдено ").append(notFound);
            }
            return builder.toString();
        }
    }

    public static void importPlaylist(Context context, SpotifyPlaylist playlist, Progress progress, Callback callback) {
        try {
            List<SpotifyTrack> tracks = SpotifyApi.getPlaylistTracks(context, playlist.id);
            importTracks(context, playlist.id, playlist.name, tracks, null, progress, callback);
        } catch (Throwable error) {
            callback.onError(error);
        }
    }

    private static long beginOperation(int account, String key) {
        long operation = OPERATION_SEQ.incrementAndGet();
        ACTIVE_OPERATIONS.put(account + "|" + key, operation);
        return operation;
    }

    private static void endOperation(int account, String key, long operation) {
        boolean ended = operation == 0
                || ACTIVE_OPERATIONS.remove(account + "|" + key, operation);
        if (ended) {
            // BUG-16: a manual captcha answer is valid for exactly one request of one run.
            VkPlaylistApi.clearPendingCaptcha();
        }
    }

    private static boolean isOperationCurrent(int account, String key, long operation) {
        Long active = ACTIVE_OPERATIONS.get(account + "|" + key);
        return active != null && active == operation;
    }

    public static void syncPlaylist(Context context, SpotifyPlaylist playlist, Progress progress, Callback callback) {
        SpotifySyncStore.Entry existing = SpotifySyncStore.get(context, playlist.id);
        if (existing == null || !existing.valid()) {
            importPlaylist(context, playlist, progress, callback);
            return;
        }

        try {
            List<SpotifyTrack> tracks = SpotifyApi.getPlaylistTracks(context, playlist.id);
            syncTracks(context, playlist.id, playlist.name, tracks, null, progress, callback);
        } catch (Throwable error) {
            callback.onError(error);
        }
    }

    public static void importTracks(
            Context context,
            String key,
            String playlistName,
            List<SpotifyTrack> spotifyTracks,
            String source,
            Progress progress,
            Callback callback
    ) {
        importTracks(context, key, playlistName, spotifyTracks, source, 0, 0, false, null,
                progress, callback);
    }

    /** CSV/Spotify import into an explicit playlist; existing tracks are skipped. */
    public static void importTracks(
            Context context,
            String key,
            String playlistName,
            List<SpotifyTrack> spotifyTracks,
            String source,
            int requestedOwner,
            int requestedPlaylist,
            boolean targetCreated,
            String csvHash,
            Progress progress,
            Callback callback
    ) {
        int account = VkPlaylistApi.currentUserId();
        long operation = 0;
        CaptchaImageLoader.setAutoCancelPlaceholder(true);
        try {
            Result result = new Result();
            result.playlistName = playlistName;

            if (account == 0) {
                throw new IllegalStateException("VK is not authorized");
            }
            operation = beginOperation(account, key);
            final long op = operation;

            ImportProgressDb progressDb = ImportProgressDb.get(context);
            ImportProgressDb.Job saved = progressDb.get(account, key);
            if (saved != null && saved.status != null
                    && (saved.status.contains("captcha") || saved.status.contains("flood"))) {
                progress.onProgress(0, spotifyTracks.size(), "Продолжаем прерванный импорт...");
            }
            progressDb.setStatus(account, key, "matching");

            final int targetOwner;
            final int targetPlaylist;
            if (requestedPlaylist != 0) {
                // The user picked a target: add only missing tracks, never duplicate the playlist.
                targetOwner = requestedOwner != 0 ? requestedOwner : account;
                targetPlaylist = requestedPlaylist;
                if (saved != null && (saved.ownerId != targetOwner
                        || saved.playlistId != targetPlaylist)) {
                    // A paused job for another playlist must not make this target skip old adds.
                    progressDb.clear(account, key);
                }
                result.created = targetCreated;
                progressDb.saveTarget(account, key, targetOwner, targetPlaylist, "matching", source);
            } else if (saved != null && saved.playlistId != 0) {
                targetOwner = saved.ownerId;
                targetPlaylist = saved.playlistId;
                result.created = false;
                progressDb.saveTarget(account, key, targetOwner, targetPlaylist, "matching", source);
            } else {
                Playlist created = VkPlaylistApi.createPlaylist(
                        account,
                        playlistName,
                        "Импортировано из Spotify",
                        new ArrayList<>()
                );
                targetOwner = account;
                targetPlaylist = created.a;
                progressDb.saveTarget(account, key, targetOwner, targetPlaylist, "matching", source);
                result.created = true;
            }
            progressDb.setLabel(account, key, playlistName);
            boolean managedTarget = result.created;

            Set<String> alreadyAdded = progressDb.added(account, key);
            List<MusicTrack> targetTracks = readTargetTracks(targetOwner, targetPlaylist);
            Set<String> targetUids = targetUids(targetTracks);
            progressDb.touch(account, key);

            // MU-20: when this CSV was already imported into the same playlist, the saved stable
            // source ids let us skip audio.search for tracks that are still present in the target.
            SpotifySyncStore.Entry previous = SpotifySyncStore.get(context, key);
            boolean sameTarget = previous != null
                    && previous.vkOwnerId == targetOwner
                    && previous.vkPlaylistId == targetPlaylist;
            // A repeat run into an app-created playlist is a sync, not a new import.
            result.created = managedTarget && !sameTarget;
            Set<String> knownSourceIds = new HashSet<>();
            if (sameTarget) {
                for (SpotifyTrack track : spotifyTracks) {
                    if (track == null || track.id == null || track.id.isEmpty()) {
                        continue;
                    }
                    String uid = previous.tracks.get(track.id);
                    if (uid != null && targetUids.contains(uid)) {
                        knownSourceIds.add(track.id);
                    }
                }
            }
            // A VK playlist may expose the same audio under a different owner/audio_id after it was
            // added. Title/artist/duration matching prevents duplicate search/add even when the
            // stored uid mapping is stale.
            Map<String, String> knownByTitle = new HashMap<>();
            if (!targetTracks.isEmpty() && spotifyTracks != null) {
                Map<String, List<MusicTrack>> byTitle = new HashMap<>();
                for (MusicTrack track : targetTracks) {
                    if (track == null || track.f == null) {
                        continue;
                    }
                    String title = TrackMatcher.normalize(track.f);
                    if (!title.isEmpty()) {
                        byTitle.computeIfAbsent(title, ignored -> new ArrayList<>()).add(track);
                    }
                }
                for (SpotifyTrack track : spotifyTracks) {
                    if (track == null || track.id == null || track.id.isEmpty()
                            || knownSourceIds.contains(track.id)) {
                        continue;
                    }
                    List<MusicTrack> candidates =
                            byTitle.get(TrackMatcher.normalize(track.title));
                    if (candidates == null || candidates.isEmpty()) {
                        continue;
                    }
                    TrackMatcher.Result best = TrackMatcher.pickBest(
                            candidates, track.artist, track.title, track.durationSeconds());
                    if (TrackMatcher.acceptable(best)) {
                        knownSourceIds.add(track.id);
                        knownByTitle.put(track.id, best.track.y1());
                    }
                }
            }
            List<SpotifyTrack> toMatch = new ArrayList<>();
            for (SpotifyTrack track : spotifyTracks) {
                if (track == null || track.id == null || !knownSourceIds.contains(track.id)) {
                    toMatch.add(track);
                }
            }
            final int knownCount = knownSourceIds.size();
            final int csvTotal = spotifyTracks.size();
            Progress matchProgress = (done, total, status) -> {
                int overall = knownCount;
                if (total > 0) {
                    overall += (int) ((long) done * (csvTotal - knownCount) / total);
                }
                progress.onProgress(overall, csvTotal, status);
            };
            if (knownCount > 0) {
                progress.onProgress(knownCount, csvTotal, "Уже есть: " + knownCount);
            }

            List<MusicTrack> addedNow = new ArrayList<>();
            List<AddedPair> addedPairs = new ArrayList<>();
            List<Match> matches = matchTracks(toMatch, matchProgress, result, progressDb,
                    account, key, batch -> addMatchesImmediately(
                            account, targetOwner, targetPlaylist, progressDb, key, op,
                            batch, targetUids, alreadyAdded, addedNow, addedPairs));
            if (matches.isEmpty() && addedNow.isEmpty() && knownSourceIds.isEmpty()) {
                throw new IllegalStateException("Не найдено ни одного трека");
            }
            if (!isOperationCurrent(account, key, operation)) {
                return;
            }

            Map<String, String> actualUids =
                    resolveAddedUids(targetOwner, targetPlaylist, addedPairs);

            SpotifySyncStore.Entry entry = new SpotifySyncStore.Entry();
            entry.account = account;
            entry.spotifyId = key;
            entry.name = playlistName;
            entry.vkOwnerId = targetOwner;
            entry.vkPlaylistId = targetPlaylist;
            entry.lastSync = System.currentTimeMillis();
            entry.created = managedTarget;
            entry.csvHash = csvHash == null ? "" : csvHash;
            // MU-20: keep the stable source id -> VK uid mapping for a repeat CSV run into the
            // same playlist; a temporary search miss must not forget a successfully added track.
            if (sameTarget) {
                Set<String> sourceIds = new HashSet<>();
                for (SpotifyTrack track : spotifyTracks) {
                    if (track != null && track.id != null && !track.id.isEmpty()) {
                        sourceIds.add(track.id);
                    }
                }
                for (Map.Entry<String, String> old : previous.tracks.entrySet()) {
                    if (sourceIds.contains(old.getKey())) {
                        entry.tracks.put(old.getKey(), old.getValue());
                    }
                }
            }
            entry.tracks.putAll(knownByTitle);
            for (Match match : matches) {
                if (match.spotify == null || match.spotify.id == null || match.track == null) {
                    continue;
                }
                String actual = actualUids.get(match.spotify.id);
                if (actual != null) {
                    entry.tracks.put(match.spotify.id, actual);
                } else if (!entry.tracks.containsKey(match.spotify.id)) {
                    entry.tracks.put(match.spotify.id, match.track.y1());
                }
            }
            SpotifySyncStore.put(context, entry);
            progressDb.clear(account, key);

            result.ownerId = targetOwner;
            result.playlistId = targetPlaylist;
            result.added = addedNow.size();
            result.matched += knownCount;
            result.skipped = knownCount + matches.size() - addedNow.size();
            callback.onDone(result);
        } catch (Throwable error) {
            logImportError("import", error);
            if (operation == 0 || isOperationCurrent(account, key, operation)) {
                markImportStatus(context, account, key, error);
                callback.onError(error);
            }
        } finally {
            CaptchaImageLoader.setAutoCancelPlaceholder(false);
            endOperation(account, key, operation);
        }
    }

    public static void importLocalMusic(
            Context context,
            List<SpotifyTrack> localTracks,
            boolean onlyNew,
            int targetOwner,
            int targetPlaylist,
            String source,
            Progress progress,
            Callback callback
    ) {
        importLocalMusic(context, localTracks, onlyNew, targetOwner, targetPlaylist, source,
                false, progress, callback);
    }

    public static void importLocalMusic(
            Context context,
            List<SpotifyTrack> localTracks,
            boolean onlyNew,
            int targetOwner,
            int targetPlaylist,
            String source,
            boolean rememberSelection,
            Progress progress,
            Callback callback
    ) {
        if (targetPlaylist == 0) {
            importLocalMusic(context, localTracks, onlyNew, source, rememberSelection, progress, callback);
            return;
        }
        importLocalToPlaylist(context, localTracks, targetOwner, targetPlaylist, source,
                rememberSelection, progress, callback);
    }

    private static void importLocalToPlaylist(
            Context context,
            List<SpotifyTrack> localTracks,
            int targetOwner,
            int targetPlaylist,
            String source,
            boolean rememberSelection,
            Progress progress,
            Callback callback
    ) {
        String key = localJobKey(targetOwner, targetPlaylist, source);
        int account = VkPlaylistApi.currentUserId();
        long operation = 0;
        CaptchaImageLoader.setAutoCancelPlaceholder(true);
        try {
            if (account == 0) {
                throw new IllegalStateException("VK is not authorized");
            }
            operation = beginOperation(account, key);
            final long op = operation;
            ImportProgressDb progressDb = ImportProgressDb.get(context);
            migrateLocalKey(progressDb, account, targetOwner, targetPlaylist, key);
            progressDb.saveTarget(account, key, targetOwner, targetPlaylist, "matching", source);
            progressDb.setLabel(account, key, "Локальная музыка");
            if (rememberSelection) {
                progressDb.setSelection(account, key, trackIds(localTracks));
            }
            Set<String> targetUids = readTargetUids(targetOwner, targetPlaylist);
            progressDb.touch(account, key);
            Set<String> alreadyAdded = progressDb.added(account, key);
            List<MusicTrack> addedNow = new ArrayList<>();
            Result result = new Result();
            result.localImport = true;
            result.ownerId = targetOwner;
            result.playlistId = targetPlaylist;

            List<Match> matches = matchTracks(localTracks, progress, result, progressDb,
                    account, key, batch -> addMatchesImmediately(
                            account, targetOwner, targetPlaylist, progressDb, key, op,
                            batch, targetUids, alreadyAdded, addedNow, new ArrayList<>()));
            if (!isOperationCurrent(account, key, operation)) {
                return;
            }

            result.matched = matches.size();
            result.added = addedNow.size();
            result.skipped = Math.max(0, matches.size() - addedNow.size());
            progressDb.clear(account, key);
            callback.onDone(result);
        } catch (Throwable error) {
            logImportError("local-playlist", error);
            if (operation == 0 || isOperationCurrent(account, key, operation)) {
                markImportStatus(context, account, key, error);
                callback.onError(error);
            }
        } finally {
            CaptchaImageLoader.setAutoCancelPlaceholder(false);
            endOperation(account, key, operation);
        }
    }

    public static void importLocalMusic(
            Context context,
            List<SpotifyTrack> localTracks,
            boolean onlyNew,
            String source,
            Progress progress,
            Callback callback
    ) {
        importLocalMusic(context, localTracks, onlyNew, source, false, progress, callback);
    }

    public static void importLocalMusic(
            Context context,
            List<SpotifyTrack> localTracks,
            boolean onlyNew,
            String source,
            boolean rememberSelection,
            Progress progress,
            Callback callback
    ) {
        int account = VkPlaylistApi.currentUserId();
        importToMyMusic(context, localJobKey(account, 0, source), "Локальная музыка",
                localTracks, source, rememberSelection, true, progress, callback);
    }

    /** CSV to "My Music": same matching/dedup as local import, but with the CSV job key/label. */
    public static void importCsvToMyMusic(
            Context context,
            String key,
            String playlistName,
            List<SpotifyTrack> tracks,
            String source,
            Progress progress,
            Callback callback
    ) {
        importToMyMusic(context, key, playlistName, tracks, source, false, false,
                progress, callback);
    }

    private static void importToMyMusic(
            Context context,
            String key,
            String label,
            List<SpotifyTrack> tracks,
            String source,
            boolean rememberSelection,
            boolean migrateLocal,
            Progress progress,
            Callback callback
    ) {
        int account = VkPlaylistApi.currentUserId();
        long operation = 0;
        CaptchaImageLoader.setAutoCancelPlaceholder(true);
        try {
            if (account == 0) {
                throw new IllegalStateException("VK is not authorized");
            }
            operation = beginOperation(account, key);
            final long op = operation;
            Result result = new Result();
            result.localImport = true;
            ImportProgressDb progressDb = ImportProgressDb.get(context);
            if (migrateLocal) {
                migrateLocalKey(progressDb, account, account, 0, key);
            }
            ImportProgressDb.Job saved = progressDb.get(account, key);
            if (saved != null && saved.playlistId != 0) {
                // The user switched this CSV from a playlist to "My Music"; old adds do not apply.
                progressDb.clear(account, key);
            }
            Set<String> alreadyAdded = progressDb.added(account, key);
            progressDb.saveTarget(account, key, account, 0, "adding", source);
            progressDb.setLabel(account, key, label);
            if (rememberSelection) {
                progressDb.setSelection(account, key, trackIds(tracks));
            }

            progress.onProgress(0, tracks.size(), "Сверяем с «Моей музыкой»...");
            List<MusicTrack> myMusic = VkPlaylistApi.getMyMusic();
            progressDb.touch(account, key);
            Set<String> existing = new HashSet<>();
            Map<String, List<MusicTrack>> byTitle = new HashMap<>();
            for (MusicTrack track : myMusic) {
                existing.add(track.y1());
                if (track.f != null) {
                    byTitle.computeIfAbsent(TrackMatcher.normalize(track.f), titleKey -> new ArrayList<>())
                            .add(track);
                }
            }

            List<Match> matches = new ArrayList<>();
            List<SpotifyTrack> toSearch = new ArrayList<>();
            for (SpotifyTrack local : tracks) {
                TrackMatcher.Result already = TrackMatcher.pickBest(
                        byTitle.get(TrackMatcher.normalize(local.title)),
                        local.artist,
                        local.title,
                        local.durationSeconds()
                );
                if (TrackMatcher.acceptable(already)) {
                    matches.add(new Match(local, already.track, already.score));
                } else {
                    toSearch.add(local);
                }
            }

            Set<String> targetUids = new HashSet<>(existing);
            List<MusicTrack> addedNow = new ArrayList<>();
            if (!toSearch.isEmpty()) {
                Result searchResult = new Result();
                matches.addAll(matchTracks(toSearch, progress, searchResult, progressDb,
                        account, key, batch -> addLocalMatchesImmediately(
                        account, progressDb, key, op, batch, targetUids,
                        alreadyAdded, addedNow)));
                result.notFound = searchResult.notFound;
                result.notFoundTracks.addAll(searchResult.notFoundTracks);
            }
            result.matched = matches.size();
            Map<String, String> uidToItem = new HashMap<>();
            for (Match match : matches) {
                uidToItem.put(match.track.y1(), itemKey(match.spotify));
            }

            Set<String> queued = new HashSet<>(existing);
            queued.addAll(alreadyAdded);
            queued.addAll(targetUids);
            List<MusicTrack> toAdd = new ArrayList<>();
            for (Match match : matches) {
                String uid = match.track.y1();
                boolean inMyMusic = existing.contains(uid) || targetUids.contains(uid);
                if (inMyMusic || alreadyAdded.contains(uid)) {
                    if (inMyMusic) {
                        progressDb.markAdded(account, key,
                                uidToItem.getOrDefault(uid, uid), uid);
                    }
                    result.skipped++;
                } else if (queued.add(uid)) {
                    toAdd.add(match.track);
                } else {
                    result.skipped++;
                }
            }

            int added = 0;
            int processed = 0;
            for (MusicTrack track : toAdd) {
                if (!isOperationCurrent(account, key, operation)) {
                    return;
                }
                progress.onProgress(processed, toAdd.size(),
                        "Добавляем в «Мою музыку»: " + MusicTrackUtils.getArtists(track) + " — " + track.f);
                try {
                    String uid = track.y1();
                    if (targetUids.contains(uid) || alreadyAdded.contains(uid)) {
                        processed++;
                        continue;
                    }
                    String item = uidToItem.getOrDefault(uid, uid);
                    progressDb.saveIntent(account, key, item, track);
                    VkPlaylistApi.addToMyMusic(track);
                    progressDb.markAdded(account, key, item, uid);
                    progressDb.touch(account, key);
                    targetUids.add(uid);
                    added++;
                } catch (Throwable error) {
                    if (error instanceof InterruptedException) {
                        throw error;
                    }
                    if (isCaptchaError(error) || isFloodError(error) || isBudgetError(error)
                            || error instanceof VkPlaylistApi.ApiTimeoutException) {
                        // BUG-44/56: an unknown add outcome must pause and keep add_intent.
                        throw error;
                    }
                    result.failed++;
                }
                processed++;
            }

            if (!isOperationCurrent(account, key, operation)) {
                return;
            }
            result.added = addedNow.size() + added;
            Log.d(TAG, "my-music import: added=" + result.added + " skipped=" + result.skipped
                    + " failed=" + result.failed + " notFound=" + result.notFound);
            if (!migrateLocal) {
                // CSV moved to "My Music": a stale playlist mapping would point at the old target.
                SpotifySyncStore.remove(context, key);
            }
            progressDb.clear(account, key);
            callback.onDone(result);
        } catch (Throwable error) {
            logImportError("my-music", error);
            if (operation == 0 || isOperationCurrent(account, key, operation)) {
                markImportStatus(context, account, key, error);
                callback.onError(error);
            }
        } finally {
            CaptchaImageLoader.setAutoCancelPlaceholder(false);
            endOperation(account, key, operation);
        }
    }

    public static void syncTracks(
            Context context,
            String key,
            String playlistName,
            List<SpotifyTrack> spotifyTracks,
            String source,
            Progress progress,
            Callback callback
    ) {
        SpotifySyncStore.Entry existing = SpotifySyncStore.get(context, key);
        if (existing == null || !existing.valid()) {
            importTracks(context, key, playlistName, spotifyTracks, source, progress, callback);
            return;
        }

        int account = VkPlaylistApi.currentUserId();
        long operation = 0;
        CaptchaImageLoader.setAutoCancelPlaceholder(true);
        try {
            if (account == 0) {
                throw new IllegalStateException("VK is not authorized");
            }
            if (existing.account != account) {
                throw new IllegalStateException("Account changed; restart sync");
            }
            operation = beginOperation(account, key);
            final long op = operation;
            Result result = new Result();
            result.playlistName = playlistName;
            result.ownerId = existing.vkOwnerId;
            result.playlistId = existing.vkPlaylistId;
            int ownerId = existing.vkOwnerId;
            int playlistId = existing.vkPlaylistId;
            ImportProgressDb progressDb = ImportProgressDb.get(context);
            // BUG-48: job/items are scoped by the current account; ownerId is only the VK target.
            progressDb.saveTarget(account, key, ownerId, playlistId, "matching", source);
            progressDb.setLabel(account, key, playlistName);

            List<MusicTrack> current = VkPlaylistApi.getPlaylistTracks(ownerId, playlistId);
            Set<String> currentUids = new HashSet<>();
            for (MusicTrack track : current) {
                currentUids.add(track.y1());
            }
            List<MusicTrack> addedNow = new ArrayList<>();
            List<Match> matches = matchTracks(spotifyTracks, progress, result, progressDb,
                    account, key, batch -> addMatchesImmediately(
                            account, ownerId, playlistId, progressDb, key, op, batch,
                            currentUids, Collections.emptySet(), addedNow, new ArrayList<>()));
            List<MusicTrack> desired = toTracks(matches);

            Set<String> sourceIds = new HashSet<>();
            for (SpotifyTrack spotify : spotifyTracks) {
                if (spotify != null && spotify.id != null && !spotify.id.isEmpty()) {
                    sourceIds.add(spotify.id);
                }
            }

            // BUG-52: a temporary match miss must not delete a previously matched VK track.
            // Keep old mappings for source ids that are still present; overlay fresh matches.
            Map<String, String> updatedMap = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : existing.tracks.entrySet()) {
                String sourceId = entry.getKey();
                if (sourceId != null && sourceIds.contains(sourceId)) {
                    updatedMap.put(sourceId, entry.getValue());
                }
            }
            for (Match match : matches) {
                if (match.spotify != null && match.spotify.id != null && match.track != null) {
                    updatedMap.put(match.spotify.id, match.track.y1());
                }
            }
            // IMP-4 migration: old CSV source ids were csv:<index>:<title>. Carry their VK uid
            // to the new stable id by title so a one-time id change cannot trigger mirror removal.
            Map<String, String> legacyCsv = legacyCsvValues(existing.tracks);
            for (SpotifyTrack track : spotifyTracks) {
                if (track == null || !track.csv || track.id == null || track.id.isEmpty()
                        || updatedMap.containsKey(track.id)) {
                    continue;
                }
                String uid = legacyCsv.get(track.title);
                if (uid != null && !uid.isEmpty()) {
                    updatedMap.put(track.id, uid);
                }
            }

            Set<String> importedUids = new HashSet<>(existing.tracks.values());
            Set<String> mappedUids = new HashSet<>(updatedMap.values());
            for (MusicTrack track : desired) {
                mappedUids.add(track.y1());
            }
            List<MusicTrack> toRemove = new ArrayList<>();
            for (MusicTrack track : current) {
                String uid = track.y1();
                if (importedUids.contains(uid) && !mappedUids.contains(uid)) {
                    toRemove.add(track);
                }
            }

            if (!isOperationCurrent(account, key, operation)) {
                return;
            }
            if (!toRemove.isEmpty()) {
                VkPlaylistApi.removeTracks(ownerId, playlistId, toRemove);
            }
            if (!isOperationCurrent(account, key, operation)) {
                return;
            }

            existing.account = account;
            existing.name = playlistName;
            existing.lastSync = System.currentTimeMillis();
            existing.tracks = updatedMap;
            SpotifySyncStore.put(context, existing);

            result.added = addedNow.size();
            result.removed = toRemove.size();
            // A successful sync must not leave a stale "matching" job in paused().
            progressDb.clear(account, key);
            callback.onDone(result);
        } catch (Throwable error) {
            logImportError("sync", error);
            if (operation == 0 || isOperationCurrent(account, key, operation)) {
                markImportStatus(context, account, key, error);
                callback.onError(error);
            }
        } finally {
            CaptchaImageLoader.setAutoCancelPlaceholder(false);
            endOperation(account, key, operation);
        }
    }

    private interface MatchSink {
        void onMatches(List<Match> matches) throws Exception;
    }

    private static List<Match> matchTracks(
            List<SpotifyTrack> spotifyTracks,
            Progress progress,
            Result result,
            ImportProgressDb progressDb,
            int account,
            String key,
            MatchSink sink
    ) throws Exception {
        int total = spotifyTracks.size();
        Match[] foundMatches = new Match[total];
        List<Integer> pending = new ArrayList<>();
        Map<String, MusicTrack> savedMatches = progressDb.matched(account, key);
        Set<String> completed = progressDb.completed(
                account, key, System.currentTimeMillis() - MISS_RETRY_TTL_MS);
        List<Match> savedBatch = new ArrayList<>(MATCH_BATCH);

        int done = 0;
        for (int index = 0; index < total; index++) {
            SpotifyTrack spotify = spotifyTracks.get(index);
            String item = itemKey(spotify);
            if (completed.contains(item)) {
                done++;
                MusicTrack saved = savedMatches.get(item);
                if (saved != null) {
                    savedBatch.add(new Match(spotify, saved, 1.0));
                    if (savedBatch.size() == MATCH_BATCH) {
                        progress.onProgress(done, total, "Обрабатываем сохранённые совпадения…");
                        sink.onMatches(savedBatch);
                        savedBatch.clear();
                    }
                }
                continue;
            }
            if (spotify.usable()) {
                pending.add(index);
            } else {
                progressDb.saveMiss(account, key, item);
                done++;
                progress.onProgress(done, total, "Пропуск: " + spotify.title);
            }
        }
        if (!savedBatch.isEmpty()) {
            progress.onProgress(done, total, "Обрабатываем сохранённые совпадения…");
            sink.onMatches(savedBatch);
        }

        for (int start = 0; start < pending.size(); start += MATCH_BATCH) {
            int end = Math.min(start + MATCH_BATCH, pending.size());
            List<Integer> chunk = pending.subList(start, end);

            List<String> queries = new ArrayList<>(chunk.size());
            for (Integer index : chunk) {
                SpotifyTrack spotify = spotifyTracks.get(index);
                queries.add(TrackMatcher.query(spotify.artist, spotify.title));
            }

            List<List<MusicTrack>> found = searchWithCaptchaRetry(queries, done, total, progress);
            List<Integer> misses = new ArrayList<>();

            for (int position = 0; position < chunk.size(); position++) {
                int index = chunk.get(position);
                SpotifyTrack spotify = spotifyTracks.get(index);
                List<MusicTrack> tracks = position < found.size() ? found.get(position) : null;
                TrackMatcher.Result best = TrackMatcher.pickBest(
                        tracks,
                        spotify.artist,
                        spotify.title,
                        spotify.durationSeconds()
                );
                if (TrackMatcher.acceptable(best)) {
                    foundMatches[index] = new Match(spotify, best.track, best.score);
                    // The title-only search can pause the job before the rest of the batch is found.
                    progressDb.saveMatched(account, key, itemKey(spotify), best.track);
                } else {
                    misses.add(index);
                }
            }

            if (!misses.isEmpty()) {
                List<Integer> fallbackIndexes = new ArrayList<>(misses.size());
                List<String> fallbackQueries = new ArrayList<>(misses.size());
                for (Integer index : misses) {
                    SpotifyTrack spotify = spotifyTracks.get(index);
                    String primary = TrackMatcher.query(spotify.artist, spotify.title);
                    String fallback = TrackMatcher.titleQuery(spotify.title);
                    if (!fallback.isEmpty() && !fallback.equals(primary)) {
                        fallbackIndexes.add(index);
                        fallbackQueries.add(fallback);
                    }
                }

                if (!fallbackQueries.isEmpty()) {
                    List<List<MusicTrack>> fallback = searchWithCaptchaRetry(
                            fallbackQueries,
                            done,
                            total,
                            progress
                    );
                    for (int position = 0; position < fallbackIndexes.size(); position++) {
                        int index = fallbackIndexes.get(position);
                        SpotifyTrack spotify = spotifyTracks.get(index);
                        List<MusicTrack> tracks = position < fallback.size() ? fallback.get(position) : null;
                        TrackMatcher.Result best = TrackMatcher.pickBest(
                                tracks,
                                spotify.artist,
                                spotify.title,
                                spotify.durationSeconds()
                        );
                        if (TrackMatcher.acceptable(best)) {
                            foundMatches[index] = new Match(spotify, best.track, best.score);
                            progressDb.saveMatched(account, key, itemKey(spotify), best.track);
                        }
                    }
                }
            }

            for (Integer index : chunk) {
                SpotifyTrack spotify = spotifyTracks.get(index);
                Match match = foundMatches[index];
                String item = itemKey(spotify);
                done++;
                if (match != null) {
                    progress.onProgress(done, total, spotify.artist + " — " + spotify.title);
                } else {
                    progressDb.saveMiss(account, key, item);
                    progress.onProgress(done, total, "Не найдено: " + spotify.artist + " — " + spotify.title);
                }
            }
            progressDb.touch(account, key);

            List<Match> fresh = new ArrayList<>();
            for (Integer index : chunk) {
                if (foundMatches[index] != null) {
                    fresh.add(foundMatches[index]);
                }
            }
            if (!fresh.isEmpty()) {
                sink.onMatches(fresh);
            }
        }

        List<Match> matches = new ArrayList<>();
        int notFound = 0;
        for (int index = 0; index < total; index++) {
            SpotifyTrack spotify = spotifyTracks.get(index);
            String item = itemKey(spotify);
            Match match = foundMatches[index];
            MusicTrack track = match != null ? match.track : savedMatches.get(item);
            if (track != null) {
                double score = match != null ? match.score : 1.0;
                matches.add(new Match(spotify, track, score));
                if (match != null && match.score < 0.80) {
                    result.approximate++;
                }
            } else {
                notFound++;
                result.notFoundTracks.add(label(spotify));
            }
        }
        result.matched = matches.size();
        result.notFound = notFound;
        progress.onProgress(total, total, "Матчинг завершён");
        return matches;
    }

    private static List<List<MusicTrack>> searchWithCaptchaRetry(
            List<String> queries,
            int done,
            int total,
            Progress progress
    ) throws Exception {
        // MU-10: no automatic captcha retries; the caller stops and reports the partial state.
        return VkPlaylistApi.searchBatch(queries, SEARCH_COUNT);
    }

    private static boolean isCaptchaError(Throwable error) {
        if (CaptchaChallenge.from(error) != null) {
            return true;
        }
        Throwable current = error;
        while (current != null) {
            if (current instanceof RateLimiter.CaptchaRequiredException) {
                return true;
            }
            if (current instanceof VKApiExecutionException
                    && ((VKApiExecutionException) current).d() == 14) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (message.contains("Can't confirm validation")
                    || message.contains("Captcha needed"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static List<String> trackIds(List<SpotifyTrack> tracks) {
        List<String> ids = new ArrayList<>();
        if (tracks == null) {
            return ids;
        }
        for (SpotifyTrack track : tracks) {
            if (track != null && track.id != null && !track.id.isEmpty()) {
                ids.add(track.id);
            }
        }
        return ids;
    }

    /** BUG-25: local progress is scoped by the selected source (SAF tree or default MediaStore). */
    static String localJobKey(int targetOwner, int targetPlaylist, String source) {
        String src = localSourceKey(source);
        return targetPlaylist == 0
                ? "local:music:" + src
                : "local:" + targetOwner + "_" + targetPlaylist + ":" + src;
    }

    static String localSourceKey(String source) {
        if (source == null || source.isEmpty() || "media".equals(source)) {
            return "media";
        }
        return "tree:" + sha1(source);
    }

    private static void migrateLocalKey(
            ImportProgressDb progressDb,
            int account,
            int targetOwner,
            int targetPlaylist,
            String newKey
    ) {
        String legacy = targetPlaylist == 0
                ? "local"
                : "local:" + targetOwner + "_" + targetPlaylist;
        progressDb.renameKey(account, legacy, newKey);
    }

    private static String itemKey(SpotifyTrack track) {
        if (track == null) {
            return "";
        }
        boolean localOrCsv = track.local
                || "local".equals(track.type)
                || track.csv
                || (track.id != null && track.id.startsWith("csv:"));
        if (!localOrCsv && track.id != null && !track.id.isEmpty()) {
            return "id:" + track.id;
        }
        return "meta:" + sha1(TrackMatcher.normalize(track.artist) + "|"
                + TrackMatcher.normalize(track.title) + "|" + track.durationSeconds());
    }

    /** IMP-4: unambiguous legacy csv:<index>:<title> uid by title. */
    private static Map<String, String> legacyCsvValues(Map<String, String> existing) {
        Map<String, String> values = new HashMap<>();
        if (existing == null || existing.isEmpty()) {
            return values;
        }
        Set<String> ambiguous = new HashSet<>();
        for (Map.Entry<String, String> entry : existing.entrySet()) {
            String key = entry.getKey();
            if (key == null || !key.startsWith("csv:")) {
                continue;
            }
            int second = key.indexOf(':', 4);
            if (second < 0) {
                continue;
            }
            String title = key.substring(second + 1);
            String value = entry.getValue();
            if (title.isEmpty() || value == null) {
                continue;
            }
            String previous = values.get(title);
            if (previous == null) {
                values.put(title, value);
            } else if (!previous.equals(value)) {
                ambiguous.add(title);
            }
        }
        for (String title : ambiguous) {
            values.remove(title);
        }
        return values;
    }

    private static String sha1(String value) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-1");
            byte[] bytes = digest.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                builder.append(String.format("%02x", b));
            }
            return builder.toString();
        } catch (Throwable ignored) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private static void markImportStatus(Context context, int account, String key, Throwable error) {
        if (account == 0) {
            return;
        }
        try {
            String status = isCaptchaError(error)
                    ? "paused_captcha"
                    : isFloodError(error) ? "paused_flood"
                    : isBudgetError(error) ? "paused_budget" : "paused";
            ImportProgressDb progressDb = ImportProgressDb.get(context);
            progressDb.setStatus(account, key, status);
            CaptchaChallenge challenge = CaptchaChallenge.from(error);
            if (challenge != null) {
                progressDb.setCaptcha(account, key, challenge);
            } else {
                progressDb.clearCaptcha(account, key);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isFloodError(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof VKApiExecutionException
                    && RateLimiter.isFloodLike(((VKApiExecutionException) current).d())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean isBudgetError(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof ImportBudgetExceededException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static List<MusicTrack> readTargetTracks(int ownerId, int playlistId) throws Exception {
        return playlistId == 0
                ? VkPlaylistApi.getMyMusic()
                : VkPlaylistApi.getPlaylistTracks(ownerId, playlistId);
    }

    private static Set<String> targetUids(List<MusicTrack> tracks) {
        Set<String> result = new HashSet<>();
        if (tracks != null) {
            for (MusicTrack track : tracks) {
                if (track != null) {
                    result.add(track.y1());
                }
            }
        }
        return result;
    }

    private static Set<String> readTargetUids(int ownerId, int playlistId) throws Exception {
        return targetUids(readTargetTracks(ownerId, playlistId));
    }

    private static void addLocalMatchesImmediately(
            int account,
            ImportProgressDb progressDb,
            String key,
            long operation,
            List<Match> matches,
            Set<String> targetUids,
            Set<String> alreadyAdded,
            List<MusicTrack> addedNow
    ) throws Exception {
        if (!isOperationCurrent(account, key, operation)) {
            return;
        }
        Set<String> seen = new HashSet<>(targetUids);
        seen.addAll(alreadyAdded);
        for (Match match : matches) {
            if (!isOperationCurrent(account, key, operation)) {
                return;
            }
            String uid = match.track.y1();
            if (targetUids.contains(uid) || alreadyAdded.contains(uid)) {
                continue;
            }
            if (!seen.add(uid)) {
                continue;
            }
            String item = itemKey(match.spotify);
            progressDb.saveIntent(account, key, item, match.track);
            VkPlaylistApi.addToMyMusic(match.track);
            if (!isOperationCurrent(account, key, operation)) {
                return;
            }
            progressDb.markAdded(account, key, item, uid);
            targetUids.add(uid);
            addedNow.add(match.track);
        }
        if (isOperationCurrent(account, key, operation)) {
            progressDb.touch(account, key);
        }
    }

    private static void addMatchesImmediately(
            int account,
            int targetOwner,
            int playlistId,
            ImportProgressDb progressDb,
            String key,
            long operation,
            List<Match> matches,
            Set<String> targetUids,
            Set<String> alreadyAdded,
            List<MusicTrack> addedNow,
            List<AddedPair> addedPairs
    ) throws Exception {
        if (!isOperationCurrent(account, key, operation)) {
            return;
        }
        Map<String, String> uidToItem = new HashMap<>();
        Map<String, SpotifyTrack> sourceByUid = new HashMap<>();
        Set<String> seen = new HashSet<>(targetUids);
        seen.addAll(alreadyAdded);
        List<MusicTrack> toAdd = new ArrayList<>();
        for (Match match : matches) {
            String uid = match.track.y1();
            String item = itemKey(match.spotify);
            uidToItem.put(uid, item);
            sourceByUid.put(uid, match.spotify);
            if (targetUids.contains(uid)) {
                progressDb.markAdded(account, key, item, uid);
                continue;
            }
            if (alreadyAdded.contains(uid)) {
                targetUids.add(uid);
                continue;
            }
            if (!seen.add(uid)) {
                continue;
            }
            progressDb.saveIntent(account, key, item, match.track);
            toAdd.add(match.track);
        }
        if (toAdd.isEmpty()) {
            return;
        }

        progressDb.setStatus(account, key, "adding");
        try {
            VkPlaylistApi.addTracks(targetOwner, playlistId, toAdd, (chunk, addedAudioIds) -> {
                if (!isOperationCurrent(account, key, operation)) {
                    return;
                }
                for (int i = 0; i < chunk.size(); i++) {
                    MusicTrack track = chunk.get(i);
                    String uid = track.y1();
                    String item = uidToItem.getOrDefault(uid, uid);
                    progressDb.markAdded(account, key, item, uid);
                    targetUids.add(uid);
                    addedNow.add(track);
                    SpotifyTrack source = sourceByUid.get(uid);
                    if (source != null && source.id != null && !source.id.isEmpty()) {
                        int audioId = addedAudioIds != null && i < addedAudioIds.length
                                ? addedAudioIds[i] : 0;
                        addedPairs.add(new AddedPair(source, audioId, uid));
                    }
                }
                progressDb.touch(account, key);
            });
        } catch (Throwable addError) {
            reconcileAdds(account, targetOwner, playlistId, progressDb, key, operation,
                    toAdd, uidToItem);
            throw addError;
        }
    }

    private static final class AddedPair {
        final SpotifyTrack source;
        final int audioId;
        final String searchUid;

        AddedPair(SpotifyTrack source, int audioId, String searchUid) {
            this.source = source;
            this.audioId = audioId;
            this.searchUid = searchUid;
        }
    }

    private static Map<String, String> resolveAddedUids(
            int ownerId, int playlistId, List<AddedPair> pairs
    ) {
        Map<String, String> result = new HashMap<>();
        if (pairs == null || pairs.isEmpty()) {
            return result;
        }
        try {
            List<MusicTrack> target = readTargetTracks(ownerId, playlistId);
            Map<Integer, String> byAudioId = new HashMap<>();
            Map<String, List<MusicTrack>> byTitle = new HashMap<>();
            for (MusicTrack track : target) {
                if (track == null) {
                    continue;
                }
                int audioId = audioId(track);
                if (audioId != 0) {
                    byAudioId.put(audioId, track.y1());
                }
                String title = TrackMatcher.normalize(track.f);
                if (!title.isEmpty()) {
                    byTitle.computeIfAbsent(title, ignored -> new ArrayList<>()).add(track);
                }
            }
            for (AddedPair pair : pairs) {
                if (pair == null || pair.source == null || pair.source.id == null) {
                    continue;
                }
                String actual = pair.audioId == 0 ? null : byAudioId.get(pair.audioId);
                if (actual == null && pair.source != null) {
                    List<MusicTrack> candidates =
                            byTitle.get(TrackMatcher.normalize(pair.source.title));
                    if (candidates != null && !candidates.isEmpty()) {
                        TrackMatcher.Result best = TrackMatcher.pickBest(
                                candidates, pair.source.artist, pair.source.title,
                                pair.source.durationSeconds());
                        if (TrackMatcher.acceptable(best)) {
                            actual = best.track.y1();
                        }
                    }
                }
                result.put(pair.source.id, actual != null ? actual : pair.searchUid);
            }
        } catch (Throwable error) {
            VtLog.w(TAG, "added uid reconcile failed", error);
            for (AddedPair pair : pairs) {
                if (pair != null && pair.source != null && pair.source.id != null) {
                    result.put(pair.source.id, pair.searchUid);
                }
            }
        }
        return result;
    }

    private static int audioId(MusicTrack track) {
        String uid = track == null ? null : track.y1();
        if (uid == null) {
            return 0;
        }
        int separator = uid.lastIndexOf('_');
        if (separator < 0 || separator == uid.length() - 1) {
            return 0;
        }
        try {
            return Integer.parseInt(uid.substring(separator + 1));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static void reconcileAdds(
            int account,
            int targetOwner,
            int playlistId,
            ImportProgressDb progressDb,
            String key,
            long operation,
            List<MusicTrack> attempted,
            Map<String, String> uidToItem
    ) {
        if (!isOperationCurrent(account, key, operation)) {
            return;
        }
        try {
            Set<String> targetUids = readTargetUids(targetOwner, playlistId);
            for (MusicTrack track : attempted) {
                String uid = track.y1();
                if (targetUids.contains(uid)) {
                    progressDb.markAdded(account, key, uidToItem.getOrDefault(uid, uid), uid);
                }
            }
            if (isOperationCurrent(account, key, operation)) {
                progressDb.touch(account, key);
            }
        } catch (Throwable reconcileError) {
            logImportError("reconcile", reconcileError);
        }
    }

    private static void logImportError(String source, Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof VKApiExecutionException) {
                VtLog.e(TAG, source + " stopped: code=" + ((VKApiExecutionException) current).d()
                        + " msg=" + current.getMessage());
                return;
            }
            current = current.getCause();
        }
        VtLog.e(TAG, source + " stopped: " + error);
    }

    private static String label(SpotifyTrack track) {
        if (track == null) {
            return "";
        }
        if (track.artist == null || track.artist.isEmpty()) {
            return track.title == null ? "" : track.title;
        }
        return track.artist + " — " + track.title;
    }

    private static List<MusicTrack> toTracks(List<Match> matches) {
        List<MusicTrack> tracks = new ArrayList<>();
        for (Match match : matches) {
            if (match.track != null) {
                tracks.add(match.track);
            }
        }
        return tracks;
    }

    private static final class Match {
        final SpotifyTrack spotify;
        final MusicTrack track;
        final double score;

        Match(SpotifyTrack spotify, MusicTrack track, double score) {
            this.spotify = spotify;
            this.track = track;
            this.score = score;
        }
    }
}
