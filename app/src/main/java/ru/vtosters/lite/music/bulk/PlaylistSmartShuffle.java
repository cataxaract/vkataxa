// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.bulk;

import android.view.MenuItem;
import android.view.View;

import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.RecyclerView;

import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Playlist;
import com.vk.lists.PaginatedRecyclerAdapter;
import com.vk.music.player.PlayerTrack;
import com.vk.music.common.MusicPlaybackLaunchContext;
import com.vk.music.playlist.modern.adapters.MusicPlaylistScreenAdapter;
import com.vtosters.lite.audio.player.SmartShuffleQueueBridge;
import com.vtosters.lite.audio.player.Player;

import java.util.Objects;

import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.music.smart.SmartShuffleController;
import ru.vtosters.lite.utils.AccountManagerUtils;
import ru.vtosters.lite.utils.AndroidUtils;

final class PlaylistSmartShuffle {
    private static final String TAG = "PlaylistSmartShuffle";
    private static final int MENU_ID = View.generateViewId();
    // MusicPlaylistScreenAdapter creates the native “Перемешать все” holder with this action.
    private static final int SHUFFLE_ALL_ACTION = 2131364021;
    private static final int MAX_CHECKS = 24;

    private PlaylistSmartShuffle() {
    }

    static void install(Toolbar toolbar, RecyclerView list) {
        boolean enabled = FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE)
                && playlistAdapter(list) != null;
        MenuItem action = toolbar.getMenu().findItem(MENU_ID);
        if (action == null && enabled) {
            // TEMP-UI(MU-17): действие на штатной панели плейлиста. Удалить после переноса в её layout.
            action = toolbar.getMenu().add(0, MENU_ID, 0, "Умное перемешивание");
            action.setIcon(2131232623);
            action.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        }
        if (action != null) {
            if (action.isVisible() != enabled) {
                action.setVisible(enabled);
            }
            MenuItem entry = action;
            action.setOnMenuItemClickListener(item -> HookGuard.safe(TAG, true, () -> {
                start(list, entry);
                return true;
            }));
        }
    }

    private static void start(RecyclerView list, MenuItem entry) {
        MusicPlaylistScreenAdapter adapter = playlistAdapter(list);
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE)
                || !list.isShown() || adapter == null) {
            return;
        }
        Playlist playlist = playlist(adapter);
        if (playlist == null) {
            AndroidUtils.sendToast("Плейлист ещё загружается");
            return;
        }
        String playlistId = playlist.v1();
        int account = AccountManagerUtils.getUserId();
        PlayerTrack current = SmartShuffleQueueBridge.current();
        String oldUuid = current == null ? null : current.v1();
        SmartShuffleController.get().deactivate();
        adapter.a(SHUFFLE_ALL_ACTION, (MusicTrack) null);
        entry.setEnabled(false);
        awaitQueue(list, adapter, entry, playlistId, oldUuid, account, MAX_CHECKS);
    }

    private static void awaitQueue(RecyclerView list, MusicPlaylistScreenAdapter adapter, MenuItem entry,
                                   String playlistId, String oldUuid, int account, int attempts) {
        list.postDelayed(() -> {
            boolean waiting = HookGuard.safe(TAG, false, () -> {
                if (!list.isShown() || playlistAdapter(list) != adapter || account != AccountManagerUtils.getUserId()) {
                    return false;
                }
                PlayerTrack current = SmartShuffleQueueBridge.current();
                Player player = SmartShuffleQueueBridge.player();
                MusicPlaybackLaunchContext source = player == null ? null : player.j();
                if (current != null && !Objects.equals(oldUuid, current.v1()) && source != null
                        && Objects.equals(playlistId, source.u1())) {
                    AndroidUtils.sendToast(SmartShuffleController.get().selectMode(SmartShuffleController.Mode.SMART)
                            ? "Умное перемешивание включено" : "Не удалось включить умное перемешивание");
                    return false;
                }
                if (attempts == 1) {
                    AndroidUtils.sendToast("Не удалось запустить умное перемешивание плейлиста");
                    return false;
                }
                return true;
            });
            if (waiting) {
                awaitQueue(list, adapter, entry, playlistId, oldUuid, account, attempts - 1);
            } else {
                entry.setEnabled(true);
            }
        }, 250L);
    }

    private static MusicPlaylistScreenAdapter playlistAdapter(RecyclerView list) {
        RecyclerView.Adapter<?> adapter = list.getAdapter();
        if (adapter instanceof PaginatedRecyclerAdapter<?>) {
            adapter = ((PaginatedRecyclerAdapter<?>) adapter).a;
        }
        return adapter instanceof MusicPlaylistScreenAdapter ? (MusicPlaylistScreenAdapter) adapter : null;
    }

    private static Playlist playlist(MusicPlaylistScreenAdapter adapter) {
        return HookGuard.safe(TAG, null, () -> {
            try {
                // Kotlin's synthetic accessor is public in bytecode, but unavailable to javac.
                Object accessor = MusicPlaylistScreenAdapter.class
                        .getMethod("c", MusicPlaylistScreenAdapter.class).invoke(null, adapter);
                Object value = accessor == null ? null
                        : Class.forName("kotlin.jvm.b.Functions").getMethod("invoke").invoke(accessor);
                return value instanceof Playlist ? (Playlist) value : null;
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("Playlist accessor unavailable", error);
            }
        });
    }
}
