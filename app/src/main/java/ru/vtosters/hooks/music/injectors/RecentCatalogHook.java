// SPDX-License-Identifier: MIT
package ru.vtosters.hooks.music.injectors;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

import androidx.recyclerview.widget.RecyclerView;

import com.vk.catalog2.core.CatalogParser;
import com.vk.catalog2.core.NestedListTransformer;
import com.vk.catalog2.core.blocks.UIBlock;
import com.vk.catalog2.core.holders.common.CatalogBasePaginatedListVh;
import com.vk.catalog2.core.ui.CatalogRecyclerAdapter;
import com.vk.catalog2.core.ui.CatalogRecyclerViewHolder;
import com.vk.dto.music.Playlist;
import com.vk.dto.music.MusicTrack;
import com.vk.api.audio.AudioGetRecommendations;
import com.vk.api.base.ApiCallback;
import com.vk.api.sdk.exceptions.VKApiExecutionException;
import com.vk.lists.PaginatedRecyclerAdapter;
import com.vk.lists.RecyclerPaginatedView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.concurrent.VTExecutors;
import ru.vtosters.lite.music.spotify.VkPlaylistApi;
import ru.vtosters.lite.music.wave.MusicHomeSections;
import ru.vtosters.lite.music.cache.helpers.TracklistHelper;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.core.state.Store;
import ru.vtosters.lite.music.repository.MusicRepositoryImpl;
import ru.vtosters.lite.music.repository.MusicRecentApi;
import ru.vtosters.lite.utils.AccountManagerUtils;

import static ru.vtosters.lite.music.cache.helpers.PlaylistHelper.getCatalogSeparator;

public final class RecentCatalogHook {
    private static final String TAG = "MusicRecentCatalog";
    private static final String HOME_PREFIX = ru.vtosters.lite.music.wave.MusicHomeSections.RECENT_ANCHOR;
    private static final Map<Activity, RecentCatalogHook> BINDINGS = new WeakHashMap<>();

    private final View decor;
    private final Store<List<Playlist>> store;
    private final Runnable update = () -> HookGuard.safe(TAG, this::update);
    private final Store.Listener<List<Playlist>> onHistory = ignored -> schedule();
    private final ViewTreeObserver.OnGlobalLayoutListener onLayout = this::schedule;
    private final Map<RecyclerView, UIBlock> scrollToStart = new WeakHashMap<>();
    private List<Playlist> snapshot;
    private List<UIBlock> recentBlocks = Collections.emptyList();
    private int observedAccount;
    private boolean scheduled;
    private static final String OWN_PREFIX = "vt_my_playlists_";
    private static final String RECOMMENDATIONS_PREFIX = "vt_home_recommendations_";
    private static final String NEW_MUSIC_PREFIX = "vt_home_new_music_";
    private boolean recommendationsRequested;
    private List<UIBlock> recommendations = Collections.emptyList();
    private List<UIBlock> newMusic = Collections.emptyList();
    private List<String> newMusicSeeds = Collections.emptyList();
    private long nextHistoryCheck;
    private boolean ownRequested;
    private List<Playlist> own = Collections.emptyList();
    private List<Playlist> ownHistory;
    private List<UIBlock> ownBlocks = Collections.emptyList();

    private RecentCatalogHook(View decor) {
        this.decor = decor;
        observedAccount = AccountManagerUtils.getUserId();
        store = MusicRepositoryImpl.get().recentPlaylists();
        if (FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_HOME_SECTIONS)) MusicRecentApi.watchPlayback();
        decor.getViewTreeObserver().addOnGlobalLayoutListener(onLayout);
        store.subscribe(onHistory);
    }

    public static void bind(Activity activity) {
        HookGuard.safe(TAG, () -> {
            if ((enabled() || FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_HOME_SECTIONS))
                    && !BINDINGS.containsKey(activity)) {
                BINDINGS.put(activity, new RecentCatalogHook(activity.getWindow().getDecorView()));
            }
        });
    }

    public static void unbind(Activity activity) {
        HookGuard.safe(TAG, () -> {
            RecentCatalogHook binding = BINDINGS.remove(activity);
            if (binding != null) {
                binding.store.unsubscribe(binding.onHistory);
                binding.decor.getViewTreeObserver().removeOnGlobalLayoutListener(binding.onLayout);
                binding.decor.removeCallbacks(binding.update);
            }
        });
    }

    static void markHome(JSONArray blocks, int account) throws JSONException {
        JSONObject anchor = null;
        for (int i = 0; i < blocks.length(); i++) {
            JSONObject block = blocks.optJSONObject(i);
            if (block == null) {
                continue;
            }
            if (block.optString("id").startsWith(HOME_PREFIX)) {
                return;
            }
            JSONObject layout = block.optJSONObject("layout");
            if (anchor == null && layout != null && "separator".equals(layout.optString("name"))) {
                anchor = block;
            }
        }
        // Reuse an action-free separator so an empty history needs no extra row.
        if (anchor == null) {
            anchor = getCatalogSeparator();
            blocks.put(anchor);
        }
        anchor.put("id", HOME_PREFIX + account);
    }

    private static boolean enabled() {
        return FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_RECENT);
    }

    private void schedule() {
        if (!scheduled) {
            scheduled = decor.post(update);
        }
    }

    private void update() {
        scheduled = false;
        int account = AccountManagerUtils.getUserId();
        if (observedAccount != account) {
            observedAccount = account;
            ownRequested = false;
            own = Collections.emptyList();
            ownHistory = null;
            recommendationsRequested = false;
            recommendations = Collections.emptyList();
            newMusic = Collections.emptyList();
            newMusicSeeds = Collections.emptyList();
            nextHistoryCheck = 0;
            MusicRepositoryImpl.get().recentPlaylists();
        }
        updateLists(decor, account);
    }

    private void updateLists(View view, int account) {
        if (view instanceof RecyclerPaginatedView) {
            RecyclerView list = ((RecyclerPaginatedView) view).getRecyclerView();
            if (list != null && !list.isComputingLayout()) {
                RecyclerView.Adapter<?> adapter = list.getAdapter();
                if (adapter instanceof PaginatedRecyclerAdapter) {
                    adapter = ((PaginatedRecyclerAdapter<?>) adapter).n();
                }
                if (adapter instanceof CatalogRecyclerAdapter) {
                    CatalogRecyclerAdapter catalog = (CatalogRecyclerAdapter) adapter;
                    updateHome(list, catalog, account, HOME_PREFIX, "vt_recent_");
                    updateHome(list, catalog, account, MusicHomeSections.PLAYLISTS_ANCHOR, OWN_PREFIX);
                    updateHome(list, catalog, account, MusicHomeSections.RECOMMENDATIONS_ANCHOR, RECOMMENDATIONS_PREFIX);
                    updateHome(list, catalog, account, MusicHomeSections.NEW_MUSIC_ANCHOR, NEW_MUSIC_PREFIX);
                    resetRecentScroll(list);
                }
            }
        } else if (view instanceof ViewGroup && !(view instanceof RecyclerView)) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                updateLists(group.getChildAt(i), account);
            }
        }
    }

    private void updateHome(RecyclerView list, CatalogRecyclerAdapter adapter, int account,
                            String anchorPrefix, String prefix) {
        List<UIBlock> items = adapter.f();
        int start = -1;
        int count = 0;
        String home = null;
        int anchor = -1;
        for (int i = 0; i < items.size(); i++) {
            String id = items.get(i).t1();
            if (id.startsWith(anchorPrefix)) {
                home = id;
                anchor = i;
            } else if ((prefix + "separator").equals(id) || (prefix + "header").equals(id) || (prefix + "cards").equals(id)) {
                if (start < 0) {
                    start = i;
                }
                if (i != start + count) {
                    return;
                }
                count++;
            }
        }
        if (home == null) {
            return;
        }
        if (start < 0) {
            start = FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_HOME_SECTIONS) ? anchor + 1 : items.size();
        }
        List<Playlist> history = account > 0 && enabled() && home.equals(HOME_PREFIX + account)
                ? store.get() : Collections.emptyList();
        boolean current = account > 0 && home.equals(anchorPrefix + account);
        List<UIBlock> desired;
        if (OWN_PREFIX.equals(prefix)) {
            desired = current ? ownBlocks(account) : Collections.emptyList();
        } else if (RECOMMENDATIONS_PREFIX.equals(prefix)) {
            desired = current ? recommendationBlocks(account) : Collections.emptyList();
        } else if (NEW_MUSIC_PREFIX.equals(prefix)) {
            desired = current ? newMusicBlocks(account) : Collections.emptyList();
        } else {
            desired = blocksFor(history);
        }
        if (items.subList(start, start + count).equals(desired)) {
            return;
        }
        if (desired.isEmpty()) {
            scrollToStart.remove(list);
        } else {
            if (!RECOMMENDATIONS_PREFIX.equals(prefix) && !NEW_MUSIC_PREFIX.equals(prefix)) {
                scrollToStart.put(list, desired.get(desired.size() - 1));
            }
        }
        if (count == desired.size()) {
            adapter.a(start, desired);
        } else {
            if (count > 0) {
                adapter.b(start, count);
            }
            if (!desired.isEmpty()) {
                adapter.b(start, desired);
            }
        }
    }

    private List<UIBlock> recommendationBlocks(int account) {
        if (!recommendationsRequested) {
            recommendationsRequested = true;
            new AudioGetRecommendations(12, "").a(new ApiCallback<List<MusicTrack>>() {
                @Override
                public void a(List<MusicTrack> tracks) {
                    if (tracks == null || tracks.isEmpty()) return;
                    decor.post(() -> HookGuard.safe(TAG, () -> {
                        if (observedAccount != account || AccountManagerUtils.getUserId() != account) return;
                        recommendations = buildTrackSection(tracks, account,
                                MusicHomeSections.RECOMMENDATIONS_TITLE, RECOMMENDATIONS_PREFIX);
                        schedule();
                    }));
                }

                @Override
                public void a(VKApiExecutionException error) {
                    android.util.Log.w(TAG, "Music home recommendations failed: " + error.d());
                }
            }).a();
        }
        return recommendations;
    }

    private List<UIBlock> newMusicBlocks(int account) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now >= nextHistoryCheck) {
            nextHistoryCheck = now + 5_000;
            List<String> history = MusicRecentApi.mostPlayedTracks(account);
            List<String> seeds = history.subList(0, Math.min(3, history.size()));
            if (!seeds.isEmpty() && !newMusicSeeds.equals(seeds)) {
                newMusicSeeds = new ArrayList<>(seeds);
                loadNewMusic(account, newMusicSeeds, 0, new java.util.HashSet<>(history), new ArrayList<>());
            }
        }
        return newMusic;
    }

    private void loadNewMusic(int account, List<String> seeds, int index, java.util.Set<String> seen,
                              List<MusicTrack> result) {
        new AudioGetRecommendations(12, seeds.get(index)).a(new ApiCallback<List<MusicTrack>>() {
            @Override
            public void a(List<MusicTrack> tracks) {
                finish(tracks, true);
            }

            @Override
            public void a(VKApiExecutionException error) {
                finish(null, false);
            }

            private void finish(List<MusicTrack> tracks, boolean continueLoading) {
                decor.post(() -> HookGuard.safe(TAG, () -> {
                    if (seeds != newMusicSeeds || account != AccountManagerUtils.getUserId()
                            || !decor.isAttachedToWindow()) return;
                    if (tracks != null) {
                        int before = result.size();
                        for (MusicTrack track : tracks) {
                            if (track != null && !track.D1() && track.y1() != null
                                    && !track.y1().isEmpty() && seen.add(track.y1())) result.add(track);
                            if (result.size() == before + 4) break;
                        }
                    }
                    if (continueLoading && index + 1 < seeds.size()) {
                        decor.postDelayed(() -> {
                            if (seeds == newMusicSeeds && account == AccountManagerUtils.getUserId()
                                    && decor.isAttachedToWindow()) {
                                HookGuard.safe(TAG, () -> loadNewMusic(account, seeds, index + 1, seen, result));
                            }
                        }, 500);
                    } else if (!result.isEmpty()) {
                        newMusic = buildTrackSection(result, account, MusicHomeSections.NEW_MUSIC_TITLE, NEW_MUSIC_PREFIX);
                        schedule();
                    }
                }));
            }
        }).a();
    }

    private static List<UIBlock> buildTrackSection(List<MusicTrack> tracks, int account, String title, String prefix) {
        try {
            JSONArray blocks = new JSONArray()
                    .put(ru.vtosters.lite.music.cache.helpers.PlaylistHelper
                            .getCatalogHeader(title)
                            .put("id", prefix + "header"))
                    .put(new JSONObject().put("id", prefix + "cards")
                            .put("data_type", "music_audios")
                            .put("layout", new JSONObject().put("name", "list").put("owner_id", account))
                            .put("audios_ids", TracklistHelper.tracksToIds(tracks)));
            JSONObject json = new JSONObject()
                    .put("section", new JSONObject().put("id", prefix).put("blocks", blocks))
                    .put("audios", TracklistHelper.tracksToJsons(tracks));
            var response = new CatalogParser().d(json);
            return new NestedListTransformer().a(response.b(), response.a()).B1();
        } catch (JSONException error) {
            throw new IllegalStateException("Music home recommendations", error);
        }
    }

    private void resetRecentScroll(RecyclerView list) {
        UIBlock expected = scrollToStart.get(list);
        if (expected == null) {
            return;
        }
        for (int i = 0; i < list.getChildCount(); i++) {
            RecyclerView.ViewHolder child = list.getChildViewHolder(list.getChildAt(i));
            if (child instanceof CatalogRecyclerViewHolder) {
                CatalogRecyclerViewHolder holder = (CatalogRecyclerViewHolder) child;
                if (holder.d0() == expected && holder.c0() instanceof CatalogBasePaginatedListVh) {
                    CatalogBasePaginatedListVh carousel = (CatalogBasePaginatedListVh) holder.c0();
                    carousel.j().getRecyclerView().scrollToPosition(0);
                    scrollToStart.remove(list);
                    return;
                }
            }
        }
    }

    private List<UIBlock> ownBlocks(int account) {
        if (!ownRequested) {
            ownRequested = true;
            VTExecutors.getIoExecutor().execute(() -> {
                try {
                    List<Playlist> loaded = VkPlaylistApi.getUserPlaylists(account);
                    decor.post(() -> {
                        if (observedAccount == account && AccountManagerUtils.getUserId() == account) {
                            own = loaded;
                            ownHistory = null;
                            schedule();
                        }
                    });
                } catch (Exception error) {
                    android.util.Log.w(TAG, "Could not load music home playlists");
                }
            });
        }
        List<Playlist> history = store.get();
        if (ownHistory == history) return ownBlocks;
        ownHistory = history;
        Map<String, Playlist> remaining = new LinkedHashMap<>();
        for (Playlist playlist : own) {
            if (playlist != null && playlist.a > 0) remaining.putIfAbsent(playlist.v1(), playlist);
        }
        List<Playlist> sorted = new ArrayList<>();
        for (Playlist played : history) {
            Playlist match = remaining.remove(played.v1());
            if (match != null) sorted.add(match);
        }
        sorted.addAll(remaining.values());
        if (sorted.isEmpty()) {
            ownBlocks = Collections.emptyList();
            return ownBlocks;
        }
        try {
            JSONArray blocks = new JSONArray();
            JSONObject json = new JSONObject().put("section", new JSONObject().put("id", OWN_PREFIX).put("blocks", blocks));
            CatalogJsonInjector.addRecentPlaylists(json, blocks, sorted, MusicHomeSections.PLAYLISTS_TITLE, OWN_PREFIX);
            var response = new CatalogParser().d(json);
            ownBlocks = new NestedListTransformer().a(response.b(), response.a()).B1();
        } catch (JSONException error) {
            ownBlocks = Collections.emptyList();
            throw new IllegalStateException("Music home playlists", error);
        }
        return ownBlocks;
    }

    private List<UIBlock> blocksFor(List<Playlist> history) {
        if (snapshot == history) {
            return recentBlocks;
        }
        try {
            if (history.isEmpty()) {
                recentBlocks = Collections.emptyList();
            } else {
                JSONArray blocks = new JSONArray();
                JSONObject section = new JSONObject().put("id", "vt_recent").put("blocks", blocks);
                JSONObject json = new JSONObject().put("section", section);
                CatalogJsonInjector.addRecentPlaylists(json, blocks, history, "Недавнее", "vt_recent_");
                var response = new CatalogParser().d(json);
                recentBlocks = new NestedListTransformer().a(response.b(), response.a()).B1();
            }
            snapshot = history;
            return recentBlocks;
        } catch (JSONException error) {
            throw new IllegalStateException("Recent catalog block", error);
        }
    }
}
