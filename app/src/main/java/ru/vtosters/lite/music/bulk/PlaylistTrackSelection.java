// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.bulk;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.ActionMode;
import android.view.GestureDetector;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;

import androidx.core.view.ViewCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.vk.dto.music.MusicTrack;
import com.vtosters.lite.R;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.BiConsumer;

import ru.vtosters.hooks.other.ThemesUtils;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.utils.AndroidUtils;

final class PlaylistTrackSelection implements ActionMode.Callback, View.OnAttachStateChangeListener {
    private static final String TAG = "PlaylistTrackSelection";
    private static final Set<RecyclerView> ACTIVE = Collections.newSetFromMap(new WeakHashMap<>());
    private final RecyclerView list;
    private final Consumer<List<MusicTrack>> onContinue;
    private final BiConsumer<List<MusicTrack>, Runnable> onRemove;
    private final Map<String, MusicTrack> selected = new LinkedHashMap<>();
    private final Map<View, Integer> accessibilityActions = new LinkedHashMap<>();
    private final Paint indicator = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float halfSize = AndroidUtils.dp2px(10);
    private final float corner = AndroidUtils.dp2px(4);
    private final int background = ThemesUtils.getBackgroundContent();
    private final int accent = ThemesUtils.getAccentColor();
    private final int foreground = ThemesUtils.getTextAttr();
    private ActionMode mode;
    private MenuItem continueItem;
    private MenuItem removeItem;

    private final RecyclerView.ItemDecoration overlay = new RecyclerView.ItemDecoration() {
        @Override
        public void onDrawOver(Canvas canvas, RecyclerView parent, RecyclerView.State state) {
            HookGuard.safe(TAG, () -> {
                for (int i = 0; i < parent.getChildCount(); i++) {
                    View row = parent.getChildAt(i);
                    MusicTrack track = trackAt(row);
                    if (valid(track)) {
                        drawIndicator(canvas, row, selected.containsKey(track.y1()));
                    }
                }
            });
        }
    };

    private final RecyclerView.OnChildAttachStateChangeListener rows =
            new RecyclerView.OnChildAttachStateChangeListener() {
                @Override
                public void onChildViewAttachedToWindow(View row) {
                    HookGuard.safe(TAG, () -> bindAccessibility(row));
                }

                @Override
                public void onChildViewDetachedFromWindow(View row) {
                    clearAccessibility(row);
                }
            };

    private final RecyclerView.SimpleOnItemTouchListener taps;

    private PlaylistTrackSelection(RecyclerView list, Consumer<List<MusicTrack>> onContinue,
                                   BiConsumer<List<MusicTrack>, Runnable> onRemove) {
        this.list = list;
        this.onContinue = onContinue;
        this.onRemove = onRemove;
        GestureDetector gesture = new GestureDetector(list.getContext(),
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onSingleTapUp(MotionEvent event) {
                        View row = list.findChildViewUnder(event.getX(), event.getY());
                        return row != null && HookGuard.safe(TAG, false, () -> toggle(row));
                    }
                });
        gesture.setOnDoubleTapListener(null);
        taps = new RecyclerView.SimpleOnItemTouchListener() {
            @Override
            public boolean onInterceptTouchEvent(RecyclerView recyclerView, MotionEvent event) {
                return gesture.onTouchEvent(event);
            }
        };
    }

    static boolean start(Activity activity, RecyclerView list, int position,
                         Consumer<List<MusicTrack>> onContinue,
                         BiConsumer<List<MusicTrack>, Runnable> onRemove) {
        if (ACTIVE.contains(list)) {
            return true;
        }
        if (MusicTrackResolver.tracks(list).isEmpty()) {
            return false;
        }
        PlaylistTrackSelection selection = new PlaylistTrackSelection(list, onContinue, onRemove);
        MusicTrack first = MusicTrackResolver.trackAt(list, position);
        if (valid(first)) {
            selection.selected.put(first.y1(), first);
        }
        return activity.startActionMode(selection) != null;
    }

    @Override
    public boolean onCreateActionMode(ActionMode actionMode, Menu menu) {
        mode = actionMode;
        ACTIVE.add(list);
        if (onRemove != null) {
            removeItem = menu.add(R.string.music_remove_from_playlist).setIcon(R.drawable.ic_delete_24);
            removeItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
            removeItem.setOnMenuItemClickListener(item -> HookGuard.safe(TAG, true, () -> {
                List<MusicTrack> tracks = selectedTracks();
                if (!tracks.isEmpty()) {
                    onRemove.accept(tracks, actionMode::finish);
                }
                return true;
            }));
        }
        continueItem = menu.add("Действия");
        continueItem.setShowAsAction(onRemove == null ? MenuItem.SHOW_AS_ACTION_IF_ROOM
                : MenuItem.SHOW_AS_ACTION_NEVER);
        continueItem.setOnMenuItemClickListener(item -> HookGuard.safe(TAG, true, () -> {
            List<MusicTrack> tracks = selectedTracks();
            if (!tracks.isEmpty()) {
                actionMode.finish();
                onContinue.accept(tracks);
            }
            return true;
        }));
        menu.add("Выбрать все").setOnMenuItemClickListener(item -> HookGuard.safe(TAG, true, () -> {
            for (MusicTrack track : MusicTrackResolver.tracks(list)) {
                selected.put(track.y1(), track);
            }
            update();
            return true;
        }));
        list.addItemDecoration(overlay);
        list.addOnItemTouchListener(taps);
        list.addOnChildAttachStateChangeListener(rows);
        list.addOnAttachStateChangeListener(this);
        update();
        return true;
    }

    private List<MusicTrack> selectedTracks() {
        List<MusicTrack> tracks = new ArrayList<>();
        for (MusicTrack track : MusicTrackResolver.tracks(list)) {
            if (selected.containsKey(track.y1())) {
                tracks.add(track);
            }
        }
        return tracks;
    }

    @Override
    public boolean onPrepareActionMode(ActionMode actionMode, Menu menu) {
        return false;
    }

    @Override
    public boolean onActionItemClicked(ActionMode actionMode, MenuItem item) {
        return false;
    }

    @Override
    public void onDestroyActionMode(ActionMode actionMode) {
        mode = null;
        ACTIVE.remove(list);
        list.removeItemDecoration(overlay);
        list.removeOnItemTouchListener(taps);
        list.removeOnChildAttachStateChangeListener(rows);
        list.removeOnAttachStateChangeListener(this);
        for (View row : new ArrayList<>(accessibilityActions.keySet())) {
            clearAccessibility(row);
        }
    }

    @Override
    public void onViewAttachedToWindow(View view) {
    }

    @Override
    public void onViewDetachedFromWindow(View view) {
        if (mode != null) {
            mode.finish();
        }
    }

    private void update() {
        mode.setTitle(selected.isEmpty() ? "Выберите треки" : "Выбрано: " + selected.size());
        continueItem.setEnabled(!selected.isEmpty());
        if (removeItem != null) {
            removeItem.setEnabled(!selected.isEmpty());
        }
        for (int i = 0; i < list.getChildCount(); i++) {
            bindAccessibility(list.getChildAt(i));
        }
        list.invalidate();
    }

    private boolean toggle(View row) {
        MusicTrack track = trackAt(row);
        if (!valid(track) || mode == null) {
            return false;
        }
        if (selected.remove(track.y1()) == null) {
            selected.put(track.y1(), track);
        }
        update();
        return true;
    }

    private void bindAccessibility(View row) {
        clearAccessibility(row);
        MusicTrack track = trackAt(row);
        if (valid(track)) {
            String label = selected.containsKey(track.y1()) ? "Снять отметку" : "Выбрать трек";
            accessibilityActions.put(row, ViewCompat.addAccessibilityAction(row, label,
                    (view, arguments) -> HookGuard.safe(TAG, false, () -> toggle(row))));
        }
    }

    private void clearAccessibility(View row) {
        Integer action = accessibilityActions.remove(row);
        if (action != null) {
            ViewCompat.removeAccessibilityAction(row, action);
        }
    }

    private MusicTrack trackAt(View row) {
        return MusicTrackResolver.trackAt(list, list.getChildAdapterPosition(row));
    }

    private static boolean valid(MusicTrack track) {
        return track != null && track.y1() != null && !track.y1().isEmpty();
    }

    private void drawIndicator(Canvas canvas, View row, boolean checked) {
        float margin = AndroidUtils.dp2px(24);
        float x = list.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL
                ? row.getX() + margin : row.getX() + row.getWidth() - margin;
        float y = row.getY() + row.getHeight() / 2f;
        float backing = halfSize + AndroidUtils.dp2px(5);
        indicator.setStyle(Paint.Style.FILL);
        indicator.setColor(background);
        canvas.drawRoundRect(x - backing, y - backing, x + backing, y + backing,
                corner, corner, indicator);
        indicator.setColor(checked ? accent : foreground);
        indicator.setStyle(Paint.Style.STROKE);
        indicator.setStrokeWidth(AndroidUtils.dp2px(2));
        canvas.drawRoundRect(x - halfSize, y - halfSize, x + halfSize, y + halfSize,
                corner, corner, indicator);
        if (checked) {
            canvas.drawLine(x - halfSize / 2, y, x - halfSize / 6, y + halfSize / 3, indicator);
            canvas.drawLine(x - halfSize / 6, y + halfSize / 3,
                    x + halfSize / 2, y - halfSize / 3, indicator);
        }
    }
}
