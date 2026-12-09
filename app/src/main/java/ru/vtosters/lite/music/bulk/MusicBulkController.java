// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.bulk;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

import androidx.appcompat.app.AlertDialog;
import androidx.recyclerview.widget.RecyclerView;

import com.vk.api.audio.AudioGetPlaylists;
import com.vk.api.base.ApiCallback;
import com.vk.api.sdk.exceptions.VKApiExecutionException;
import com.vk.core.dialogs.alert.VkAlertDialog;
import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Playlist;
import com.vk.dto.music.UserPlaylists;
import com.vk.music.playlist.modern.MusicPlaylistFragment;
import com.vk.music.playlist.modern.adapters.MusicPlaylistScreenAdapter;
import com.vtosters.lite.R;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import ru.vtosters.lite.concurrent.VTExecutors;
import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.core.log.VtLog;
import ru.vtosters.lite.music.repository.MusicBulkService;
import ru.vtosters.lite.music.repository.MusicRepositoryImpl;
import ru.vtosters.lite.utils.AccountManagerUtils;
import ru.vtosters.lite.utils.AndroidUtils;

/**
 * TEMP-UI(MU-02): selection stays on the music list; the action panel is a
 * normal dialog and the running queue has its own progress dialog. Remove after the redesign.
 */
public final class MusicBulkController {

    private static final String TAG = "MusicBulk";
    public static final int PLAYLIST_SELECT_ACTION_ID = View.generateViewId();

    private static final Set<RecyclerView> PLAYLISTS = Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<RecyclerView> INSTALLED =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> LISTENING =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> SCAN_SCHEDULED =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> ROWS =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private MusicBulkController() {
    }

    public static void onActivityResumed(Activity activity) {
        if (activity == null) {
            return;
        }
        View decor = activity.getWindow().getDecorView();
        synchronized (LISTENING) {
            if (!LISTENING.add(decor)) {
                return;
            }
        }

        decor.getViewTreeObserver().addOnGlobalLayoutListener(
                new ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        HookGuard.safe(TAG, () -> bindPlaylistShuffle(decor));
                        scheduleScan(decor);
                    }
                });
        scheduleScan(decor);
    }

    private static void bindPlaylistShuffle(View decor) {
        View view = decor.findViewById(R.id.music_playlist_content_list);
        if (!(view instanceof RecyclerView) || !view.isShown()) {
            return;
        }
        RecyclerView list = (RecyclerView) view;
        MusicPlaylistScreenAdapter adapter = PlaylistTrackActions.adapter(list);
        MusicPlaylistFragment fragment = PlaylistTrackActions.fragment(adapter);
        if (fragment != null) {
            PlaylistSmartShuffle.bind(list, adapter, fragment.getPresenter(), fragment.getView());
        }
    }

    private static void scheduleScan(View decor) {
        synchronized (SCAN_SCHEDULED) {
            if (!SCAN_SCHEDULED.add(decor)) {
                return;
            }
        }
        decor.postDelayed(() -> {
            synchronized (SCAN_SCHEDULED) {
                SCAN_SCHEDULED.remove(decor);
            }
            scan(decor);
        }, 300L);
    }

    private static void scan(View view) {
        if (!(view instanceof ViewGroup)) {
            return;
        }
        ViewGroup group = (ViewGroup) view;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof RecyclerView) {
                install((RecyclerView) child);
            }
            scan(child);
        }
    }

    private static void install(RecyclerView recyclerView) {
        boolean playlist = recyclerView.getId() == R.id.music_playlist_content_list
                && PlaylistTrackActions.adapter(recyclerView) != null;
        if (playlist && recyclerView.isShown()) {
            HookGuard.safe(TAG, () -> bindPlaylist(recyclerView));
        }
        if (!playlist && !FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_BULK)) {
            return;
        }
        if (INSTALLED.add(recyclerView)) {
            recyclerView.addOnChildAttachStateChangeListener(
                    new RecyclerView.OnChildAttachStateChangeListener() {
                        @Override
                        public void onChildViewAttachedToWindow(View view) {
                            HookGuard.safe(TAG, () -> installRow(view, playlist));
                        }

                        @Override
                        public void onChildViewDetachedFromWindow(View view) {
                        }
                    });
        }
        for (int i = 0; i < recyclerView.getChildCount(); i++) {
            View row = recyclerView.getChildAt(i);
            HookGuard.safe(TAG, () -> installRow(row, playlist));
        }
    }

    private static void bindPlaylist(RecyclerView list) {
        MusicPlaylistScreenAdapter adapter = PlaylistTrackActions.adapter(list);
        MusicPlaylistFragment fragment = PlaylistTrackActions.fragment(adapter);
        if (fragment == null) {
            return;
        }
        PLAYLISTS.add(list);
        if (FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_PLAYLIST_REMOVE_ITEM)) {
            for (int i = 0; i < list.getChildCount(); i++) {
                PlaylistTrackActions.bindRow(list, list.getChildAt(i), fragment);
            }
        }
    }

    public static boolean canSelectFromMenu(Playlist playlist) {
        return selectionList(playlist) != null;
    }

    public static boolean selectFromMenu(Playlist playlist) {
        RecyclerView list = selectionList(playlist);
        if (list == null) {
            return false;
        }
        list.post(() -> HookGuard.safe(TAG, () -> {
            Activity activity = findActivity(list.getContext());
            if (activity != null && list.isShown() && !openSelection(activity, list, RecyclerView.NO_POSITION)) {
                AndroidUtils.sendToast("Нет доступных треков для выбора");
            }
        }));
        return true;
    }

    private static RecyclerView selectionList(Playlist playlist) {
        if (playlist == null || !FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_BULK)) {
            return null;
        }
        for (RecyclerView list : PLAYLISTS) {
            if (list.isAttachedToWindow() && list.isShown()) {
                Playlist visible = PlaylistTrackActions.playlist(PlaylistTrackActions.fragment(list));
                if (visible != null && playlist.v1().equals(visible.v1())) {
                    return list;
                }
            }
        }
        return null;
    }

    private static void installRow(View row, boolean playlist) {
        if (row == null) {
            return;
        }
        View title = row.findViewById(R.id.audio_title);
        if (title == null) {
            return;
        }

        RecyclerView owner = closestRecyclerView(title);
        if (owner == null) {
            return;
        }

        View ownerRow = title;
        android.view.ViewParent parent = title.getParent();
        while (parent instanceof View && parent != owner) {
            ownerRow = (View) parent;
            parent = parent.getParent();
        }
        if (parent != owner) {
            return;
        }
        final View targetRow = ownerRow;
        if (!ROWS.add(targetRow)) {
            return;
        }

        View.OnLongClickListener listener = view -> {
            if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_BULK)) {
                return false;
            }
            Activity activity = findActivity(view.getContext());
            if (activity == null) {
                return false;
            }
            int position = owner.getChildAdapterPosition(targetRow);
            return HookGuard.safe(TAG, false, () -> openSelection(activity, owner, position));
        };

        View current = title;
        while (current != null) {
            current.setOnLongClickListener(listener);
            if (playlist && !current.hasOnClickListeners()) {
                current.setOnClickListener(view -> HookGuard.safe(TAG, () -> {
                    MusicPlaylistFragment fragment = PlaylistTrackActions.fragment(owner);
                    MusicTrack track = MusicTrackResolver.trackAt(owner, owner.getChildAdapterPosition(targetRow));
                    if (fragment != null && track != null) {
                        // The default playlist action plays this track in the current playlist.
                        fragment.a(View.NO_ID, track);
                    }
                }));
            }
            if (current == targetRow) {
                break;
            }
            android.view.ViewParent next = current.getParent();
            current = next instanceof View ? (View) next : null;
        }
    }

    private static RecyclerView closestRecyclerView(View view) {
        android.view.ViewParent parent = view.getParent();
        while (parent instanceof View) {
            if (parent instanceof RecyclerView) {
                return (RecyclerView) parent;
            }
            parent = parent.getParent();
        }
        return null;
    }

    private static Activity findActivity(Context context) {
        Context current = context;
        while (current instanceof ContextWrapper) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            current = ((ContextWrapper) current).getBaseContext();
        }
        return current instanceof Activity ? (Activity) current : null;
    }

    private static boolean openSelection(Activity activity, RecyclerView recyclerView, int position) {
        MusicPlaylistFragment fragment = PlaylistTrackActions.fragment(recyclerView);
        Playlist playlist = PlaylistTrackActions.playlist(fragment);
        return PlaylistTrackSelection.start(activity, recyclerView, position,
                tracks -> HookGuard.safe(TAG, () -> showActions(activity, tracks)),
                PlaylistTrackActions.canRemove(playlist)
                        ? (tracks, accepted) -> PlaylistTrackActions.confirm(fragment, playlist, tracks, accepted)
                        : null);
    }

    private static void showActions(Activity activity, List<MusicTrack> tracks) {
        new VkAlertDialog.Builder(activity)
                .setTitle("Выбрано: " + tracks.size())
                .setItems(new String[]{
                        "Добавить в плейлист",
                        "Удалить из моей музыки",
                        "Скачать",
                        "Добавить в кэш"
                }, (dialog, which) -> {
                    switch (which) {
                        case 0:
                            choosePlaylist(activity, tracks);
                            break;
                        case 1:
                            confirmRemove(activity, tracks);
                            break;
                        case 2:
                            runJob(activity, tracks, MusicBulkService.Action.DOWNLOAD, null);
                            break;
                        case 3:
                        default:
                            runJob(activity, tracks, MusicBulkService.Action.CACHE, null);
                            break;
                    }
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private static void confirmRemove(Activity activity, List<MusicTrack> tracks) {
        new VkAlertDialog.Builder(activity)
                .setTitle("Удаление из моей музыки")
                .setMessage("Удалить " + tracks.size() + " треков?")
                .setPositiveButton("Удалить", (dialog, which) ->
                        runJob(activity, tracks, MusicBulkService.Action.REMOVE_FROM_MY_MUSIC, null))
                .setNegativeButton("Отмена", null)
                .show();
    }

    private static void choosePlaylist(Activity activity, List<MusicTrack> tracks) {
        AlertDialog loading = new VkAlertDialog.Builder(activity)
                .setTitle("Плейлисты")
                .setMessage("Загрузка…")
                .setNegativeButton("Отмена", null)
                .create();
        loading.show();

        VTExecutors.getIoExecutor().execute(() -> {
            List<Playlist> playlists = new ArrayList<>();
            try {
                playlists.addAll(loadUserPlaylistsSync());
            } catch (Throwable t) {
                VtLog.w(TAG, "playlist list failed: " + t);
            }
            if (playlists.isEmpty()) {
                playlists.addAll(MusicRepositoryImpl.get().cachedPlaylistsNow());
            }

            List<Playlist> result = playlists;
            MAIN.post(() -> {
                loading.dismiss();
                if (result.isEmpty()) {
                    AndroidUtils.sendToast("Плейлисты не найдены");
                    return;
                }
                showPlaylistList(activity, result, tracks);
            });
        });
    }

    private static void showPlaylistList(Activity activity, List<Playlist> playlists, List<MusicTrack> tracks) {
        String[] titles = new String[playlists.size()];
        for (int i = 0; i < playlists.size(); i++) {
            titles[i] = playlists.get(i).g;
        }
        new VkAlertDialog.Builder(activity)
                .setTitle("Добавить в плейлист")
                .setItems(titles, (dialog, which) -> {
                    Playlist playlist = playlists.get(which);
                    runJob(activity, tracks, MusicBulkService.Action.ADD_TO_PLAYLIST, playlist.v1());
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private static List<Playlist> loadUserPlaylistsSync() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<UserPlaylists> result = new AtomicReference<>();
        AtomicReference<VKApiExecutionException> error = new AtomicReference<>();

        new AudioGetPlaylists.b(AccountManagerUtils.getUserId())
                .a()
                .a(new ApiCallback<UserPlaylists>() {
                    @Override
                    public void a(UserPlaylists value) {
                        result.set(value);
                        latch.countDown();
                    }

                    @Override
                    public void a(VKApiExecutionException e) {
                        error.set(e);
                        latch.countDown();
                    }
                })
                .a();

        if (!latch.await(20, TimeUnit.SECONDS)) {
            throw new IllegalStateException("VK API timeout");
        }
        if (error.get() != null) {
            throw error.get();
        }
        UserPlaylists value = result.get();
        return value == null ? Collections.emptyList() : value.b();
    }

    private static void runJob(Activity activity, List<MusicTrack> tracks,
                               MusicBulkService.Action action, String playlistId) {
        runJob(activity, tracks, action, playlistId, null);
    }

    static boolean runJob(Activity activity, List<MusicTrack> tracks,
                          MusicBulkService.Action action, String playlistId, Runnable refresh) {
        if (MusicBulkService.isRunning()) {
            AndroidUtils.sendToast("Массовая операция уже выполняется");
            return false;
        }

        AlertDialog progress = new VkAlertDialog.Builder(activity)
                .setTitle(titleFor(action))
                .setMessage("0 из " + tracks.size())
                .setNegativeButton("Отмена", (dialog, which) -> MusicBulkService.cancel())
                .setCancelable(false)
                .create();
        progress.show();

        boolean started = MusicBulkService.start(tracks, action, playlistId,
                new MusicBulkService.Listener() {
                    @Override
                    public void onProgress(int done, int total) {
                        progress.setMessage(done + " из " + total);
                    }

                    @Override
                    public void onFinished(int ok, int failed, boolean canceled, boolean captcha) {
                        progress.dismiss();
                        if (refresh != null) {
                            HookGuard.safe(TAG, refresh);
                        }
                        if (captcha) {
                            AndroidUtils.sendToast(
                                    "VK ограничил операцию (captcha). Остановлено: " + ok + " из " + tracks.size());
                        } else if (canceled) {
                            AndroidUtils.sendToast("Отменено: " + ok + " из " + tracks.size());
                        } else if (failed > 0) {
                            AndroidUtils.sendToast("Готово: " + ok + ", ошибок: " + failed);
                        } else {
                            AndroidUtils.sendToast("Готово: " + ok + " из " + tracks.size());
                        }
                    }
                });

        if (!started) {
            progress.dismiss();
            AndroidUtils.sendToast("Не удалось запустить операцию");
        }
        return started;
    }

    private static String titleFor(MusicBulkService.Action action) {
        switch (action) {
            case ADD_TO_PLAYLIST:
                return "Добавление в плейлист";
            case REMOVE_FROM_MY_MUSIC:
                return "Удаление из моей музыки";
            case REMOVE_FROM_PLAYLIST:
                return "Удаление из плейлиста";
            case DOWNLOAD:
                return "Скачивание";
            case CACHE:
            default:
                return "Добавление в кэш";
        }
    }
}
