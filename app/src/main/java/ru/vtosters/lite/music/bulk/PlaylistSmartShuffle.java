// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.bulk;

import android.content.Context;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.recyclerview.widget.RecyclerView;

import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Playlist;
import com.vk.music.common.MusicPlaybackLaunchContext;
import com.vk.music.player.PlayerTrack;
import com.vk.music.playlist.modern.adapters.MusicPlaylistScreenAdapter;
import com.vk.music.ui.common.MusicActionBtnViewHolder;
import com.vtosters.lite.R;
import com.vtosters.lite.audio.player.Player;
import com.vtosters.lite.audio.player.SmartShuffleQueueBridge;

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
    private static final int MAX_CHECKS = 24;
    private static final WeakHashMap<RecyclerView, Selection> SELECTIONS = new WeakHashMap<>();
    private static final WeakHashMap<View, Integer> SHUFFLE_ROW_HEIGHTS = new WeakHashMap<>();

    private PlaylistSmartShuffle() {
    }

    static void bind(RecyclerView list, MusicPlaylistScreenAdapter adapter, Playlist playlist) {
        boolean enabled = playlist != null && FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE);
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
                setShuffleRowHidden(row, selection != null && selection.headerBound);
            }
        }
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
        selection.headerBound = true;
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
