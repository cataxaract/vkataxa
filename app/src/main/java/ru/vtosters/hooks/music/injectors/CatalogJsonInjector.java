package ru.vtosters.hooks.music.injectors;

import android.util.Log;
import bruhcollective.itaysonlab.libvkx.client.LibVKXClient;
import com.vk.core.network.Network;
import com.vk.core.util.DeviceIdProvider;
import com.vk.dto.music.Playlist;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import ru.vtosters.hooks.other.Preferences;
import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.core.music.MusicRepository;
import ru.vtosters.lite.music.cache.helpers.PlaylistHelper;
import ru.vtosters.lite.music.repository.MusicRepositoryImpl;
import ru.vtosters.lite.music.wave.MusicTabOrder;
import ru.vtosters.lite.utils.AccountManagerUtils;
import ru.vtosters.lite.utils.AndroidUtils;
import ru.vtosters.sponsorpost.utils.GzipDecompressor;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static com.vk.core.network.Network.ClientType.CLIENT_API;
import static ru.vtosters.hooks.DateHook.getLocale;
import static ru.vtosters.hooks.GroupsCatalogInjector.injectIntoCatalog;
import static ru.vtosters.hooks.other.Preferences.getBoolValue;
import static ru.vtosters.lite.music.cache.helpers.PlaylistHelper.*;
import static ru.vtosters.lite.proxy.ProxyUtils.getApi;
import static ru.vtosters.lite.utils.AccountManagerUtils.getUserId;

public class CatalogJsonInjector {

    private static MusicRepository repo() {
        return MusicRepositoryImpl.get();
    }

    public static JSONObject music(JSONObject json) throws JSONException {
        var catalog = json.optJSONObject("catalog");
        var oldItems = catalog != null ? catalog.optJSONArray("sections") : null;
        var useOldAppVer = getBoolValue("useOldAppVer", false);
        JSONObject home = oldItems == null ? null : oldItems.optJSONObject(0);
        if (home == null) {
            return json;
        }
        var isUsersCatalog = home.optString("url").equals("https://vk.com/audios" + getUserId() + "?section=" + (useOldAppVer ? "all" : "general"));
        var blocks = home.optJSONArray("blocks");

        if (isUsersCatalog && blocks != null) {
            hideEditorialPlaylists(blocks);
            if (!useOldAppVer) {
                fixDailyMix(blocks);

                removeUnsupportedLayouts(blocks);
                HookGuard.safe("CatalogJsonInjector", () -> {
                    try {
                        markRecentHome(blocks);
                    } catch (JSONException error) {
                        throw new IllegalStateException("Recent catalog block", error);
                    }
                });

                if (Preferences.getBoolValue("playlistsCatalogs", true)) {
                    fetchCatalogId("https://vk.com/audio?section=my_playlists", oldItems);

                    fetchCatalogId("https://vk.com/audio?section=albums", oldItems);
                }

                if (Preferences.sendMusicMetrics() && Preferences.getBoolValue("playStatCatalog", false)) {
                    fetchCatalogId("https://vk.com/audio?section=recent", oldItems);
                }

                setDefaultAudioPage(oldItems, catalog);
            }

            MusicTabOrder.captureRoutes(oldItems);

            if (!repo().isCacheEmpty() && !LibVKXClient.isIntegrationEnabled()) { // inj in playlist list
                var noPlaylists = !json.has("playlists");

                if (noPlaylists) {
                    PlaylistHelper.addCachedPlaylists(new JSONArray());
                } else {
                    PlaylistHelper.addCachedPlaylists(json.optJSONArray("playlists"));
                }

                if (!useOldAppVer || noPlaylists) {
                    var newBlocks = new JSONArray();

                    newBlocks
                            .put(getCatalogHeader("Кешированные плейлисты"))
                            .put(getCatalogPlaylist())
                            .put(getCatalogSeparator());

                    Log.d("VKMusic", "added cache catalog playlist");

                    for (int i = 0; i < blocks.length(); i++) {
                        newBlocks.put(blocks.optJSONObject(i));
                    }

                    oldItems.optJSONObject(0).put("blocks", newBlocks);
                }
            }
        }

        if (isUsersCatalog) ru.vtosters.lite.music.wave.MusicHomeSections.apply(home);
        return json;
    }

    private static void markRecentHome(JSONArray blocks) throws JSONException {
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_RECENT)
                && !FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_HOME_SECTIONS)) {
            return;
        }
        int account = getUserId();
        if (account > 0) {
            if (FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_RECENT)) {
                RecentCatalogHook.markHome(blocks, account);
            }
            if (FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_HOME_SECTIONS)) {
                blocks.put(getCatalogSeparator().put("id",
                        ru.vtosters.lite.music.wave.MusicHomeSections.PLAYLISTS_ANCHOR + account));
                boolean nativeRecommendations = false;
                boolean nativeNewMusic = false;
                for (int i = 0; i + 1 < blocks.length(); i++) {
                    JSONObject header = blocks.optJSONObject(i);
                    JSONObject content = blocks.optJSONObject(i + 1);
                    JSONObject layout = header == null ? null : header.optJSONObject("layout");
                    if (layout != null && content != null
                            && !"none".equals(content.optString("data_type", "none"))) {
                        String title = layout.optString("title").trim();
                        nativeRecommendations |= "Рекомендации".equalsIgnoreCase(title);
                        nativeNewMusic |= ru.vtosters.lite.music.wave.MusicHomeSections.NEW_MUSIC_TITLE
                                .equalsIgnoreCase(title);
                    }
                }
                if (!nativeRecommendations) {
                    blocks.put(getCatalogSeparator().put("id",
                            ru.vtosters.lite.music.wave.MusicHomeSections.RECOMMENDATIONS_ANCHOR + account));
                }
                if (!nativeNewMusic) {
                    blocks.put(getCatalogSeparator().put("id",
                            ru.vtosters.lite.music.wave.MusicHomeSections.NEW_MUSIC_ANCHOR + account));
                }
            }
        }
    }

    static void addRecentPlaylists(JSONObject json, JSONArray blocks, List<Playlist> recent, String title, String prefix) throws JSONException {
        if (recent.isEmpty()) {
            return;
        }
        JSONArray rootPlaylists = json.optJSONArray("playlists");
        if (rootPlaylists == null) {
            rootPlaylists = new JSONArray();
        }
        Set<String> present = new HashSet<>();
        for (int i = 0; i < rootPlaylists.length(); i++) {
            JSONObject item = rootPlaylists.optJSONObject(i);
            if (item != null && item.has("owner_id") && item.has("id")) {
                present.add(item.optInt("owner_id") + "_" + item.optInt("id"));
            }
        }
        JSONArray ids = new JSONArray();
        for (Playlist playlist : recent) {
            if (playlist == null || playlist.a == 0) {
                continue;
            }
            String id = playlist.v1();
            if (present.add(id)) {
                rootPlaylists.put(playlist.J());
            }
            ids.put(id);
        }
        if (ids.length() == 0) {
            return;
        }
        JSONObject header = getCatalogHeader(title).put("id", prefix + "header");
        JSONObject cards = new JSONObject()
                .put("id", prefix + "cards")
                .put("data_type", "music_playlists")
                .put("layout", new JSONObject().put("name", "large_slider").put("is_editable", 0))
                .put("playlists_ids", ids);
        json.put("playlists", rootPlaylists);
        blocks.put(getCatalogSeparator().put("id", prefix + "separator"));
        blocks.put(header);
        blocks.put(cards);
    }

    public static void catalogInjector(JSONObject json) {
        try {
            var section = json.optJSONObject("section");
            if (section == null) return; // early return if section is null
            var useOldAppVer = getBoolValue("useOldAppVer", false);
            var isUsersCatalog = section.optString("url").equals("https://vk.com/audios" + getUserId() + "?section=" + (useOldAppVer ? "all" : "general"));
            var blocks = section.getJSONArray("blocks");

            if (isUsersCatalog) {
                hideEditorialPlaylists(blocks);
            }
            fixDailyMix(blocks);
            removeUnsupportedLayouts(blocks);
            if (isUsersCatalog && !useOldAppVer) {
                markRecentHome(blocks);
            }

            if (!isUsersCatalog || repo().isCacheEmpty() || LibVKXClient.isIntegrationEnabled()) {
                if (isUsersCatalog) ru.vtosters.lite.music.wave.MusicHomeSections.apply(section);
                return; // early return if not users catalog or no tracks or integration enabled
            }

            var noPlaylists = !json.has("playlists");

            if (noPlaylists) {
                PlaylistHelper.addCachedPlaylists(new JSONArray());
            } else {
                PlaylistHelper.addCachedPlaylists(json.optJSONArray("playlists"));
            }

            if (!useOldAppVer && !noPlaylists) {
                var newBlocks = new JSONArray();

                newBlocks
                        .put(getCatalogHeader("Кешированные плейлисты"))
                        .put(getCatalogPlaylist())
                        .put(getCatalogSeparator());

                Log.d("catalogInjector", "added cache catalog playlist");

                for (int i = 0; i < blocks.length(); i++) {
                    newBlocks.put(blocks.optJSONObject(i));
                }

                section.put("blocks", newBlocks);
            } else {
                for (int i = 0; i < blocks.length(); i++) {
                    var j = blocks.optJSONObject(i);
                    var type = j.optString("data_type");

                    if (type.equals("music_playlists") && j.has("playlists_ids")) {
                        var newarr = new JSONArray();
                        var playlists_ids = j.getJSONArray("playlists_ids");
                        var savedPlaylists = PlaylistHelper.getCachedPlaylistsIds();

                        for (int n = 0; n < savedPlaylists.length(); n++) {
                            newarr.put(savedPlaylists.getString(n));
                        }

                        for (int n = 0; n < playlists_ids.length(); n++) {
                            newarr.put(playlists_ids.getString(n));
                        }

                        Log.d("catalogInjector", "added to pl ids");

                        j.put("playlists_ids", newarr);
                        break;
                    }
                }
            }

            ru.vtosters.lite.music.wave.MusicHomeSections.apply(section);
        } catch (JSONException e) {
            Log.d("catalogInjector", e.toString());
        }
    }

    public static JSONObject injectIntoCatalogs(JSONObject json) {
        musicLinkFix(json);
        injectIntoCatalog(json);
        catalogInjector(json);
        return json;
    }

    public static void musicLinkFix(JSONObject json) {
        var links = json.optJSONArray("links");

        if (links != null && !getBoolValue("useOldAppVer", false)) {
            if (links.optJSONObject(0).optString("url").contains("?section=recent")) {
                json.remove("links");

                Log.d("VKMusic", "Removed links buttons");
            }
        }

        try {
            fixHeaders(json.getJSONObject("section"));
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static JSONObject fixArtists(JSONObject json) throws JSONException {
        fixHeaders(json.getJSONObject("catalog").getJSONArray("sections").getJSONObject(0));
        return json;
    }

    public static void fixHeaders(JSONObject json) {
        var blocks = json.optJSONArray("blocks");

        if (blocks == null) return; // early return if blocks are null
        for (int i = 0; i < blocks.length(); i++) {
            var block = blocks.optJSONObject(i);
            var layout = block.optJSONObject("layout");
            if (layout == null) continue; // skip iteration if layout is null
            var name = layout.optString("name");
            if (!name.equals("header_extended")) continue; // skip iteration if name is not "header_extended"
            if (layout.has("top_title")) blocks.remove(i);
            try {
                layout.put("name", "header");
            } catch (JSONException e) {
                e.printStackTrace();
            }
        }
    }

    // TODO: Fix pictures
    public static void fixDailyMix(JSONArray blocks) {
        if (blocks == null) return;
        for (int i = 0; i < blocks.length(); i++) {
            var block = blocks.optJSONObject(i);
            var layout = block.optJSONObject("layout");
            if (layout == null) continue;
            var name = layout.optString("name");
            if (!name.equals("recomms_slider")) continue;
            try {
                layout.put("name", "large_slider");
            } catch (JSONException e) {
                e.printStackTrace();
            }
        }
    }

    private static void hideEditorialPlaylists(JSONArray blocks) {
        HookGuard.safe("CatalogJsonInjector", () -> {
            if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_HIDE_EDITORIAL)) {
                return;
            }
            for (int i = blocks.length() - 2; i >= 0; i--) {
                JSONObject header = blocks.optJSONObject(i);
                JSONObject playlists = blocks.optJSONObject(i + 1);
                if (header == null || playlists == null
                        || playlists.optJSONArray("playlists_ids") == null) {
                    continue;
                }
                JSONObject layout = header.optJSONObject("layout");
                if (layout == null
                        || !("header".equals(layout.optString("name"))
                        || "header_extended".equals(layout.optString("name")))
                        || !"Собрано редакцией".equalsIgnoreCase(layout.optString("title").trim())) {
                    continue;
                }
                JSONObject previous = blocks.optJSONObject(i - 1);
                JSONObject previousLayout = previous == null ? null : previous.optJSONObject("layout");

                blocks.remove(i + 1);
                blocks.remove(i);
                if (previousLayout != null && "separator".equals(previousLayout.optString("name"))) {
                    blocks.remove(--i);
                }
            }
        });
    }

    private static void removeUnsupportedLayouts(JSONArray blocks) {
        for (int i = blocks.length() - 1; i >= 0; i--) {
            JSONObject block = blocks.optJSONObject(i);
            if (block == null) continue;

            JSONObject layout = block.optJSONObject("layout");
            if (layout == null) continue;

            String data_type = block.optString("data_type");

            if (Objects.equals(data_type, "music_recommended_playlists")
                    && block.optJSONArray("playlists_ids") != null
                    && block.optJSONArray("playlists_ids").length() > 0) {
                try {
                    block.put("data_type", "music_playlists");
                    layout.put("name", "large_slider");
                } catch (JSONException error) {
                    Log.w("CatalogJsonInjector", "Could not normalize recommendation block", error);
                }
                continue;
            }
            if (Objects.equals(data_type, "music_recommended_playlists") || Objects.equals(data_type, "radiostations")) {
                blocks.remove(i);
                JSONObject previous = blocks.optJSONObject(i - 1);
                JSONObject heading = previous == null ? null : previous.optJSONObject("layout");
                if (heading != null && heading.optString("name").startsWith("header")) {
                    blocks.remove(--i);
                }
                continue; // Skip to the next iteration after removing
            }

            String name = layout.optString("name");
            if (!name.equals("header_extended")) {
                continue; // Skip to the next iteration if not header_extended
            }

            try {
                if (layout.optString("title").isEmpty() && !layout.optString("top_title").isEmpty()) {
                    layout.put("title", layout.optString("top_title"));
                }
                layout.put("name", "header");
            } catch (JSONException e) {
                e.fillInStackTrace();
            }
        }
    }

    private static void setDefaultAudioPage(JSONArray jsonArray, JSONObject catalog) throws JSONException {
        for (int i = 0; i < jsonArray.length(); i++) {
            var item = jsonArray.optJSONObject(i);
            var title = item.optString("title");
            var id = item.optString("id");
            var url = item.optString("url");
            var value = Preferences.getString("musicdefcatalog");

            Log.d("VKMusic", "title: " + title + " id: " + id + " url: " + url + " value: " + value);

            if (url.contains(value) && !value.isEmpty()) {
                catalog.put("default_section", id);
                Log.d("VKMusic", "Added " + title + " as default music section");
            }
        }
    }

    private static void fetchCatalogId(String sectionUrl, JSONArray jsonArray) {
        var request = new Request.a()
                .b("https://" + getApi() + "/method/" + "catalog.getAudio"
                        + "?v=5.119"
                        + "&https=1"
                        + "&need_blocks=1"
                        + "&lang="
                        + getLocale()
                        + "&device_id="
                        + DeviceIdProvider.d(AndroidUtils.getGlobalContext())
                        + "&url="
                        + sectionUrl)
                .a("Accept-Encoding", "gzip")
                .a("Authorization", "Bearer " + AccountManagerUtils.getUserToken())
                .a("User-Agent", Network.l.c().a())
                .a("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                .a();
        try (Response resp = Network.b(CLIENT_API).a(request).execute()) {
            var json = new JSONObject(GzipDecompressor.decompressResponse(resp)).getJSONObject("response");
            var catalogarr = json.optJSONObject("catalog").optJSONArray("sections").optJSONObject(0);

            var title = catalogarr.optString("title");
            var id = catalogarr.optString("id");
            var url = catalogarr.optString("url");

            Log.d("VKMusic", "Added " + title + " in music sections");

            jsonArray.put(new JSONObject().put("id", id).put("title", title).put("url", url));
        } catch (JSONException | IOException e) {
            Log.d("VTLMusic", "Error: " + e.getMessage());
        }
    }
}
