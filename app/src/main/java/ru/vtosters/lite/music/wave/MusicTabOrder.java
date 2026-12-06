// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.wave;

import android.net.Uri;

import com.vk.catalog2.core.blocks.UIBlock;
import com.vk.catalog2.core.blocks.UIBlockList;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import ru.vtosters.hooks.other.Preferences;
import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.utils.AccountManagerUtils;

public final class MusicTabOrder {
    private static final String TAG = "MusicTabOrder";
    private static final String ORDER = "music_tab_order_ids";
    private static final String CATALOG = "music_tab_catalog_";
    private static volatile Routes routes = new Routes(0, new HashMap<>());

    private MusicTabOrder() {
    }

    public static boolean enabled() {
        return FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_TAB_ORDER);
    }

    public static void captureRoutes(JSONArray sections) {
        HookGuard.safe(TAG, () -> {
            if (!enabled()) {
                return;
            }
            int account = AccountManagerUtils.getUserId();
            Map<String, String> ids = new HashMap<>();
            Set<String> seen = new HashSet<>();
            Set<String> ambiguous = new HashSet<>();
            for (int i = 0; i < sections.length(); i++) {
                JSONObject item = sections.optJSONObject(i);
                if (item == null || item.optString("id").isEmpty()) {
                    continue;
                }
                Uri url = Uri.parse(item.optString("url"));
                String section = url.isHierarchical() ? url.getQueryParameter("section") : null;
                if (section != null && !section.isEmpty()) {
                    ids.put(item.optString("id"), "section:" + section);
                    if (!seen.add("section:" + section)) {
                        ambiguous.add("section:" + section);
                    }
                }
            }
            ids.values().removeAll(ambiguous);
            routes = new Routes(account, ids);
        });
    }

    static void applyToCatalog(List<UIBlock> tabs) {
        HookGuard.safe(TAG, () -> {
            if (!enabled()) {
                return;
            }
            int account = AccountManagerUtils.getUserId();
            Routes current = routes;
            Function<UIBlock, String> id = tab -> {
                String nativeId = tab == null ? "" : tab.t1();
                return current.account == account && current.ids.containsKey(nativeId)
                        ? current.ids.get(nativeId) : "catalog:" + nativeId;
            };
            rememberCatalog(tabs, account, id);
            order(tabs, storedOrder(), id);
        });
    }

    private static void rememberCatalog(List<UIBlock> tabs, int account, Function<UIBlock, String> id) {
        if (account <= 0) {
            return;
        }
        JSONArray catalog = new JSONArray();
        for (UIBlock tab : tabs) {
            if (tab instanceof UIBlockList) {
                String title = ((UIBlockList) tab).getTitle();
                if (title != null && !title.isEmpty()) {
                    catalog.put(new JSONArray().put(id.apply(tab)).put(title));
                }
            }
        }
        String key = CATALOG + account;
        String value = catalog.toString();
        var preferences = Preferences.getPreferences();
        if (catalog.length() > 0 && !value.equals(preferences.getString(key, ""))) {
            preferences.edit().putString(key, value).apply();
        }
    }

    public static List<Tab> available() {
        String key = CATALOG + AccountManagerUtils.getUserId();
        JSONArray saved = readArray(key);
        List<Tab> result = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < saved.length(); i++) {
            JSONArray tab = saved.optJSONArray(i);
            if (tab != null && !tab.optString(0).isEmpty() && ids.add(tab.optString(0))) {
                result.add(new Tab(tab.optString(0), tab.optString(1)));
            }
        }
        order(result, storedOrder(), tab -> tab.id);
        return result;
    }

    public static boolean save(List<Tab> tabs) {
        Set<String> ids = new LinkedHashSet<>();
        for (Tab tab : tabs) {
            ids.add(tab.id);
        }
        // A temporarily unavailable tab keeps its saved place until the user makes a new order.
        ids.addAll(storedOrder());
        return Preferences.getPreferences().edit().putString(ORDER, new JSONArray(ids).toString()).commit();
    }

    public static boolean reset() {
        return Preferences.getPreferences().edit().remove(ORDER).commit();
    }

    private static List<String> storedOrder() {
        JSONArray entries = readArray(ORDER);
        List<String> result = new ArrayList<>();
        for (int i = 0; i < entries.length(); i++) {
            String id = entries.optString(i);
            if (!id.isEmpty()) {
                result.add(id);
            }
        }
        return result;
    }

    private static JSONArray readArray(String key) {
        try {
            return new JSONArray(Preferences.getPreferences().getString(key, "[]"));
        } catch (JSONException ignored) {
            return new JSONArray();
        }
    }

    static <T> void order(List<T> tabs, List<String> saved, Function<T, String> id) {
        if (saved.isEmpty()) {
            return;
        }
        Map<String, Integer> positions = new HashMap<>();
        for (int i = 0; i < saved.size(); i++) {
            positions.putIfAbsent(saved.get(i), i);
        }
        tabs.sort(Comparator.comparingInt(tab -> positions.getOrDefault(id.apply(tab), Integer.MAX_VALUE)));
    }

    public static final class Tab {
        public final String id;
        public final String title;

        Tab(String id, String title) {
            this.id = id;
            this.title = title;
        }
    }

    private static final class Routes {
        final int account;
        final Map<String, String> ids;

        Routes(int account, Map<String, String> ids) {
            this.account = account;
            this.ids = ids;
        }
    }
}
