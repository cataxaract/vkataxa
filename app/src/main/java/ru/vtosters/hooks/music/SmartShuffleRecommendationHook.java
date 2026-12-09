// SPDX-License-Identifier: MIT
package ru.vtosters.hooks.music;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.Rect;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;

import com.vk.music.player.PlayerTrack;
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
    private static final String LABEL = "Новое · рекомендация";
    private static final String PLANNED = "Здесь появится новый трек";
    // PlaylistHolder uses this ID for the RecyclerView backed by MusicPlayerTrackListAdapter.
    private static final int QUEUE_ID = 2131364677;
    private static final Set<View> WATCHING = Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<RecyclerView> INSTALLED = Collections.newSetFromMap(new WeakHashMap<>());
    private static final WeakHashMap<View, LegacyDescription> LEGACY_DESCRIPTIONS = new WeakHashMap<>();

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
        RecommendationBadge badge = new RecommendationBadge();
        queue.addItemDecoration(badge);
        Runnable refresh = () -> {
            queue.removeCallbacks(badge.redraw);
            queue.post(badge.redraw);
        };
        badge.redraw = () -> {
            if (queue.isAttachedToWindow()) {
                queue.invalidateItemDecorations();
                queue.invalidate();
            }
        };
        SmartShuffleController.get().setMarksListener(refresh);
        queue.getViewTreeObserver().addOnPreDrawListener(() -> {
            if (queue.isShown()) {
                SmartShuffleController.get().setMarksListener(refresh);
                HookGuard.safe(TAG, () -> updateAccessibility(queue));
            }
            return true;
        });
        return true;
    }

    private static String uuid(RecyclerView queue, View row) {
        if (!(queue.getAdapter() instanceof MusicPlayerTrackListAdapter)) return null;
        int position = queue.getChildAdapterPosition(row);
        var tracks = ((MusicPlayerTrackListAdapter) queue.getAdapter()).f();
        if (position < 0 || position >= tracks.size()) return null;
        PlayerTrack track = tracks.get(position);
        return track == null ? null : track.v1();
    }

    private static void updateAccessibility(RecyclerView queue) {
        SmartShuffleController controller = SmartShuffleController.get();
        boolean enabled = FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE);
        Set<String> planned = controller.plannedRecommendationAnchors();
        for (int i = 0; i < queue.getChildCount(); i++) {
            View row = queue.getChildAt(i);
            String uuid = enabled ? uuid(queue, row) : null;
            String label = controller.isRecommendation(uuid) ? LABEL
                    : uuid != null && planned.contains(uuid) ? PLANNED : null;
            updateTitleDescription(row, label);
        }
    }

    private static void updateTitleDescription(View row, String label) {
        View view = row.findViewById(R.id.audio_title);
        if (!(view instanceof TextView)) return;
        TextView title = (TextView) view;
        CharSequence description = title.getContentDescription();
        LegacyDescription previous = LEGACY_DESCRIPTIONS.get(title);
        boolean ownsDescription = previous != null && TextUtils.equals(description, previous.marked);
        CharSequence original = ownsDescription ? previous.original : description;
        if (label != null) {
            CharSequence text = TextUtils.isEmpty(original) ? title.getText() : original;
            String marked = text + ". " + label;
            if (!TextUtils.equals(description, marked)) {
                title.setContentDescription(marked);
                LEGACY_DESCRIPTIONS.put(title, new LegacyDescription(original, marked));
            }
        } else if (previous != null) {
            if (ownsDescription) title.setContentDescription(original);
            LEGACY_DESCRIPTIONS.remove(title);
        }
    }

    private static final class LegacyDescription {
        private final CharSequence original;
        private final String marked;

        LegacyDescription(CharSequence original, String marked) {
            this.original = original;
            this.marked = marked;
        }
    }

    private static final class RecommendationBadge extends RecyclerView.ItemDecoration {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Rect artworkBounds = new Rect();
        private final int inset = AndroidUtils.dp2px(16);
        private final int plannedHeight = AndroidUtils.dp2px(28);
        private final int badgeHeight = AndroidUtils.dp2px(17);
        private Runnable redraw;

        private RecommendationBadge() {
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            paint.setTextSize(AndroidUtils.dp2px(11));
        }

        @Override
        public void getItemOffsets(Rect offsets, View row, RecyclerView queue, RecyclerView.State state) {
            String id = uuid(queue, row);
            if (id != null && SmartShuffleController.get().plannedRecommendationAnchors().contains(id)) {
                offsets.bottom = plannedHeight;
            }
        }

        @Override
        public void onDrawOver(Canvas canvas, RecyclerView queue, RecyclerView.State state) {
            if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE)) return;
            HookGuard.safe(TAG, () -> {
                SmartShuffleController controller = SmartShuffleController.get();
                Set<String> planned = controller.plannedRecommendationAnchors();
                boolean rtl = queue.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
                for (int i = 0; i < queue.getChildCount(); i++) {
                    View row = queue.getChildAt(i);
                    String uuid = uuid(queue, row);
                    if (controller.isRecommendation(uuid)) {
                        drawTrackBadge(canvas, row);
                    } else if (uuid != null && planned.contains(uuid)) {
                        float left = row.getX() + inset;
                        float right = row.getX() + row.getWidth() - inset;
                        float top = row.getY() + row.getHeight();
                        paint.setColor(ThemesUtils.getBackgroundContent());
                        canvas.drawRect(left, top, right, top + plannedHeight, paint);
                        paint.setColor(ThemesUtils.getAccentColor());
                        paint.setTextAlign(rtl ? Paint.Align.RIGHT : Paint.Align.LEFT);
                        canvas.drawText("✦  " + PLANNED, rtl ? right : left, baseline(top, plannedHeight), paint);
                    }
                }
            });
        }

        private void drawTrackBadge(Canvas canvas, View row) {
            View artwork = row.findViewById(R.id.audio_image);
            if (artwork == null || !(row instanceof ViewGroup)) return;
            artworkBounds.set(0, 0, artwork.getWidth(), artwork.getHeight());
            ((ViewGroup) row).offsetDescendantRectToMyCoords(artwork, artworkBounds);
            float left = row.getX() + artworkBounds.left;
            float right = row.getX() + artworkBounds.right;
            float bottom = row.getY() + artworkBounds.bottom;
            float top = bottom - badgeHeight;
            paint.setColor(ThemesUtils.getBackgroundContent());
            canvas.drawRoundRect(left, top, right, bottom, AndroidUtils.dp2px(4), AndroidUtils.dp2px(4), paint);
            paint.setColor(ThemesUtils.getAccentColor());
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("✦ Новое", (left + right) / 2f, baseline(top, badgeHeight), paint);
        }

        private float baseline(float top, int height) {
            return top + (height - paint.ascent() - paint.descent()) / 2f;
        }
    }
}
