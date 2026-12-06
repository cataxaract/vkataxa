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
import com.vk.lists.PaginatedRecyclerAdapter;
import com.vk.lists.RecyclerPaginatedView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.core.state.Store;
import ru.vtosters.lite.music.repository.MusicRepositoryImpl;
import ru.vtosters.lite.utils.AccountManagerUtils;

import static ru.vtosters.lite.music.cache.helpers.PlaylistHelper.getCatalogSeparator;

public final class RecentCatalogHook {
    private static final String TAG = "MusicRecentCatalog";
    private static final String HOME_PREFIX = "vt_recent_home_";
    static final String CARDS_ID = "vt_recent_cards";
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

    private RecentCatalogHook(View decor) {
        this.decor = decor;
        observedAccount = AccountManagerUtils.getUserId();
        store = MusicRepositoryImpl.get().recentPlaylists();
        decor.getViewTreeObserver().addOnGlobalLayoutListener(onLayout);
        store.subscribe(onHistory);
    }

    public static void bind(Activity activity) {
        HookGuard.safe(TAG, () -> {
            if (enabled() && !BINDINGS.containsKey(activity)) {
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
                    updateHome(list, (CatalogRecyclerAdapter) adapter, account);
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

    private void updateHome(RecyclerView list, CatalogRecyclerAdapter adapter, int account) {
        List<UIBlock> items = adapter.f();
        int start = -1;
        int count = 0;
        String home = null;
        for (int i = 0; i < items.size(); i++) {
            String id = items.get(i).t1();
            if (id.startsWith(HOME_PREFIX)) {
                home = id;
            } else if ("vt_recent_separator".equals(id) || "vt_recent_header".equals(id)
                    || CARDS_ID.equals(id)) {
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
            start = items.size();
        }
        List<Playlist> history = account > 0 && enabled() && home.equals(HOME_PREFIX + account)
                ? store.get() : Collections.emptyList();
        List<UIBlock> desired = blocksFor(history);
        if (items.subList(start, start + count).equals(desired)) {
            return;
        }
        if (desired.isEmpty()) {
            scrollToStart.remove(list);
        } else {
            scrollToStart.put(list, desired.get(desired.size() - 1));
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
                CatalogJsonInjector.addRecentPlaylists(json, blocks, history);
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
