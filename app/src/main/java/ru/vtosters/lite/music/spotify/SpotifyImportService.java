package ru.vtosters.lite.music.spotify;

import android.content.Context;
import android.util.Log;

import com.vk.api.sdk.exceptions.VKApiExecutionException;
import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Playlist;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import ru.vtosters.lite.core.log.VtLog;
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
                builder.append(": +").append(added).append(" / -").append(removed);
            } else {
                builder.append(": изменений нет");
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
        if (operation != 0) {
            ACTIVE_OPERATIONS.remove(account + "|" + key, operation);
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
            if (saved != null && saved.playlistId != 0) {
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

            Set<String> alreadyAdded = progressDb.added(account, key);
            Set<String> targetUids = readTargetUids(targetOwner, targetPlaylist);
            progressDb.touch(account, key);
            List<MusicTrack> addedNow = new ArrayList<>();
            List<Match> matches = matchTracks(spotifyTracks, progress, result, progressDb,
                    account, key, batch -> addMatchesImmediately(
                            account, targetOwner, targetPlaylist, progressDb, key, op,
                            batch, targetUids, alreadyAdded, addedNow));
            if (matches.isEmpty() && addedNow.isEmpty()) {
                throw new IllegalStateException("Не найдено ни одного трека");
            }
            if (!isOperationCurrent(account, key, operation)) {
                return;
            }

            List<MusicTrack> vkTracks = toTracks(matches);
            final Map<String, String> uidToItem = new HashMap<>();
            for (Match match : matches) {
                uidToItem.put(match.track.y1(), itemKey(match.spotify));
            }
            List<MusicTrack> toAdd = new ArrayList<>();
            for (MusicTrack track : vkTracks) {
                String uid = track.y1();
                if (!alreadyAdded.contains(uid) && !targetUids.contains(uid)) {
                    toAdd.add(track);
                }
            }

            if (!isOperationCurrent(account, key, operation)) {
                return;
            }
            if (!toAdd.isEmpty()) {
                progressDb.setStatus(account, key, "adding");
                for (MusicTrack track : toAdd) {
                    String uid = track.y1();
                    progressDb.saveIntent(account, key, uidToItem.getOrDefault(uid, uid), track);
                }
                try {
                    VkPlaylistApi.addTracks(targetOwner, targetPlaylist, toAdd, chunk -> {
                        for (MusicTrack track : chunk) {
                            String uid = track.y1();
                            progressDb.markAdded(account, key, uidToItem.getOrDefault(uid, uid), uid);
                            targetUids.add(uid);
                            addedNow.add(track);
                        }
                        progressDb.touch(account, key);
                    });
                } catch (Throwable addError) {
                    reconcileAdds(account, targetOwner, targetPlaylist, progressDb, key, operation,
                            toAdd, uidToItem);
                    throw addError;
                }
            }
            if (!isOperationCurrent(account, key, operation)) {
                return;
            }

            SpotifySyncStore.Entry entry = new SpotifySyncStore.Entry();
            entry.account = account;
            entry.spotifyId = key;
            entry.name = playlistName;
            entry.vkOwnerId = targetOwner;
            entry.vkPlaylistId = targetPlaylist;
            entry.lastSync = System.currentTimeMillis();
            for (Match match : matches) {
                entry.tracks.put(match.spotify.id, match.track.y1());
            }
            SpotifySyncStore.put(context, entry);
            progressDb.clear(account, key);

            result.ownerId = targetOwner;
            result.playlistId = targetPlaylist;
            result.added = addedNow.size() + toAdd.size();
            result.skipped = vkTracks.size() - toAdd.size() - addedNow.size();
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
                            batch, targetUids, alreadyAdded, addedNow));
            addMatchesImmediately(account, targetOwner, targetPlaylist, progressDb, key, op,
                    matches, targetUids, alreadyAdded, addedNow);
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
        String key = localJobKey(account, 0, source);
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
            migrateLocalKey(progressDb, account, account, 0, key);
            Set<String> alreadyAdded = progressDb.added(account, key);
            progressDb.saveTarget(account, key, account, 0, "adding", source);
            progressDb.setLabel(account, key, "Локальная музыка");
            if (rememberSelection) {
                progressDb.setSelection(account, key, trackIds(localTracks));
            }

            progress.onProgress(0, localTracks.size(), "Сверяем с «Моей музыкой»...");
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
            for (SpotifyTrack local : localTracks) {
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
                matches.addAll(matchTracks(toSearch, progress, searchResult,
                        progressDb, account, key, batch -> addLocalMatchesImmediately(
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
                } else {
                    toAdd.add(match.track);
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
            Log.d(TAG, "local import: added=" + result.added + " skipped=" + result.skipped
                    + " failed=" + result.failed + " notFound=" + result.notFound);
            progressDb.clear(account, key);
            callback.onDone(result);
        } catch (Throwable error) {
            logImportError("local", error);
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

            List<Match> matches = matchTracks(spotifyTracks, progress, result,
                    progressDb, account, key);
            List<MusicTrack> desired = toTracks(matches);

            Set<String> sourceIds = new HashSet<>();
            for (SpotifyTrack spotify : spotifyTracks) {
                if (spotify != null && spotify.id != null && !spotify.id.isEmpty()) {
                    sourceIds.add(spotify.id);
                }
            }

            List<MusicTrack> current = VkPlaylistApi.getPlaylistTracks(ownerId, playlistId);
            Set<String> currentUids = new HashSet<>();
            for (MusicTrack track : current) {
                currentUids.add(track.y1());
            }

            List<MusicTrack> toAdd = new ArrayList<>();
            for (MusicTrack track : desired) {
                if (!currentUids.contains(track.y1())) {
                    toAdd.add(track);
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
            if (!toAdd.isEmpty()) {
                VkPlaylistApi.addTracks(ownerId, playlistId, toAdd);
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

            result.added = toAdd.size();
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
            String key
    ) throws Exception {
        return matchTracks(spotifyTracks, progress, result, progressDb, account, key, null);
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
        Set<String> completed = progressDb.completed(
                account, key, System.currentTimeMillis() - MISS_RETRY_TTL_MS);
        Map<String, MusicTrack> savedMatches = progressDb.matched(account, key);

        int done = 0;
        for (int index = 0; index < total; index++) {
            SpotifyTrack spotify = spotifyTracks.get(index);
            String item = itemKey(spotify);
            if (completed.contains(item)) {
                done++;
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
                    progressDb.saveMatched(account, key, item, match.track);
                    progress.onProgress(done, total, spotify.artist + " — " + spotify.title);
                } else {
                    progressDb.saveMiss(account, key, item);
                    progress.onProgress(done, total, "Не найдено: " + spotify.artist + " — " + spotify.title);
                }
            }
            progressDb.touch(account, key);

            if (sink != null) {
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
        Throwable current = error;
        while (current != null) {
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
                || (track.id != null && track.id.startsWith("csv:"));
        if (!localOrCsv && track.id != null && !track.id.isEmpty()) {
            return "id:" + track.id;
        }
        return "meta:" + sha1(TrackMatcher.normalize(track.artist) + "|"
                + TrackMatcher.normalize(track.title) + "|" + track.durationSeconds());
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
            ImportProgressDb.get(context).setStatus(account, key, status);
        } catch (Throwable ignored) {
        }
    }

    private static boolean isFloodError(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof VKApiExecutionException
                    && ((VKApiExecutionException) current).d() == 9) {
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

    private static Set<String> readTargetUids(int ownerId, int playlistId) throws Exception {
        List<MusicTrack> tracks = playlistId == 0
                ? VkPlaylistApi.getMyMusic()
                : VkPlaylistApi.getPlaylistTracks(ownerId, playlistId);
        Set<String> result = new HashSet<>();
        for (MusicTrack track : tracks) {
            result.add(track.y1());
        }
        return result;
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
        for (Match match : matches) {
            if (!isOperationCurrent(account, key, operation)) {
                return;
            }
            String uid = match.track.y1();
            if (targetUids.contains(uid) || alreadyAdded.contains(uid)) {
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
            List<MusicTrack> addedNow
    ) throws Exception {
        if (!isOperationCurrent(account, key, operation)) {
            return;
        }
        Map<String, String> uidToItem = new HashMap<>();
        List<MusicTrack> toAdd = new ArrayList<>();
        for (Match match : matches) {
            String uid = match.track.y1();
            String item = itemKey(match.spotify);
            uidToItem.put(uid, item);
            if (targetUids.contains(uid)) {
                progressDb.markAdded(account, key, item, uid);
                continue;
            }
            if (alreadyAdded.contains(uid)) {
                targetUids.add(uid);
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
            VkPlaylistApi.addTracks(targetOwner, playlistId, toAdd, chunk -> {
                if (!isOperationCurrent(account, key, operation)) {
                    return;
                }
                for (MusicTrack track : chunk) {
                    String uid = track.y1();
                    String item = uidToItem.getOrDefault(uid, uid);
                    progressDb.markAdded(account, key, item, uid);
                    targetUids.add(uid);
                    addedNow.add(track);
                }
                progressDb.touch(account, key);
            });
        } catch (Throwable addError) {
            reconcileAdds(account, targetOwner, playlistId, progressDb, key, operation,
                    toAdd, uidToItem);
            throw addError;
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
