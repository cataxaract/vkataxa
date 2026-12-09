// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.bulk;

import android.content.Context;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.AppBarLayout;
import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Playlist;
import com.vk.music.common.MusicPlaybackLaunchContext;
import com.vk.music.player.PlayerTrack;
import com.vk.music.playlist.modern.MusicPlaylistContract4;
import com.vk.music.playlist.modern.adapters.MusicPlaylistScreenAdapter;
import com.vk.music.ui.common.MusicActionBtnViewHolder;
import com.vtosters.lite.R;
import com.vtosters.lite.audio.player.Player;
import com.vtosters.lite.audio.player.SmartShuffleQueueBridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.WeakHashMap;

import ru.vtosters.hooks.other.ThemesUtils;
import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.music.smart.SmartShuffleController;
import ru.vtosters.lite.music.smart.SmartShuffleController.Mode;
import ru.vtosters.lite.utils.AccountManagerUtils;
import ru.vtosters.lite.utils.AndroidUtils;

final class PlaylistSmartShuffle {
    private static final String TAG = "PlaylistSmartShuffle";
    private static final int CONTROL_ID = View.generateViewId();
    private static final int LOCAL_SHUFFLE_ID = View.generateViewId();
    private static final int MAX_CHECKS = 24;
    private static final WeakHashMap<RecyclerView, Selection> SELECTIONS = new WeakHashMap<>();
    private static final WeakHashMap<View, Integer> SHUFFLE_ROW_HEIGHTS = new WeakHashMap<>();

    private PlaylistSmartShuffle() {
    }

    static void bind(RecyclerView list, MusicPlaylistScreenAdapter adapter, MusicPlaylistContract4 presenter, View screen) {
        Playlist playlist = presenter == null ? null : presenter.e();
        boolean local = playlist != null && ("cache".equals(playlist.Q) || "cacheAlbum".equals(playlist.Q));
        List<MusicTrack> tracks = local ? presenter.a().L() : null;
        boolean localActionsBound = bindLocalActions(screen, presenter, tracks != null && !tracks.isEmpty());
        boolean enabled = !local && playlist != null && FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE);
        Selection selection = enabled ? selectionFor(list, playlist.v1()) : null;
        for (int i = 0; i < list.getChildCount(); i++) {
            View row = list.getChildAt(i);
            View listen = row.findViewById(R.id.playlist_listen_btn);
            if (listen != null && listen.getParent() instanceof ConstraintLayout) {
                bindControl(list, adapter, selection, listen, (ConstraintLayout) listen.getParent());
            }
        }
        for (int i = 0; i < list.getChildCount(); i++) {
            View row = list.getChildAt(i);
            if (list.getChildViewHolder(row) instanceof MusicActionBtnViewHolder
                    && row.findViewById(R.id.music_action_btn) != null) {
                setShuffleRowHidden(row, localActionsBound || (selection != null && selection.headerBound));
            }
        }
    }

    private static boolean bindLocalActions(View screen, MusicPlaylistContract4 presenter, boolean playable) {
        View collapsing = screen == null ? null : screen.findViewById(R.id.collapsing_layout);
        if (collapsing == null || !(collapsing.getParent() instanceof LinearLayout)) {
            return false;
        }
        LinearLayout appBar = (LinearLayout) collapsing.getParent();
        LinearLayout actions = appBar.findViewById(LOCAL_SHUFFLE_ID);
        if (!playable) {
            hide(actions);
            return false;
        }
        if (actions == null) {
            Context context = appBar.getContext();
            int size = AndroidUtils.dp2px(48);
            int side = AndroidUtils.dp2px(16);
            int gap = AndroidUtils.dp2px(6);
            actions = new LinearLayout(context);
            actions.setId(LOCAL_SHUFFLE_ID);
            actions.setGravity(Gravity.CENTER_VERTICAL);
            actions.setPaddingRelative(side, 0, side, 0);

            TextView listen = new TextView(context);
            listen.setText("Слушать");
            listen.setTextSize(16);
            listen.setGravity(Gravity.CENTER);
            listen.setTextColor(ThemesUtils.getAccentColor());
            listen.setBackground(listenBackground(size));
            LinearLayout.LayoutParams listenParams = new LinearLayout.LayoutParams(0, size, 1);
            listenParams.setMarginEnd(gap);
            actions.addView(listen, listenParams);

            ModeButton shuffle = new ModeButton(context);
            shuffle.render(Mode.SHUFFLE);
            shuffle.setContentDescription("Перемешать");
            actions.addView(shuffle, new LinearLayout.LayoutParams(size, size));
            LinearLayout.LayoutParams params = appBar instanceof AppBarLayout
                    ? new AppBarLayout.c(-1, size) : new LinearLayout.LayoutParams(-1, size);
            params.topMargin = gap;
            params.bottomMargin = gap;
            appBar.addView(actions, appBar.indexOfChild(collapsing) + 1, params);
        }
        actions.setVisibility(View.VISIBLE);
        int account = AccountManagerUtils.getUserId();
        actions.getChildAt(0).setOnClickListener(v -> playLocal(presenter, account, false));
        actions.getChildAt(1).setOnClickListener(v -> playLocal(presenter, account, true));
        return true;
    }

    private static void playLocal(MusicPlaylistContract4 presenter, int account, boolean shuffle) {
        HookGuard.safe(TAG, () -> {
            List<MusicTrack> loaded = presenter.a().L();
            if (AccountManagerUtils.getUserId() != account || loaded == null || loaded.isEmpty()) {
                return;
            }
            List<MusicTrack> queue = new ArrayList<>(loaded);
            if (shuffle) {
                Collections.shuffle(queue);
            }
            presenter.r0().b(queue.get(0), queue, presenter.F());
        });
    }

    private static android.graphics.drawable.Drawable listenBackground(int size) {
        var shape = new android.graphics.drawable.GradientDrawable();
        shape.setCornerRadius(size / 2f);
        int accent = ThemesUtils.getAccentColor();
        shape.setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(accent, 40));
        return new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(androidx.core.graphics.ColorUtils.setAlphaComponent(accent, 64)), shape, null);
    }

    private static Selection selectionFor(RecyclerView list, String playlistId) {
        int account = AccountManagerUtils.getUserId();
        Selection selection = SELECTIONS.get(list);
        if (selection == null || selection.account != account || !playlistId.equals(selection.playlistId)) {
            selection = new Selection(playlistId, account);
            SELECTIONS.put(list, selection);
        }
        return selection;
    }

    private static void bindControl(RecyclerView list, MusicPlaylistScreenAdapter adapter,
                                    Selection selection, View listen, ConstraintLayout header) {
        ModeButton button = header.findViewById(CONTROL_ID);
        if (selection == null) {
            if (button != null) button.restoreActions();
            hide(button);
            return;
        }
        if (button == null) {
            // TEMP-UI(MU-17): переключатель рядом с «Слушать». Удалить после переноса в штатный layout.
            button = new ModeButton(header.getContext());
            button.setId(CONTROL_ID);
            int hitSize = AndroidUtils.dp2px(48);
            ConstraintLayout.LayoutParams params = new ConstraintLayout.LayoutParams(hitSize, hitSize);
            params.endToEnd = listen.getId();
            params.topToTop = listen.getId();
            params.bottomToBottom = listen.getId();
            header.addView(button, params);
        }
        selection.headerBound |= listen.getVisibility() == View.VISIBLE;
        button.arrangeActions(header, listen);
        button.setVisibility(listen.getVisibility());
        ModeButton control = button;
        control.render(selection.mode());
        control.setOnClickListener(v -> HookGuard.safe(TAG, () -> {
            if (!selection.isCurrent(list) || selection.launching) {
                return;
            }
            Mode mode = selection.mode();
            Mode next = mode == Mode.ORDERED ? Mode.SHUFFLE
                    : mode == Mode.SHUFFLE ? Mode.SMART : Mode.ORDERED;
            if (isPlaying(selection.playlistId)) {
                selectMode(next);
            } else {
                selection.mode = next;
            }
            control.render(selection.mode());
        }));
        listen.setOnClickListener(v -> HookGuard.safe(TAG, () -> {
            if (selection.isCurrent(list)) {
                start(list, adapter, selection, control);
            } else {
                adapter.a(R.id.playlist_listen_btn, (MusicTrack) null);
            }
        }));
    }

    private static void hide(View button) {
        if (button != null && button.getVisibility() != View.GONE) {
            button.setVisibility(View.GONE);
        }
    }

    private static void setShuffleRowHidden(View row, boolean hidden) {
        ViewGroup.LayoutParams params = row.getLayoutParams();
        if (hidden && !SHUFFLE_ROW_HEIGHTS.containsKey(row)) {
            SHUFFLE_ROW_HEIGHTS.put(row, params.height);
            params.height = 0;
            row.setLayoutParams(params);
            row.setVisibility(View.GONE);
        } else if (!hidden) {
            Integer height = SHUFFLE_ROW_HEIGHTS.remove(row);
            if (height != null) {
                params.height = height;
                row.setLayoutParams(params);
                row.setVisibility(View.VISIBLE);
            }
        }
    }

    private static void start(RecyclerView list, MusicPlaylistScreenAdapter adapter, Selection selection,
                              ModeButton button) {
        if (selection.launching) {
            return;
        }
        Mode mode = selection.mode();
        PlayerTrack current = SmartShuffleQueueBridge.current();
        String oldUuid = current == null ? null : current.v1();
        int action = mode == Mode.ORDERED ? R.id.playlist_listen_btn : R.id.music_shuffle_btn;
        adapter.a(action, (MusicTrack) null);
        selection.launching = true;
        awaitQueue(list, selection, button, oldUuid, mode, MAX_CHECKS);
    }

    private static void awaitQueue(RecyclerView list, Selection selection, ModeButton button, String oldUuid,
                                   Mode mode, int attempts) {
        list.postDelayed(() -> {
            boolean waiting = HookGuard.safe(TAG, false, () -> {
                if (!selection.isCurrent(list)) {
                    return false;
                }
                PlayerTrack current = SmartShuffleQueueBridge.current();
                if (current != null && !Objects.equals(oldUuid, current.v1()) && isPlaying(selection.playlistId)) {
                    if (mode != SmartShuffleController.get().mode()) {
                        selectMode(mode);
                    }
                    return false;
                }
                return attempts > 1;
            });
            if (waiting) {
                awaitQueue(list, selection, button, oldUuid, mode, attempts - 1);
            } else {
                selection.launching = false;
                button.render(selection.mode());
            }
        }, 250L);
    }

    private static void selectMode(Mode mode) {
        if (!SmartShuffleController.get().selectMode(mode)) {
            AndroidUtils.sendToast("Не удалось переключить режим");
        }
    }

    private static boolean isPlaying(String playlistId) {
        Player player = SmartShuffleQueueBridge.player();
        MusicPlaybackLaunchContext source = player == null ? null : player.j();
        return source != null && playlistId.equals(source.u1());
    }

    private static final class Selection {
        private final String playlistId;
        private final int account;
        private Mode mode = Mode.ORDERED;
        private boolean headerBound;
        private boolean launching;

        private Selection(String playlistId, int account) {
            this.playlistId = playlistId;
            this.account = account;
        }

        private Mode mode() {
            if (!launching && isPlaying(playlistId)) {
                mode = SmartShuffleController.get().mode();
            }
            return mode;
        }

        private boolean isCurrent(RecyclerView list) {
            return SELECTIONS.get(list) == this && list.isAttachedToWindow()
                    && account == AccountManagerUtils.getUserId()
                    && FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE);
        }
    }

    private static final class ModeButton extends FrameLayout {
        private View[] actions;
        private ConstraintLayout.LayoutParams[] original;
        private android.graphics.drawable.Drawable listenBackground;
        private int previousMinHeight;

        private void arrangeActions(ConstraintLayout header, View listen) {
            View edit = header.findViewById(R.id.playlist_unfollow_btn);
            View download = header.findViewById(R.id.playlist_download_btn);
            View secondary = header.findViewById(R.id.secondary_buttons);
            if (edit == null || download == null || secondary == null || secondary.getParent() != header
                    || edit.getVisibility() != VISIBLE || download.getVisibility() != VISIBLE) {
                restoreActions();
                return;
            }
            if (actions != null) return;
            actions = new View[]{listen, this, secondary};
            original = new ConstraintLayout.LayoutParams[actions.length];
            int gap = AndroidUtils.dp2px(6);
            int side = AndroidUtils.dp2px(16);
            int size = AndroidUtils.dp2px(48);
            previousMinHeight = header.getMinimumHeight();
            header.setMinimumHeight(Math.max(previousMinHeight, size + AndroidUtils.dp2px(12)));
            for (int i = 0; i < actions.length; i++) {
                View action = actions[i];
                original[i] = (ConstraintLayout.LayoutParams) action.getLayoutParams();
                int width = action == secondary ? 2 * size + gap : size;
                ConstraintLayout.LayoutParams p = new ConstraintLayout.LayoutParams(i == 0 ? 0 : width, size);
                p.topToTop = 0;
                p.bottomToBottom = 0;
                if (i == 0) {
                    p.startToStart = 0;
                    p.setMarginStart(side);
                }
                if (i == actions.length - 1) {
                    p.endToEnd = 0;
                    p.setMarginEnd(side);
                } else {
                    p.endToStart = actions[i + 1].getId();
                    p.setMarginEnd(gap);
                }
                action.setLayoutParams(p);
            }
            listenBackground = listen.getBackground();
            listen.setBackground(listenBackground(size));
        }

        private void restoreActions() {
            if (actions == null) return;
            ((View) actions[0].getParent()).setMinimumHeight(previousMinHeight);
            actions[0].setBackground(listenBackground);
            for (int i = 0; i < actions.length; i++) actions[i].setLayoutParams(original[i]);
            actions = null;
            original = null;
            listenBackground = null;
        }
        private final ImageView icon;
        private final TextView star;
        private Mode rendered;

        private ModeButton(Context context) {
            super(context);
            setFocusable(true);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            icon = new ImageView(context);
            icon.setImageResource(R.drawable.ic_shuffle_24);
            icon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            int size = AndroidUtils.dp2px(24);
            addView(icon, new LayoutParams(size, size, Gravity.CENTER));
            star = new TextView(context);
            star.setText("✦");
            star.setTextSize(12);
            star.setIncludeFontPadding(false);
            star.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            LayoutParams badge = new LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
            badge.topMargin = AndroidUtils.dp2px(5);
            badge.setMarginEnd(AndroidUtils.dp2px(3));
            addView(star, badge);
        }

        private void render(Mode mode) {
            if (rendered == mode) {
                return;
            }
            rendered = mode;
            int color = mode == Mode.ORDERED ? ThemesUtils.getSTextAttr() : ThemesUtils.getAccentColor();
            icon.setImageTintList(ColorStateList.valueOf(color));
            star.setTextColor(color);
            star.setVisibility(mode == Mode.SMART ? VISIBLE : GONE);
            setContentDescription(mode == Mode.ORDERED ? "Без перемешивания"
                    : mode == Mode.SHUFFLE ? "Обычное перемешивание" : Mode.SMART.label);
        }

        @Override
        public CharSequence getAccessibilityClassName() {
            return android.widget.Button.class.getName();
        }
    }
}
