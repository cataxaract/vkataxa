// SPDX-License-Identifier: MIT
package ru.vtosters.hooks.music;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.view.View;
import android.view.ViewTreeObserver;

import androidx.recyclerview.widget.RecyclerView;

import com.vk.music.player.PlayerTrack;
import com.vk.music.ui.common.MusicViewHolder;
import com.vk.music.ui.track.adapters.MusicPlayerTrackListAdapter;
import com.vtosters.lite.R;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

import ru.vtosters.hooks.other.ThemesUtils;
import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.music.smart.SmartShuffleController;
import ru.vtosters.lite.utils.AndroidUtils;

final class SmartShuffleRecommendationHook {
    private static final String TAG = "SmartShuffleMarks";
    private static final String LABEL = "Рекомендация умного перемешивания";
    // PlaylistHolder uses this ID for the RecyclerView backed by MusicPlayerTrackListAdapter.
    private static final int QUEUE_ID = 2131364677;
    private static final Set<View> WATCHING = Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<RecyclerView> INSTALLED = Collections.newSetFromMap(new WeakHashMap<>());

    private SmartShuffleRecommendationHook() {
    }

    static void watch(View decor) {
        HookGuard.safe(TAG, () -> {
            if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE)
                    || !WATCHING.add(decor)) {
                return;
            }
            ViewTreeObserver.OnGlobalLayoutListener listener = new ViewTreeObserver.OnGlobalLayoutListener() {
                @Override
                public void onGlobalLayout() {
                    if (HookGuard.safe(TAG, false, () -> attach(decor))) {
                        decor.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        WATCHING.remove(decor);
                    }
                }
            };
            decor.getViewTreeObserver().addOnGlobalLayoutListener(listener);
            decor.post(listener::onGlobalLayout);
        });
    }

    private static boolean attach(View decor) {
        View view = decor.findViewById(QUEUE_ID);
        if (!(view instanceof RecyclerView)) {
            return false;
        }
        RecyclerView queue = (RecyclerView) view;
        if (!(queue.getAdapter() instanceof MusicPlayerTrackListAdapter)) {
            return false;
        }
        if (!INSTALLED.add(queue)) {
            return true;
        }
        // TEMP-UI(MU-17): отличаем рекомендации в штатной очереди до обновления её строк.
        queue.addItemDecoration(new RecommendationBadge());
        queue.getViewTreeObserver().addOnPreDrawListener(() -> {
            HookGuard.safe(TAG, () -> updateAccessibility(queue));
            return true;
        });
        return true;
    }

    private static boolean isMarked(RecyclerView queue, View row) {
        RecyclerView.ViewHolder holder = queue.getChildViewHolder(row);
        if (!(holder instanceof MusicViewHolder<?>)
                || queue.getChildAdapterPosition(row) == RecyclerView.NO_POSITION) {
            return false;
        }
        Object track = ((MusicViewHolder<?>) holder).d0();
        return track instanceof PlayerTrack
                && SmartShuffleController.get().isRecommendation(((PlayerTrack) track).v1());
    }

    private static void updateAccessibility(RecyclerView queue) {
        if (Build.VERSION.SDK_INT < 30 || !queue.isShown()) {
            return;
        }
        boolean enabled = FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE);
        for (int i = 0; i < queue.getChildCount(); i++) {
            View row = queue.getChildAt(i);
            View title = row.findViewById(R.id.audio_title);
            View label = title == null ? row : title;
            CharSequence state = label.getStateDescription();
            if (enabled && isMarked(queue, row)) {
                if (state == null) {
                    label.setStateDescription(LABEL);
                }
            } else if (state != null && LABEL.contentEquals(state)) {
                label.setStateDescription(null);
            }
        }
    }

    private static final class RecommendationBadge extends RecyclerView.ItemDecoration {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int radius = AndroidUtils.dp2px(9);
        private final int inset = AndroidUtils.dp2px(11);

        private RecommendationBadge() {
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            paint.setTextSize(AndroidUtils.dp2px(14));
        }

        @Override
        public void onDrawOver(Canvas canvas, RecyclerView queue, RecyclerView.State state) {
            if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE)) {
                return;
            }
            HookGuard.safe(TAG, () -> {
                for (int i = 0; i < queue.getChildCount(); i++) {
                    View row = queue.getChildAt(i);
                    if (!isMarked(queue, row)) {
                        continue;
                    }
                    float x = queue.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL
                            ? row.getX() + row.getWidth() - inset : row.getX() + inset;
                    float y = row.getY() + inset;
                    paint.setColor(ThemesUtils.getBackgroundContent());
                    canvas.drawCircle(x, y, radius, paint);
                    paint.setColor(ThemesUtils.getTextAttr());
                    canvas.drawText("✦", x, y - (paint.ascent() + paint.descent()) / 2f, paint);
                }
            });
        }
    }
}
