// SPDX-License-Identifier: MIT
package ru.vtosters.hooks.music;

import android.app.Activity;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.text.format.DateUtils;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.SeekBar;
import android.widget.TextView;

import com.vk.dto.music.MusicTrack;
import com.vk.music.player.TrackInfo;
import com.vtosters.lite.R;
import com.vtosters.lite.audio.player.Player;
import com.vtosters.lite.audio.player.SmartShuffleQueueBridge;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

import ru.vtosters.lite.core.guard.HookGuard;

final class PlayerSeekBarHook implements View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {
    private static final String LABEL = "Позиция воспроизведения";
    private static final Set<SeekBar> BOUND = Collections.newSetFromMap(new WeakHashMap<>());

    private final SeekBar seekBar;
    private final TextView elapsed;
    private final TextView remaining;
    private final CharSequence label;
    private boolean displayingFallback;
    private boolean wasEnabled;
    private int inactiveColor;
    private PorterDuffColorFilter inactiveFilter;

    static void bind(Activity activity) {
        View control = activity.findViewById(R.id.seekbar);
        View elapsed = activity.findViewById(R.id.time);
        View remaining = activity.findViewById(R.id.duration);
        if (control instanceof SeekBar && elapsed instanceof TextView && remaining instanceof TextView
                && BOUND.add((SeekBar) control)) {
            new PlayerSeekBarHook((SeekBar) control, (TextView) elapsed, (TextView) remaining);
        }
    }

    private PlayerSeekBarHook(SeekBar seekBar, TextView elapsed, TextView remaining) {
        this.seekBar = seekBar;
        this.elapsed = elapsed;
        this.remaining = remaining;
        label = seekBar.getContentDescription() == null ? LABEL : seekBar.getContentDescription();
        seekBar.setContentDescription(label);
        seekBar.addOnAttachStateChangeListener(this);
        if (seekBar.isAttachedToWindow()) {
            onViewAttachedToWindow(seekBar);
        }
    }

    @Override
    public void onViewAttachedToWindow(View view) {
        view.getViewTreeObserver().addOnPreDrawListener(this);
    }

    @Override
    public void onViewDetachedFromWindow(View view) {
        view.getViewTreeObserver().removeOnPreDrawListener(this);
    }

    @Override
    public boolean onPreDraw() {
        if (seekBar.isShown()) {
            HookGuard.safe("PlayerSeekBarHook", this::refreshPosition);
        }
        return true;
    }

    static int durationMs(TrackInfo info, MusicTrack track) {
        if (info == null || track == null || track.D1()) {
            return 0;
        }
        int nativeDuration = info.d();
        long metadataDuration = track.h * 1000L;
        if (nativeDuration < 1000 && metadataDuration > 0 && metadataDuration <= Integer.MAX_VALUE) {
            return (int) metadataDuration;
        }
        return nativeDuration >= 1000 ? nativeDuration : 0;
    }

    static int positionMs(TrackInfo info, int duration) {
        return Math.max(0, Math.min(info.g(), duration));
    }

    private void refreshPosition() {
        tintUnplayedTrack();
        Player player = SmartShuffleQueueBridge.player();
        TrackInfo info = player == null ? null : player.n();
        MusicTrack track = info == null ? null : info.e();
        int duration = durationMs(info, track);
        if (duration == 0 || info.d() >= 1000) {
            if (displayingFallback) {
                seekBar.setEnabled(wasEnabled);
                seekBar.setContentDescription(label);
                displayingFallback = false;
            }
            return;
        }

        // The native renderer may set a tiny maximum again on every playback update.
        // Correct its values before the SeekBar is drawn.
        if (!displayingFallback) {
            wasEnabled = seekBar.isEnabled();
            displayingFallback = true;
            seekBar.setEnabled(false);
            seekBar.setContentDescription(label + ". Перемотка недоступна");
        }
        int position = positionMs(info, duration);
        if (seekBar.getMax() != duration) {
            seekBar.setMax(duration);
        }
        if (seekBar.getProgress() != position) {
            seekBar.setProgress(position);
        }
        String timeLeft = "−" + DateUtils.formatElapsedTime((duration - position) / 1000);
        if (!timeLeft.contentEquals(remaining.getText())) {
            remaining.setText(timeLeft);
        }
    }

    private void tintUnplayedTrack() {
        Drawable drawable = seekBar.getProgressDrawable();
        if (!(drawable instanceof LayerDrawable)) {
            return;
        }
        int color = elapsed.getCurrentTextColor();
        if (inactiveFilter == null || inactiveColor != color) {
            inactiveColor = color;
            inactiveFilter = new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN);
        }
        LayerDrawable layers = (LayerDrawable) drawable.mutate();
        // The native player applies a color filter to the buffered layer during binding.
        tintLayer(layers.findDrawableByLayerId(android.R.id.background));
        tintLayer(layers.findDrawableByLayerId(android.R.id.secondaryProgress));
    }

    private void tintLayer(Drawable layer) {
        if (layer != null && layer.getColorFilter() != inactiveFilter) {
            layer.setColorFilter(inactiveFilter);
        }
    }
}
