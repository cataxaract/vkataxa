// SPDX-License-Identifier: MIT
package ru.vtosters.hooks.music;

import android.app.Activity;
import android.view.View;

import androidx.viewpager.widget.PagerAdapter;
import androidx.viewpager.widget.ViewPager;

import com.vtosters.lite.R;

import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;

public final class PlayerQueueHook {
    private PlayerQueueHook() {
    }

    public static void onActivityResumed(Activity activity) {
        if (!"com.vk.music.AudioPlayerActivity".equals(activity.getClass().getName())) {
            return;
        }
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
}
