// SPDX-License-Identifier: MIT
package ru.vtosters.hooks.music;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.ImageView;

import androidx.appcompat.widget.TooltipCompat;
import androidx.viewpager.widget.PagerAdapter;
import androidx.viewpager.widget.ViewPager;

import com.vk.music.player.LoopMode;
import com.vtosters.lite.R;
import com.vtosters.lite.audio.player.SmartShuffleQueueBridge;

import ru.vtosters.hooks.other.ThemesUtils;
import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.music.smart.SmartShuffleController;
import ru.vtosters.lite.utils.AndroidUtils;

import java.util.WeakHashMap;
import java.util.Collections;
import java.util.Set;

public final class PlayerQueueHook {
    // AudioPlayerFragment routes this resource ID to PlayerModel.C0 (native shuffle).
    private static final int SHUFFLE_CONTROL_ID = 2131364901;
    private static final int REPEAT_CONTROL_ID = 2131364693;
    private static final WeakHashMap<View, Drawable> SMART_BADGES = new WeakHashMap<>();
    private static final Set<View> WATCHING = Collections.newSetFromMap(new WeakHashMap<>());

    private PlayerQueueHook() {
    }

    public static void onActivityResumed(Activity activity) {
        CompactMiniPlayerHook.onActivityResumed(activity);
        if (!"com.vk.music.AudioPlayerActivity".equals(activity.getClass().getName())) {
            return;
        }
        View decor = activity.getWindow().getDecorView();
        SmartShuffleRecommendationHook.watch(decor);
        Runnable bindControls = () -> HookGuard.safe("PlayerQueueHook", () -> {
            bindShuffle(activity);
            bindRepeat(activity);
            QueueDragHook.install(decor);
        });
        if (WATCHING.add(decor)) {
            decor.getViewTreeObserver().addOnGlobalLayoutListener(bindControls::run);
        }
        decor.post(bindControls);
        HookGuard.safe("PlayerQueueHook", () -> {
            if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_QUEUE_TAP)) {
                return;
            }
            View pagerView = activity.findViewById(R.id.pager);
            View queueIcon = activity.findViewById(R.id.dot3);
            if (!(pagerView instanceof ViewPager) || queueIcon == null || queueIcon.isClickable()) {
                return;
            }
            ViewPager pager = (ViewPager) pagerView;

            // TEMP-UI(UI-MU-01): нажатие на существующий значок открывает «Далее». Удалить после редизайна.
            queueIcon.setOnClickListener(view -> HookGuard.safe("PlayerQueueHook", () -> {
                PagerAdapter adapter = pager.getAdapter();
                if (adapter != null && adapter.getCount() > 1
                        && FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_QUEUE_TAP)) {
                    pager.setCurrentItem(adapter.getCount() - 1, true);
                }
            }));
            queueIcon.setContentDescription("Очередь воспроизведения");
            queueIcon.setFocusable(true);
        });
    }

    private static void bindShuffle(Activity activity) {
        View control = activity.findViewById(SHUFFLE_CONTROL_ID);
        if (!(control instanceof ImageView)) {
            return;
        }
        Drawable badge = SMART_BADGES.get(control);
        if (badge == null) {
            // TEMP-UI(MU-17): смена режимов штатной кнопкой и метка smart. Перенести при нативном обновлении.
            badge = new ShuffleBadge();
            SMART_BADGES.put(control, badge);
            Drawable modeBadge = badge;
            control.addOnLayoutChangeListener((view, left, top, right, bottom,
                    oldLeft, oldTop, oldRight, oldBottom) ->
                    HookGuard.safe("SmartShuffleUi", () -> updateShuffle(view, modeBadge)));
            control.setOnClickListener(v -> HookGuard.safe("SmartShuffleUi", () -> {
                cycleMode();
                updateShuffle(control, modeBadge);
            }));
        }
        updateShuffle(control, badge);
    }

    private static void cycleMode() {
        SmartShuffleController controller = SmartShuffleController.get();
        SmartShuffleController.Mode mode = controller.mode();
        SmartShuffleController.Mode next = mode == SmartShuffleController.Mode.ORDERED
                ? SmartShuffleController.Mode.SHUFFLE
                : mode == SmartShuffleController.Mode.SHUFFLE
                ? SmartShuffleController.Mode.SMART : SmartShuffleController.Mode.ORDERED;
        boolean smartEnabled = FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE);
        boolean changed = smartEnabled ? controller.selectMode(next)
                : SmartShuffleQueueBridge.setShuffled(mode == SmartShuffleController.Mode.ORDERED);
        if (!changed) {
            AndroidUtils.sendToast("Не удалось переключить режим");
        }
    }

    private static void updateShuffle(View control, Drawable badge) {
        SmartShuffleController.Mode mode = SmartShuffleController.get().mode();
        int size = AndroidUtils.dp2px(13);
        int end = control.getWidth() - AndroidUtils.dp2px(3);
        badge.setBounds(end - size, 0, end, size);
        if (mode == SmartShuffleController.Mode.SMART) {
            control.getOverlay().add(badge);
        } else {
            control.getOverlay().remove(badge);
        }
        renderMode((ImageView) control, "Режим воспроизведения: " + mode.label,
                mode != SmartShuffleController.Mode.ORDERED);
    }

    private static void bindRepeat(Activity activity) {
        View view = activity.findViewById(REPEAT_CONTROL_ID);
        if (!(view instanceof ImageView)) {
            return;
        }
        ImageView control = (ImageView) view;
        control.setOnClickListener(v -> HookGuard.safe("PlayerQueueHook", () -> {
            SmartShuffleQueueBridge.cycleLoopMode();
            updateRepeat(control);
        }));
        updateRepeat(control);
    }

    private static void updateRepeat(ImageView control) {
        LoopMode mode = SmartShuffleQueueBridge.loopMode();
        String label = mode == LoopMode.TRACK ? "Повтор трека"
                : mode == LoopMode.LIST ? "Повтор очереди" : "Повтор выключен";
        renderMode(control, label, mode != LoopMode.NONE);
    }

    private static void renderMode(ImageView control, String label, boolean enabled) {
        if (!label.contentEquals(control.getContentDescription() == null ? "" : control.getContentDescription())) {
            control.setContentDescription(label);
            TooltipCompat.setTooltipText(control, label);
        }
        int color = enabled ? ThemesUtils.getAccentColor() : ThemesUtils.getSTextAttr();
        ColorStateList tint = control.getImageTintList();
        if (tint == null || tint.getDefaultColor() != color) {
            control.setImageTintList(ColorStateList.valueOf(color));
        }
    }

    private static final class ShuffleBadge extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        @Override
        public void draw(Canvas canvas) {
            paint.setColor(ThemesUtils.getTextAttr());
            paint.setTextSize(getBounds().height());
            canvas.drawText("✦", getBounds().left, getBounds().bottom, paint);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter filter) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
