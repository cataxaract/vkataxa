// SPDX-License-Identifier: MIT
package ru.vtosters.hooks.music;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.vk.dto.music.MusicTrack;
import com.vk.music.PlayerIntents;
import com.vk.music.player.PlayState;
import com.vk.music.player.TrackInfo;
import com.vk.music.view.ThumbsImageView;
import com.vtosters.lite.R;
import com.vtosters.lite.MainActivity;
import com.vtosters.lite.audio.player.Player;
import com.vtosters.lite.audio.player.SmartShuffleQueueBridge;

import ru.vtosters.hooks.other.ThemesUtils;
import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.music.smart.SmartShuffleController;
import ru.vtosters.lite.utils.AndroidUtils;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

final class CompactMiniPlayerHook {
    private static final String TAG = "CompactMiniPlayer";
    private static final int CARD_ID = View.generateViewId();
    private static final Set<View> WATCHING = Collections.newSetFromMap(new WeakHashMap<>());

    private CompactMiniPlayerHook() {
    }

    static void onActivityResumed(Activity activity) {
        if (!(activity instanceof MainActivity)) {
            return;
        }
        HookGuard.safe(TAG, () -> {
            View decor = activity.getWindow().getDecorView();
            if (!WATCHING.add(decor)) {
                return;
            }
            ViewTreeObserver.OnGlobalLayoutListener listener = new ViewTreeObserver.OnGlobalLayoutListener() {
                @Override
                public void onGlobalLayout() {
                    if (FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_COMPACT_MINI_PLAYER)
                            && HookGuard.safe(TAG, false, () -> attach(decor))) {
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
        View container = decor.findViewById(R.id.modern_small_player);
        if (!(container instanceof FrameLayout) || container.getLayoutParams() == null) {
            return false;
        }
        if (container.findViewById(CARD_ID) != null) {
            return true;
        }
        FrameLayout host = (FrameLayout) container;
        View play = host.findViewById(R.id.iv_play_pause);
        View next = host.findViewById(R.id.iv_next_close);
        View title = host.findViewById(R.id.tv_title);
        View artist = host.findViewById(R.id.tv_artist);
        if (!(play instanceof ImageView) || !(next instanceof ImageView)
                || !(title instanceof TextView) || !(artist instanceof TextView)) {
            return false;
        }
        View nativeBody = title;
        while (nativeBody.getParent() instanceof View && nativeBody.getParent() != host) {
            nativeBody = (View) nativeBody.getParent();
        }
        if (nativeBody.getParent() != host) {
            return false;
        }
        // TEMP-UI(UI-MU-03): карточка поверх штатного мини-плеера. При смене его layout удалить этот хук.
        MiniCard card = new MiniCard(host, nativeBody, (ImageView) play, (TextView) title, (TextView) artist);
        card.setId(CARD_ID);
        card.setVisibility(View.GONE);
        host.addView(card, new FrameLayout.LayoutParams(-1, -2));
        return true;
    }

    private static int dp(int value) {
        return AndroidUtils.dp2px(value);
    }

    private static final class MiniCard extends LinearLayout {
        private final View nativeBody;
        private final ViewGroup.LayoutParams hostParams;
        private final int originalHeight;
        private final int originalAccessibility;
        private final TextView nativeTitle;
        private final TextView nativeArtist;
        private final TextView title;
        private final TextView artist;
        private final ImageView play;
        private final ImageView shuffle;
        private final PlayerQueueHook.ShuffleBadge shuffleBadge = new PlayerQueueHook.ShuffleBadge();
        private SmartShuffleController.Mode shuffleMode;
        private final ThumbsImageView cover;
        private final TextView recommendation;
        private final ProgressBar progress;
        private Boolean playing;
        private Boolean shown;
        private MusicTrack lastTrack;
        private final Runnable tick = this::refresh;

        MiniCard(FrameLayout host, View nativeBody, ImageView nativePlay,
                 TextView nativeTitle, TextView nativeArtist) {
            super(host.getContext());
            this.nativeBody = nativeBody;
            this.nativeTitle = nativeTitle;
            this.nativeArtist = nativeArtist;
            hostParams = host.getLayoutParams();
            originalHeight = hostParams.height;
            originalAccessibility = nativeBody.getImportantForAccessibility();

            Context context = getContext();
            int foreground = ThemesUtils.getTextAttr();
            setOrientation(VERTICAL);
            setPadding(dp(6), dp(3), dp(6), dp(3));
            setBackgroundColor(ThemesUtils.getBackgroundPage());

            LinearLayout body = new LinearLayout(context);
            body.setGravity(Gravity.CENTER_VERTICAL);
            body.setMinimumHeight(dp(52));
            body.setPaddingRelative(dp(8), dp(2), dp(2), dp(2));
            GradientDrawable surface = new GradientDrawable();
            surface.setColor(ThemesUtils.getBackgroundContent());
            surface.setCornerRadius(dp(10));
            surface.setStroke(dp(1), androidx.core.graphics.ColorUtils.setAlphaComponent(foreground, 38));
            body.setBackground(surface);
            body.setOnClickListener(v -> host.performClick());
            addView(body, -1, -2);

            cover = new ThumbsImageView(context);
            cover.setEmptyPlaceholder(R.drawable.ic_music_outline_28);
            cover.setOutlineProvider(dp(5));
            cover.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            FrameLayout artwork = new FrameLayout(context);
            artwork.addView(cover, new FrameLayout.LayoutParams(-1, -1));
            recommendation = new TextView(context);
            recommendation.setText("✦");
            recommendation.setTextColor(foreground);
            recommendation.setTextSize(12);
            recommendation.setGravity(Gravity.CENTER);
            recommendation.setBackgroundColor(ThemesUtils.getBackgroundContent());
            recommendation.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            recommendation.setVisibility(GONE);
            artwork.addView(recommendation, new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP | Gravity.START));
            body.addView(artwork, dp(36), dp(36));

            LinearLayout labels = new LinearLayout(context);
            labels.setOrientation(VERTICAL);
            labels.setPaddingRelative(dp(8), 0, dp(2), 0);
            body.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
            title = addLabel(labels, 14, foreground);
            title.setTypeface(null, Typeface.BOLD);
            artist = addLabel(labels, 12, ThemesUtils.getSTextAttr());

            shuffle = addControl(body, PlayerQueueHook::cycleMode);
            // Same shuffle drawable that AudioPlayerFragment applies to its shuffle button.
            shuffle.setImageResource(2131232623);
            ImageView previous = addControl(body, PlayerIntents::f);
            previous.setImageResource(android.R.drawable.ic_media_previous);
            previous.setContentDescription("Предыдущий трек");
            play = addControl(body, () -> nativePlay.performClick());
            ImageView next = addControl(body, PlayerIntents::d);
            next.setImageResource(android.R.drawable.ic_media_next);
            next.setContentDescription("Следующий трек");

            progress = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
            progress.setMax(1000);
            progress.setProgressTintList(ColorStateList.valueOf(ThemesUtils.getAccentColor()));
            progress.setProgressBackgroundTintList(ColorStateList.valueOf(
                    androidx.core.graphics.ColorUtils.setAlphaComponent(foreground, 60)));
            progress.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(progress, -1, dp(2));
        }

        private TextView addLabel(LinearLayout labels, int size, int color) {
            TextView label = new TextView(getContext());
            label.setTextSize(size);
            label.setTextColor(color);
            label.setSingleLine(true);
            label.setEllipsize(TextUtils.TruncateAt.END);
            labels.addView(label, -1, -2);
            return label;
        }

        private ImageView addControl(LinearLayout body, Runnable action) {
            ImageView control = new ImageView(getContext());
            control.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            control.setImageTintList(ColorStateList.valueOf(ThemesUtils.getTextAttr()));
            control.setPadding(dp(11), dp(11), dp(11), dp(11));
            control.setOnClickListener(v -> HookGuard.safe(TAG, action));
            control.setFocusable(true);
            body.addView(control, dp(48), dp(48));
            return control;
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            post(tick);
        }

        @Override
        protected void onDetachedFromWindow() {
            removeCallbacks(tick);
            super.onDetachedFromWindow();
        }

        private void refresh() {
            HookGuard.safe(TAG, () -> {
                boolean enabled = FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_COMPACT_MINI_PLAYER);
                boolean ready = enabled && !TextUtils.isEmpty(nativeTitle.getText());
                if (shown == null || shown != ready) {
                    shown = ready;
                    setVisibility(ready ? VISIBLE : GONE);
                    nativeBody.setImportantForAccessibility(ready
                            ? IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS : originalAccessibility);
                    hostParams.height = ready ? ViewGroup.LayoutParams.WRAP_CONTENT : originalHeight;
                    ((View) getParent()).requestLayout();
                }
                if (ready && isShown()) {
                    updatePlayback();
                }
            });
            if (isAttachedToWindow()) {
                postDelayed(tick, 500);
            }
        }

        private void updatePlayback() {
            copyText(nativeTitle, title);
            copyText(nativeArtist, artist);
            Player player = SmartShuffleQueueBridge.player();
            boolean isPlaying = player != null && player.l() == PlayState.PLAYING;
            if (playing == null || playing != isPlaying) {
                playing = isPlaying;
                play.setImageResource(isPlaying ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play);
                play.setContentDescription(isPlaying ? "Пауза" : "Воспроизвести");
            }
            TrackInfo info = player == null ? null : player.n();
            MusicTrack track = info == null ? null : info.e();
            if (track != lastTrack) {
                lastTrack = track;
                cover.setThumb(track == null ? null : track.B1());
            }
            boolean isRecommended = info != null && info.f() != null
                    && SmartShuffleController.get().isRecommendation(info.f().v1());
            recommendation.setVisibility(isRecommended ? VISIBLE : GONE);
            if (Build.VERSION.SDK_INT >= 30) {
                title.setStateDescription(isRecommended ? "Рекомендация умного перемешивания" : null);
            }
            float ratio = info == null ? 0f : Math.max(0f, Math.min(1f, info.j()));
            progress.setProgress(Math.round(ratio * progress.getMax()));
            boolean showShuffle = FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE);
            shuffle.setVisibility(showShuffle ? VISIBLE : GONE);
            if (showShuffle) {
                SmartShuffleController.Mode mode = SmartShuffleController.get().mode();
                if (mode != shuffleMode && shuffle.getWidth() > 0) {
                    shuffleMode = mode;
                    PlayerQueueHook.updateShuffle(shuffle, shuffleBadge);
                    shuffle.setImageTintList(ColorStateList.valueOf(mode == SmartShuffleController.Mode.ORDERED
                            ? ThemesUtils.getTextAttr() : ThemesUtils.getAccentColor()));
                }
            }
        }

        private void copyText(TextView source, TextView destination) {
            if (!TextUtils.equals(source.getText(), destination.getText())) {
                destination.setText(source.getText());
            }
        }

    }
}
