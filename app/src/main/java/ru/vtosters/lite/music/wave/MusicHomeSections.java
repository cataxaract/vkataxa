// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.wave;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import ru.vtosters.hooks.other.Preferences;
import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.utils.AccountManagerUtils;

public final class MusicHomeSections {
    public static final String CACHE_TITLE = "Кешированные плейлисты";
    public static final String RECENT_ANCHOR = "vt_recent_home_";
    public static final String PLAYLISTS_ANCHOR = "vt_my_playlists_home_";
    public static final String PLAYLISTS_TITLE = "Мои плейлисты";
    public static final String RECOMMENDATIONS_ANCHOR = "vt_recommendations_home_";
    public static final String RECOMMENDATIONS_TITLE = "Рекомендации";
    public static final String NEW_MUSIC_ANCHOR = "vt_new_music_home_";
    public static final String NEW_MUSIC_TITLE = "Новая музыка специально для тебя";
    private static final String RECENT_TITLE = "Недавнее";
    private static final String[] DEFAULTS = {PLAYLISTS_TITLE, "Собрано алгоритмами", "Рекомендации",
            "Слушаем дальше", NEW_MUSIC_TITLE, "Любимые исполнители"};
    public final List<String> visible = new ArrayList<>();
    public final List<String> hidden = new ArrayList<>();
    private final Map<String, String> labels = new LinkedHashMap<>();
    private final int account;
    private final String prefix;

    public MusicHomeSections() {
        account = AccountManagerUtils.getUserId();
        prefix = "music_home_sections_" + account + "_";
        labels.put(key(CACHE_TITLE), CACHE_TITLE);
        for (String title : DEFAULTS) labels.put(key(title), title);
        for (String title : read("catalog")) labels.put(key(title),
                key(PLAYLISTS_TITLE).equals(key(title)) ? PLAYLISTS_TITLE : title);
        hidden.addAll(read("hidden"));
        visible.addAll(read("order"));
        List<String> defaults = new ArrayList<>(labels.keySet());
        defaults.sort((a, b) -> Integer.compare(rank(a), rank(b)));
        for (String id : defaults) {
            if (!hidden.contains(id) && !visible.contains(id)) visible.add(id);
        }
    }

    private static String key(String title) {
        String normalized = title.trim().toLowerCase(Locale.ROOT);
        return normalized.equals("мои плейлисты") ? "все мои плейлисты" : normalized;
    }

    private static int rank(String id) {
        if (key(CACHE_TITLE).equals(id)) return -1;
        if (id.startsWith("похожие на ")) return 3;
        for (int i = 0; i < DEFAULTS.length; i++) {
            if (key(DEFAULTS[i]).equals(id)) return i < 3 ? i : i + 1;
        }
        return DEFAULTS.length + 1;
    }

    public String label(String id) { return labels.getOrDefault(id, id); }

    private List<String> read(String suffix) {
        List<String> values = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(Preferences.getPreferences().getString(prefix + suffix, "[]"));
            for (int i = 0; i < array.length(); i++) values.add(array.getString(i));
        } catch (JSONException ignored) { }
        return values;
    }

    public boolean save(boolean reset) {
        if (account <= 0 || account != AccountManagerUtils.getUserId()) return false;
        var editor = Preferences.getPreferences().edit();
        if (reset) editor.remove(prefix + "order").remove(prefix + "hidden");
        else editor.putString(prefix + "order", new JSONArray(visible).toString())
                .putString(prefix + "hidden", new JSONArray(hidden).toString());
        return editor.commit();
    }

    public static void apply(JSONObject section) {
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_HOME_SECTIONS)) return;
        HookGuard.safe("MusicHomeSections", () -> new MusicHomeSections().arrange(section));
    }

    private void arrange(JSONObject section) {
        JSONArray blocks = section.optJSONArray("blocks");
        if (account <= 0 || blocks == null) return;
        List<List<Object>> slots = new ArrayList<>();
        List<List<Object>> ordered = new ArrayList<>();
        Map<List<Object>, String> ids = new java.util.IdentityHashMap<>();
        boolean discovered = false;
        for (int i = 0; i < blocks.length(); i++) {
            JSONObject block = blocks.optJSONObject(i);
            JSONObject layout = block == null ? null : block.optJSONObject("layout");
            String title = layout == null ? "" : layout.optString("title").trim();
            String name = layout == null ? "" : layout.optString("name");
            JSONObject cards = blocks.optJSONObject(i + 1);
            String type = cards == null ? "none" : cards.optString("data_type", "none");
            String blockId = block == null ? "" : block.optString("id");
            boolean recent = blockId.startsWith(RECENT_ANCHOR);
            boolean ownPlaylists = blockId.startsWith(PLAYLISTS_ANCHOR);
            boolean recommendations = blockId.startsWith(RECOMMENDATIONS_ANCHOR);
            boolean newMusic = blockId.startsWith(NEW_MUSIC_ANCHOR);
            boolean anchor = recent || ownPlaylists || recommendations || newMusic;
            boolean header = name.equals("header") || name.equals("header_extended");
            if (!anchor && (title.isEmpty() || !header || type.equals("none"))) {
                slots.add(Arrays.asList(blocks.opt(i)));
                continue;
            }
            String label = recent ? RECENT_TITLE : ownPlaylists ? PLAYLISTS_TITLE
                    : recommendations ? RECOMMENDATIONS_TITLE : newMusic ? NEW_MUSIC_TITLE : title;
            String id = key(label);
            if (labels.put(id, label) == null) discovered = true;
            List<Object> group = new ArrayList<>();
            group.add(block);
            if (!anchor) {
                group.add(cards);
                i++;
            }
            JSONObject separator = blocks.optJSONObject(i + 1);
            JSONObject nextLayout = separator == null ? null : separator.optJSONObject("layout");
            if (!anchor && nextLayout != null && "separator".equals(nextLayout.optString("name"))
                    && !separator.optString("id").startsWith(RECENT_ANCHOR)
                    && !separator.optString("id").startsWith(PLAYLISTS_ANCHOR)
                    && !separator.optString("id").startsWith(RECOMMENDATIONS_ANCHOR)
                    && !separator.optString("id").startsWith(NEW_MUSIC_ANCHOR)) {
                group.add(separator);
                i++;
            }
            ids.put(group, id);
            slots.add(group);
            if (!hidden.contains(id)) ordered.add(group);
        }
        if (AccountManagerUtils.getUserId() != account) return;
        if (discovered) Preferences.getPreferences().edit().putString(prefix + "catalog",
                new JSONArray(labels.values()).toString()).apply();
        List<String> order = new ArrayList<>(visible);
        for (String id : labels.keySet()) if (!order.contains(id)) order.add(id);
        if (!Preferences.getPreferences().contains(prefix + "order"))
            order.sort((a, b) -> Integer.compare(rank(a), rank(b)));
        ordered.sort((a,b) -> Integer.compare(order.indexOf(ids.get(a)), order.indexOf(ids.get(b))));
        JSONArray result = new JSONArray();
        int next = 0;
        for (List<Object> slot : slots) {
            if (ids.containsKey(slot)) {
                if (next == ordered.size()) continue;
                slot = ordered.get(next++);
            }
            for (Object block : slot) result.put(block);
        }
        try { section.put("blocks", result); }
        catch (JSONException error) { throw new IllegalStateException(error); }
    }
}
