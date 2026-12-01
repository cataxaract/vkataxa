// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.repository;

import com.vk.api.audio.AudioAdd;
import com.vk.api.audio.AudioAddToPlaylist;
import com.vk.api.audio.AudioDelete;
import com.vk.api.audio.AudioGet;
import com.vk.api.base.ApiCallback;
import com.vk.api.sdk.exceptions.VKApiExecutionException;
import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Playlist;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import ru.vtosters.hooks.other.Preferences;
import ru.vtosters.lite.concurrent.VTExecutors;
import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.log.VtLog;
import ru.vtosters.lite.core.music.MusicRepository;
import ru.vtosters.lite.core.music.MusicSorter;
import ru.vtosters.lite.core.state.MutableStore;
import ru.vtosters.lite.core.state.Store;
import ru.vtosters.lite.music.cache.MusicCacheImpl;
import ru.vtosters.lite.music.cache.delegate.PlaylistCacheDbDelegate;
import ru.vtosters.lite.music.cache.helpers.TracklistHelper;
import ru.vtosters.lite.utils.AccountManagerUtils;
import ru.vtosters.lite.utils.AndroidUtils;
import ru.vtosters.lite.utils.NetworkUtils;

/**
 * Default {@link MusicRepository} (UI-BE-01/MU-01): wraps the existing music cache and VK API.
 * Liked ids are persisted per account in {@link MusicLikesDb}; the full liked list is refreshed
 * from audio.get with a 15 minute TTL. The like/unlike calls are deduplicated locally.
 */
public final class MusicRepositoryImpl implements MusicRepository {

    private static final String TAG = "MusicRepo";
    private static final String PREF_SORT_MODE = "music_sort_mode";
    private static final int LIKED_PAGE = 100;
    private static final int LIKED_MAX = 20_000;
    private static final long API_TIMEOUT_SECONDS = 30L;
    private static final long LIKED_TTL_MS = 15 * 60 * 1000L;
    private static final long LIKED_FAILURE_BACKOFF_MS = 60 * 1000L;
    private static final long RECENT_TTL_MS = 15 * 60 * 1000L;
    private static final long RECENT_FAILURE_BACKOFF_MS = 60 * 1000L;

    private static final MusicRepositoryImpl INSTANCE = new MusicRepositoryImpl();

    private final MutableStore<List<MusicTrack>> cachedTracksStore =
            new MutableStore<>(Collections.emptyList());
    private final MutableStore<List<Playlist>> cachedPlaylistsStore =
            new MutableStore<>(Collections.emptyList());
    private final MutableStore<List<MusicTrack>> likedTracksStore =
            new MutableStore<>(Collections.emptyList());
    private final MutableStore<List<MusicTrack>> emptyTracksStore =
            new MutableStore<>(Collections.emptyList());
    private final MutableStore<List<Playlist>> recentPlaylistsStore =
            new MutableStore<>(Collections.emptyList());

    private volatile List<MusicTrack> rawCachedTracks = Collections.emptyList();
    private volatile List<MusicTrack> rawLikedTracks = Collections.emptyList();
    private volatile List<Playlist> rawCachedPlaylists = Collections.emptyList();
    private volatile List<Playlist> rawRecentPlaylists = Collections.emptyList();
    private volatile MusicRepository.SortMode sortMode = loadSortMode();

    private final Map<String, MutableStore<Boolean>> likedFlags = new ConcurrentHashMap<>();
    private final Set<String> likedIds = ConcurrentHashMap.newKeySet();
    private final Set<Integer> likedLoadingGenerations = ConcurrentHashMap.newKeySet();
    private final Set<Integer> recentLoadingGenerations = ConcurrentHashMap.newKeySet();
    private final Object likedLock = new Object();
    private final Object likedLoadLock = new Object();
    private final Object recentLock = new Object();

    private volatile boolean cacheLoaded;
    private volatile boolean likedIndexLoaded;
    private volatile boolean likedSynced;
    private volatile long lastLikedAttemptAt;
    private volatile boolean recentSynced;
    private volatile long lastRecentAttemptAt;
    private volatile int activeAccount = Integer.MIN_VALUE;
    private final AtomicInteger accountGeneration = new AtomicInteger();

    private MusicRepositoryImpl() {
    }

    public static MusicRepository get() {
        return INSTANCE;
    }

    static MusicRepositoryImpl instance() {
        return INSTANCE;
    }

    @Override
    public MusicRepository.SortMode sortMode() {
        return sortMode;
    }

    @Override
    public void setSortMode(MusicRepository.SortMode mode) {
        ensureAccount();
        MusicRepository.SortMode value = mode == null
                ? MusicRepository.SortMode.DATE_ADDED : mode;
        sortMode = value;
        try {
            Preferences.getPreferences().edit().putString(PREF_SORT_MODE, value.name()).apply();
        } catch (Throwable t) {
            VtLog.e(TAG, "sort mode persist failed", t);
        }
        publishCachedTracks();
        publishLikedTracks();
        publishCachedPlaylists();
    }

    private static MusicRepository.SortMode loadSortMode() {
        try {
            String value = Preferences.getString(PREF_SORT_MODE);
            if (value != null && !value.isEmpty()) {
                return MusicRepository.SortMode.valueOf(value);
            }
        } catch (Throwable ignored) {
        }
        return MusicRepository.SortMode.DATE_ADDED;
    }

    private void publishCachedTracks() {
        cachedTracksStore.set(MusicSorter.sortTracks(rawCachedTracks, sortMode));
    }

    private void publishLikedTracks() {
        likedTracksStore.set(MusicSorter.sortTracks(rawLikedTracks, sortMode));
    }

    private void publishCachedPlaylists() {
        cachedPlaylistsStore.set(MusicSorter.sortPlaylists(rawCachedPlaylists, sortMode));
    }

    /**
     * BUG-54: the repository is a singleton, so all account-bound state must be reset when the
     * active account changes. Generation lets late API callbacks detect that they are stale.
     */
    private int ensureAccount() {
        int account = AccountManagerUtils.getUserId();
        if (account == activeAccount) {
            return account;
        }
        synchronized (likedLock) {
            if (account == activeAccount) {
                return account;
            }
            activeAccount = account;
            accountGeneration.incrementAndGet();
            cacheLoaded = false;
            likedIndexLoaded = false;
            likedSynced = false;
            lastLikedAttemptAt = 0L;
            likedIds.clear();
            rawCachedTracks = Collections.emptyList();
            rawLikedTracks = Collections.emptyList();
            rawCachedPlaylists = Collections.emptyList();
            publishCachedTracks();
            publishLikedTracks();
            publishCachedPlaylists();
            for (MutableStore<Boolean> flag : likedFlags.values()) {
                flag.set(false);
            }
            synchronized (recentLock) {
                rawRecentPlaylists = Collections.emptyList();
                recentPlaylistsStore.set(Collections.emptyList());
                recentSynced = false;
                lastRecentAttemptAt = 0L;
            }
        }
        return account;
    }

    @Override
    public Store<Boolean> isLiked(String trackId) {
        ensureAccount();
        ensureLikedIndexLoaded();
        maybeRefreshLiked();
        String key = trackId == null ? "" : trackId;
        return likedFlags.computeIfAbsent(key, id -> new MutableStore<>(likedIds.contains(id)));
    }

    @Override
    public boolean isLikedNow(String trackId) {
        ensureAccount();
        ensureLikedIndexLoaded();
        return trackId != null && !trackId.isEmpty() && likedIds.contains(trackId);
    }

    @Override
    public boolean hasSyncedLikes() {
        ensureAccount();
        ensureLikedIndexLoaded();
        return likedSynced;
    }

    @Override
    public void like(MusicTrack track) {
        final int account = ensureAccount();
        String id = idOf(track);
        ensureLikedIndexLoaded();
        if (id == null || likedIds.contains(id) || !NetworkUtils.isNetworkConnected()) {
            return;
        }

        VTExecutors.getIoExecutor().execute(() -> {
            if (AccountManagerUtils.getUserId() != account) {
                return;
            }
            try {
                new AudioAdd(track, null)
                        .a(new ApiCallback<Integer>() {
                            @Override
                            public void a(Integer result) {
                                markLiked(track, account);
                            }

                            @Override
                            public void a(VKApiExecutionException e) {
                                VtLog.e(TAG, "like failed: " + e.d(), e);
                            }
                        })
                        .a();
            } catch (Throwable t) {
                VtLog.e(TAG, "like request failed", t);
            }
        });
    }

    @Override
    public void unlike(MusicTrack track) {
        final int account = ensureAccount();
        String id = idOf(track);
        ensureLikedIndexLoaded();
        if (id == null || !NetworkUtils.isNetworkConnected()) {
            return;
        }

        VTExecutors.getIoExecutor().execute(() -> {
            if (AccountManagerUtils.getUserId() != account) {
                return;
            }
            try {
                new AudioDelete(track)
                        .a(new ApiCallback<Boolean>() {
                            @Override
                            public void a(Boolean result) {
                                markUnliked(track, account);
                            }

                            @Override
                            public void a(VKApiExecutionException e) {
                                VtLog.e(TAG, "unlike failed: " + e.d(), e);
                            }
                        })
                        .a();
            } catch (Throwable t) {
                VtLog.e(TAG, "unlike request failed", t);
            }
        });
    }

    @Override
    public Store<List<Playlist>> playlists() {
        ensureCacheLoaded();
        return cachedPlaylistsStore;
    }

    @Override
    public void addToPlaylist(String playlistId, List<String> trackIds) {
        final int account = ensureAccount();
        int[] ids = parsePlaylistId(playlistId);
        if (ids == null || trackIds == null || trackIds.isEmpty()) {
            return;
        }

        // TODO(MU-02): chunking and RateLimiter for bulk playlist operations.
        VTExecutors.getIoExecutor().execute(() -> {
            if (AccountManagerUtils.getUserId() != account) {
                return;
            }
            try {
                AudioAddToPlaylist.b builder = new AudioAddToPlaylist.b()
                        .a(ids[0])
                        .b(ids[1]);
                for (String trackId : trackIds) {
                    if (trackId != null && !trackId.isEmpty()) {
                        builder.a(trackId);
                    }
                }
                builder.a()
                        .a(new ApiCallback<AudioAddToPlaylist.c>() {
                            @Override
                            public void a(AudioAddToPlaylist.c result) {
                                VtLog.i(TAG, "addToPlaylist ok: " + playlistId);
                            }

                            @Override
                            public void a(VKApiExecutionException e) {
                                VtLog.e(TAG, "addToPlaylist failed: " + e.d(), e);
                            }
                        })
                        .a();
            } catch (Throwable t) {
                VtLog.e(TAG, "addToPlaylist request failed", t);
            }
        });
    }

    @Override
    public Store<List<MusicTrack>> likedTracks() {
        ensureLikedIndexLoaded();
        maybeRefreshLiked();
        return likedTracksStore;
    }

    @Override
    public Store<List<MusicTrack>> latestByArtist(String artistId, int limit) {
        // TODO(MU-05): artist latest tracks require the catalog API; empty until that card.
        return emptyTracksStore;
    }

    @Override
    public Store<List<Playlist>> recentPlaylists() {
        ensureAccount();
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_RECENT)) {
            return recentPlaylistsStore;
        }
        refreshRecent(false);
        return recentPlaylistsStore;
    }

    @Override
    public void refreshRecentPlaylists() {
        ensureAccount();
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_RECENT)) {
            return;
        }
        refreshRecent(true);
    }

    /**
     * Recent playlists are account-scoped like liked tracks. A late response from account A is
     * discarded by account/generation checks after an A→B switch.
     */
    private void refreshRecent(boolean force) {
        final int account = ensureAccount();
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_RECENT)
                || !NetworkUtils.isNetworkConnected()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!force) {
            long wait = recentSynced ? RECENT_TTL_MS : RECENT_FAILURE_BACKOFF_MS;
            if (lastRecentAttemptAt != 0L && now - lastRecentAttemptAt < wait) {
                return;
            }
        }
        final int generation = accountGeneration.get();
        if (!recentLoadingGenerations.add(generation)) {
            return;
        }
        lastRecentAttemptAt = now;
        VTExecutors.getIoExecutor().execute(() -> {
            try {
                List<Playlist> playlists = MusicRecentApi.fetch();
                if (AccountManagerUtils.getUserId() != account
                        || accountGeneration.get() != generation) {
                    return;
                }
                synchronized (recentLock) {
                    if (activeAccount != account || accountGeneration.get() != generation) {
                        return;
                    }
                    rawRecentPlaylists = Collections.unmodifiableList(new ArrayList<>(playlists));
                    recentPlaylistsStore.set(rawRecentPlaylists);
                    recentSynced = true;
                }
                VtLog.i(TAG, "recent playlists: " + playlists.size());
            } catch (Throwable t) {
                if (AccountManagerUtils.getUserId() == account
                        && accountGeneration.get() == generation) {
                    recentSynced = false;
                }
                VtLog.e(TAG, "recent playlists failed", t);
            } finally {
                recentLoadingGenerations.remove(generation);
            }
        });
    }

    @Override
    public void refreshLiked() {
        final int account = ensureAccount();
        final int generation = accountGeneration.get();
        ensureLikedIndexLoaded();
        if (!NetworkUtils.isNetworkConnected()) {
            return;
        }
        if (!likedLoadingGenerations.add(generation)) {
            return;
        }

        lastLikedAttemptAt = System.currentTimeMillis();
        VTExecutors.getIoExecutor().execute(() -> {
            try {
                List<MusicTrack> tracks = loadLikedSync(account);
                Set<String> ids = new HashSet<>();
                for (MusicTrack track : tracks) {
                    String id = idOf(track);
                    if (id != null) {
                        ids.add(id);
                    }
                }
                if (AccountManagerUtils.getUserId() != account
                        || accountGeneration.get() != generation) {
                    return;
                }
                MusicLikesDb.get().replaceAll(account, ids, System.currentTimeMillis());

                synchronized (likedLock) {
                    if (activeAccount != account || accountGeneration.get() != generation) {
                        return;
                    }
                    likedIds.clear();
                    likedIds.addAll(ids);
                    rawLikedTracks = Collections.unmodifiableList(new ArrayList<>(tracks));
                    publishLikedTracks();
                    for (Map.Entry<String, MutableStore<Boolean>> entry : likedFlags.entrySet()) {
                        entry.getValue().set(likedIds.contains(entry.getKey()));
                    }
                }
                likedIndexLoaded = true;
                likedSynced = true;
            } catch (Throwable t) {
                VtLog.e(TAG, "refreshLiked failed", t);
            } finally {
                likedLoadingGenerations.remove(generation);
            }
        });
    }

    @Override
    public long cachedTrackCount() {
        ensureAccount();
        try {
            return MusicCacheImpl.getTracksCount();
        } catch (Throwable t) {
            VtLog.e(TAG, "cachedTrackCount failed", t);
            return 0L;
        }
    }

    @Override
    public boolean isCacheEmpty() {
        ensureAccount();
        try {
            return MusicCacheImpl.isEmpty();
        } catch (Throwable t) {
            VtLog.e(TAG, "isCacheEmpty failed", t);
            return true;
        }
    }

    @Override
    public boolean hasCachedPlaylists() {
        ensureAccount();
        try {
            return MusicCacheImpl.hasPlaylist();
        } catch (Throwable t) {
            VtLog.e(TAG, "hasCachedPlaylists failed", t);
            return false;
        }
    }

    @Override
    public boolean isCachedTrack(String trackId) {
        ensureAccount();
        try {
            return trackId != null && MusicCacheImpl.isCachedTrack(trackId);
        } catch (Throwable t) {
            VtLog.e(TAG, "isCachedTrack failed", t);
            return false;
        }
    }

    @Override
    public boolean isCachedPlaylist(String playlistId) {
        ensureAccount();
        int[] ids = parsePlaylistId(playlistId);
        if (ids == null) {
            return false;
        }
        try {
            return PlaylistCacheDbDelegate.isCachedPlaylist(
                    AndroidUtils.getGlobalContext(), ids[0] + "_" + ids[1]);
        } catch (Throwable t) {
            VtLog.e(TAG, "isCachedPlaylist failed", t);
            return false;
        }
    }

    @Override
    public boolean isOwnCachePlaylistEmpty() {
        ensureAccount();
        try {
            return PlaylistCacheDbDelegate.isPlaylistEmpty(
                    AndroidUtils.getGlobalContext(), ownCachePlaylistId());
        } catch (Throwable t) {
            VtLog.e(TAG, "isOwnCachePlaylistEmpty failed", t);
            return true;
        }
    }

    @Override
    public List<String> allCachedPlaylistIds() {
        ensureAccount();
        try {
            return PlaylistCacheDbDelegate.getAllPlaylistIds(AndroidUtils.getGlobalContext());
        } catch (Throwable t) {
            VtLog.e(TAG, "allCachedPlaylistIds failed", t);
            return Collections.emptyList();
        }
    }

    @Override
    public Store<List<MusicTrack>> cachedTracks() {
        ensureCacheLoaded();
        return cachedTracksStore;
    }

    @Override
    public Store<List<Playlist>> cachedPlaylists() {
        ensureCacheLoaded();
        return cachedPlaylistsStore;
    }

    @Override
    public List<Playlist> cachedPlaylistsNow() {
        int account = ensureAccount();
        List<Playlist> playlists;
        try {
            playlists = MusicCacheImpl.getPlaylists();
        } catch (Throwable t) {
            VtLog.e(TAG, "cachedPlaylistsNow failed", t);
            playlists = Collections.emptyList();
        }
        if (playlists == null) {
            playlists = Collections.emptyList();
        }
        if (AccountManagerUtils.getUserId() != account) {
            ensureAccount();
            return Collections.emptyList();
        }
        rawCachedPlaylists = Collections.unmodifiableList(new ArrayList<>(playlists));
        publishCachedPlaylists();
        return MusicSorter.sortPlaylists(rawCachedPlaylists, sortMode);
    }

    @Override
    public List<MusicTrack> cachedPlaylistTracks(String playlistId) {
        int account = ensureAccount();
        int[] ids = parsePlaylistId(playlistId);
        if (ids == null) {
            return Collections.emptyList();
        }
        try {
            List<MusicTrack> tracks = MusicCacheImpl.getPlaylistSongs(
                    String.valueOf(ids[0]), String.valueOf(ids[1]));
            if (AccountManagerUtils.getUserId() != account) {
                ensureAccount();
                return Collections.emptyList();
            }
            return MusicSorter.sortTracks(
                    tracks == null ? Collections.emptyList() : tracks, sortMode);
        } catch (Throwable t) {
            VtLog.e(TAG, "cachedPlaylistTracks failed", t);
            return Collections.emptyList();
        }
    }

    @Override
    public Playlist cachedPlaylist(String playlistId) {
        int account = ensureAccount();
        if (parsePlaylistId(playlistId) == null) {
            return null;
        }
        try {
            Playlist playlist = MusicCacheImpl.getPlaylistById(playlistId);
            if (AccountManagerUtils.getUserId() != account) {
                ensureAccount();
                return null;
            }
            return playlist;
        } catch (Throwable t) {
            VtLog.e(TAG, "cachedPlaylist failed", t);
            return null;
        }
    }

    @Override
    public String ownCachePlaylistId() {
        return ensureAccount() + "_-1";
    }

    @Override
    public void removeCachedTrack(String trackId) {
        ensureAccount();
        if (trackId == null || trackId.isEmpty()) {
            return;
        }
        try {
            String ownCache = ownCachePlaylistId();
            PlaylistCacheDbDelegate.removeTrackFromPlaylist(
                    AndroidUtils.getGlobalContext(), ownCache, trackId);
            if (!PlaylistCacheDbDelegate.isTrackReferenced(
                    AndroidUtils.getGlobalContext(), trackId)) {
                MusicCacheImpl.removeTrack(trackId);
            }
        } catch (Throwable t) {
            VtLog.e(TAG, "removeCachedTrack failed", t);
        } finally {
            invalidateCache();
        }
    }

    @Override
    public void removeCachedPlaylist(String playlistId) {
        ensureAccount();
        if (parsePlaylistId(playlistId) == null) {
            return;
        }
        try {
            PlaylistCacheDbDelegate.deletePlaylist(AndroidUtils.getGlobalContext(), playlistId);
        } catch (Throwable t) {
            VtLog.e(TAG, "removeCachedPlaylist failed", t);
        } finally {
            invalidateCache();
        }
    }

    @Override
    public void removeAllCachedPlaylists() {
        ensureAccount();
        try {
            PlaylistCacheDbDelegate.removeAllPlaylists(AndroidUtils.getGlobalContext());
        } catch (Throwable t) {
            VtLog.e(TAG, "removeAllCachedPlaylists failed", t);
        } finally {
            invalidateCache();
        }
    }

    @Override
    public void clearOwnCachedTracks() {
        ensureAccount();
        try {
            PlaylistCacheDbDelegate.deletePlaylist(
                    AndroidUtils.getGlobalContext(), ownCachePlaylistId());
        } catch (Throwable t) {
            VtLog.e(TAG, "clearOwnCachedTracks failed", t);
        } finally {
            invalidateCache();
        }
    }

    @Override
    public void invalidateCache() {
        ensureAccount();
        cacheLoaded = false;
    }

    private synchronized void ensureCacheLoaded() {
        int account = ensureAccount();
        if (cacheLoaded) {
            return;
        }

        List<MusicTrack> tracks;
        try {
            tracks = TracklistHelper.getMyCachedMusicTracks();
        } catch (Throwable t) {
            VtLog.e(TAG, "load cached tracks failed", t);
            tracks = Collections.emptyList();
        }
        if (tracks == null) {
            tracks = Collections.emptyList();
        }
        if (AccountManagerUtils.getUserId() != account) {
            ensureAccount();
            return;
        }
        rawCachedTracks = Collections.unmodifiableList(new ArrayList<>(tracks));
        publishCachedTracks();
        cachedPlaylistsNow();
        cacheLoaded = true;
    }

    private void ensureLikedIndexLoaded() {
        int account = ensureAccount();
        if (likedIndexLoaded) {
            return;
        }
        synchronized (likedLoadLock) {
            account = ensureAccount();
            if (likedIndexLoaded) {
                return;
            }
            Set<String> ids = Collections.emptySet();
            boolean synced = false;
            try {
                ids = MusicLikesDb.get().ids(account);
                synced = MusicLikesDb.get().syncedAt(account) > 0L;
            } catch (Throwable t) {
                VtLog.e(TAG, "liked index load failed", t);
            }
            if (AccountManagerUtils.getUserId() != account) {
                return;
            }
            synchronized (likedLock) {
                if (activeAccount != account) {
                    return;
                }
                likedIds.clear();
                likedIds.addAll(ids);
                likedSynced = synced;
                for (Map.Entry<String, MutableStore<Boolean>> entry : likedFlags.entrySet()) {
                    entry.getValue().set(likedIds.contains(entry.getKey()));
                }
            }
            likedIndexLoaded = true;
        }
    }

    private void maybeRefreshLiked() {
        ensureAccount();
        if (!NetworkUtils.isNetworkConnected()) {
            return;
        }
        int account = AccountManagerUtils.getUserId();
        if (account == 0) {
            return;
        }
        long syncedAt = 0L;
        try {
            syncedAt = MusicLikesDb.get().syncedAt(account);
        } catch (Throwable t) {
            VtLog.e(TAG, "liked sync time read failed", t);
        }
        long now = System.currentTimeMillis();
        if (now - syncedAt < LIKED_TTL_MS) {
            return;
        }
        if (now - lastLikedAttemptAt < LIKED_FAILURE_BACKOFF_MS) {
            return;
        }
        refreshLiked();
    }

    private List<MusicTrack> loadLikedSync(int userId) throws Exception {
        if (userId == 0) {
            return Collections.emptyList();
        }

        List<MusicTrack> result = new ArrayList<>();
        for (int offset = 0; offset < LIKED_MAX; offset += LIKED_PAGE) {
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<List<MusicTrack>> pageRef = new AtomicReference<>();
            AtomicReference<VKApiExecutionException> errorRef = new AtomicReference<>();

            new AudioGet(userId)
                    .b(LIKED_PAGE)
                    .c(offset)
                    .a(new ApiCallback<List<MusicTrack>>() {
                        @Override
                        public void a(List<MusicTrack> tracks) {
                            pageRef.set(tracks);
                            latch.countDown();
                        }

                        @Override
                        public void a(VKApiExecutionException e) {
                            errorRef.set(e);
                            latch.countDown();
                        }
                    })
                    .a();

            if (!latch.await(API_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("VK API timeout");
            }
            if (errorRef.get() != null) {
                throw errorRef.get();
            }

            List<MusicTrack> page = pageRef.get();
            if (page == null || page.isEmpty()) {
                break;
            }
            result.addAll(page);
            if (page.size() < LIKED_PAGE) {
                break;
            }
        }
        return result;
    }

    void markLiked(MusicTrack track) {
        markLiked(track, AccountManagerUtils.getUserId());
    }

    void markLiked(MusicTrack track, int account) {
        String id = idOf(track);
        if (id == null || account == 0) {
            return;
        }
        persistLiked(account, id, true);
        if (ensureAccount() != account) {
            return;
        }
        synchronized (likedLock) {
            if (activeAccount != account) {
                return;
            }
            likedIds.add(id);
            likedIndexLoaded = true;
            MutableStore<Boolean> flag = likedFlags.get(id);
            if (flag != null) {
                flag.set(true);
            }

            List<MusicTrack> current = new ArrayList<>(rawLikedTracks);
            for (MusicTrack existing : current) {
                if (id.equals(idOf(existing))) {
                    return;
                }
            }
            current.add(0, track);
            rawLikedTracks = Collections.unmodifiableList(current);
            publishLikedTracks();
        }
    }

    void markUnliked(MusicTrack track) {
        markUnliked(track, AccountManagerUtils.getUserId());
    }

    void markUnliked(MusicTrack track, int account) {
        String id = idOf(track);
        if (id == null || account == 0) {
            return;
        }
        persistLiked(account, id, false);
        if (ensureAccount() != account) {
            return;
        }
        synchronized (likedLock) {
            if (activeAccount != account) {
                return;
            }
            likedIds.remove(id);
            likedIndexLoaded = true;
            MutableStore<Boolean> flag = likedFlags.get(id);
            if (flag != null) {
                flag.set(false);
            }

            List<MusicTrack> current = new ArrayList<>();
            for (MusicTrack existing : rawLikedTracks) {
                if (!id.equals(idOf(existing))) {
                    current.add(existing);
                }
            }
            rawLikedTracks = Collections.unmodifiableList(current);
            publishLikedTracks();
        }
    }

    private static void persistLiked(int account, String trackId, boolean liked) {
        VTExecutors.getIoExecutor().execute(() -> {
            try {
                if (liked) {
                    MusicLikesDb.get().add(account, trackId);
                } else {
                    MusicLikesDb.get().remove(account, trackId);
                }
            } catch (Throwable t) {
                VtLog.e(TAG, "liked index write failed", t);
            }
        });
    }

    private static String idOf(MusicTrack track) {
        if (track == null) {
            return null;
        }
        String id = track.y1();
        return id == null || id.isEmpty() ? null : id;
    }

    private static int[] parsePlaylistId(String playlistId) {
        if (playlistId == null) {
            return null;
        }
        int separator = playlistId.indexOf('_');
        if (separator <= 0 || separator == playlistId.length() - 1) {
            return null;
        }
        try {
            int ownerId = Integer.parseInt(playlistId.substring(0, separator));
            int id = Integer.parseInt(playlistId.substring(separator + 1));
            return new int[]{ownerId, id};
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
