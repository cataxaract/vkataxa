// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.bulk;

import android.app.Activity;
import android.view.View;

import androidx.recyclerview.widget.RecyclerView;

import com.vk.core.dialogs.alert.VkAlertDialog;
import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Playlist;
import com.vk.lists.PaginatedRecyclerAdapter;
import com.vk.music.bottomsheets.a.MusicAction;
import com.vk.music.bottomsheets.track.MusicTrackBottomSheet;
import com.vk.music.bottomsheets.track.MusicTrackBottomSheetModel1;
import com.vk.music.bottomsheets.track.d.MusicTrackBottomSheetActionsFactory;
import com.vk.music.common.BoomModel;
import com.vk.music.l.ModernMusicTrackModel;
import com.vk.music.playlist.modern.MusicPlaylistContract4;
import com.vk.music.playlist.modern.MusicPlaylistFragment;
import com.vk.music.playlist.modern.adapters.MusicPlaylistScreenAdapter;
import com.vtosters.lite.R;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.music.repository.MusicBulkService;
import ru.vtosters.lite.utils.AccountManagerUtils;
import ru.vtosters.lite.utils.AndroidUtils;

final class PlaylistTrackActions {
    private static final String TAG = "PlaylistTrackActions";
    private static final int REMOVE = View.generateViewId();
    private static final Set<View> BOUND = Collections.newSetFromMap(new WeakHashMap<>());

    private PlaylistTrackActions() {
    }

    static MusicPlaylistScreenAdapter adapter(RecyclerView list) {
        RecyclerView.Adapter<?> adapter = list.getAdapter();
        if (adapter instanceof PaginatedRecyclerAdapter<?>) {
            adapter = ((PaginatedRecyclerAdapter<?>) adapter).a;
        }
        return adapter instanceof MusicPlaylistScreenAdapter ? (MusicPlaylistScreenAdapter) adapter : null;
    }

    static MusicPlaylistFragment fragment(RecyclerView list) {
        return fragment(adapter(list));
    }

    static MusicPlaylistFragment fragment(MusicPlaylistScreenAdapter adapter) {
        Object listener = adapter == null ? null : field(MusicPlaylistScreenAdapter.class, "O", adapter);
        return listener instanceof MusicPlaylistFragment ? (MusicPlaylistFragment) listener : null;
    }

    static Playlist playlist(MusicPlaylistFragment fragment) {
        MusicPlaylistContract4 presenter = fragment == null ? null : fragment.getPresenter();
        return presenter == null ? null : presenter.e();
    }

    static boolean canRemove(Playlist playlist) {
        int account = AccountManagerUtils.getUserId();
        return FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_PLAYLIST_REMOVE_ITEM)
                && account > 0 && playlist != null && playlist.b == account && playlist.a > 0 && !playlist.D;
    }

    static void bindRow(RecyclerView list, View row, MusicPlaylistFragment fragment) {
        View more = row.findViewById(R.id.audio_menu);
        if (more == null || !canRemove(playlist(fragment)) || !BOUND.add(more)) {
            return;
        }
        // TEMP-UI(UI-MU-08): дополнение штатного меню трека действием текущего плейлиста.
        more.setOnClickListener(v -> HookGuard.safe(TAG, () -> {
            MusicTrack track = MusicTrackResolver.trackAt(list, list.getChildAdapterPosition(row));
            if (track != null && !HookGuard.safe(TAG, false, () -> showRowMenu(fragment, track))) {
                fragment.a(R.id.audio_menu, track);
            }
        }));
    }

    private static boolean showRowMenu(MusicPlaylistFragment fragment, MusicTrack track) {
        Activity activity = fragment.getActivity();
        MusicPlaylistContract4 presenter = fragment.getPresenter();
        Playlist playlist = playlist(fragment);
        if (activity == null || presenter == null || !canRemove(playlist) || track.D1()) {
            return false;
        }
        ModernMusicTrackModel trackModel = (ModernMusicTrackModel) field(MusicPlaylistFragment.class, "R", fragment);
        BoomModel boom = (BoomModel) field(MusicPlaylistFragment.class, "Q", fragment);
        MusicTrackBottomSheet<MusicTrack> sheet = new MusicTrackBottomSheet<>(
                presenter.F(), trackModel, boom, presenter.r0(), track);
        MusicTrackBottomSheetActionsFactory original = (MusicTrackBottomSheetActionsFactory)
                field(MusicTrackBottomSheet.class, "b", sheet);
        setActionsFactory(sheet, new MusicTrackBottomSheetActionsFactory() {
            @Override
            public List<MusicAction> a(MusicTrack item) {
                return original.a(item);
            }

            @Override
            public List<MusicAction> a(MusicTrack item, MusicTrackBottomSheetModel1<?> model) {
                List<MusicAction> actions = new ArrayList<>(original.a(item, model));
                actions.removeIf(action -> action.f() == R.string.music_remove_from_playlist);
                actions.add(new MusicAction(REMOVE, R.drawable.ic_delete_24, R.string.music_remove_from_playlist,
                        R.color.caption_gray, R.string.accessibility_remove_from_playlist, false));
                return actions;
            }
        });
        sheet.a(playlist).a(activity, new MusicAction.a<MusicTrack>() {
            @Override
            public void a(MusicTrack item) {
            }

            @Override
            public boolean a(MusicAction action, MusicTrack item) {
                if (action.a() != REMOVE) {
                    return false;
                }
                HookGuard.safe(TAG, () -> confirm(fragment, playlist, Collections.singletonList(item), () -> {}));
                return true;
            }
        });
        return true;
    }

    static void confirm(MusicPlaylistFragment fragment, Playlist target, List<MusicTrack> tracks, Runnable accepted) {
        Activity activity = fragment.getActivity();
        int account = AccountManagerUtils.getUserId();
        if (activity == null || !canRemove(target) || tracks.isEmpty()) {
            return;
        }
        new VkAlertDialog.Builder(activity)
                .setTitle(R.string.music_remove_from_playlist)
                .setMessage(tracks.size() == 1 ? "Убрать выбранный трек из этого плейлиста?"
                        : "Убрать выбранные треки из этого плейлиста? Выбрано: " + tracks.size())
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Убрать", (dialog, which) -> HookGuard.safe(TAG, () -> {
                    Playlist current = playlist(fragment);
                    if (account != AccountManagerUtils.getUserId() || !canRemove(current)
                            || !target.v1().equals(current.v1())) {
                        AndroidUtils.sendToast("Плейлист или аккаунт изменился");
                        return;
                    }
                    boolean started = MusicBulkController.runJob(activity, tracks,
                            MusicBulkService.Action.REMOVE_FROM_PLAYLIST, target.v1(), () -> {
                                Playlist visible = playlist(fragment);
                                if (fragment.getView() != null && account == AccountManagerUtils.getUserId()
                                        && visible != null && target.v1().equals(visible.v1())) {
                                    fragment.H0();
                                }
                            });
                    if (started) {
                        accepted.run();
                    }
                }))
                .show();
    }

    private static Object field(Class<?> owner, String name, Object instance) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(instance);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Playlist UI accessor unavailable", error);
        }
    }

    private static void setActionsFactory(MusicTrackBottomSheet<?> sheet, MusicTrackBottomSheetActionsFactory factory) {
        try {
            Field field = MusicTrackBottomSheet.class.getDeclaredField("b");
            field.setAccessible(true);
            field.set(sheet, factory);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Track menu actions unavailable", error);
        }
    }
}
