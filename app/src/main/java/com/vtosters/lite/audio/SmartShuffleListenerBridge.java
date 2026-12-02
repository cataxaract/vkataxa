// SPDX-License-Identifier: MIT
package com.vtosters.lite.audio;

import com.vk.music.player.PlayerListener;

/**
 * MU-17: AudioStateListener listener registration is package-private. This bridge adds the
 * listener and asks for the current track/queue immediately; the queue itself is accessed in
 * {@code com.vtosters.lite.audio.player}.
 */
public final class SmartShuffleListenerBridge {
    private SmartShuffleListenerBridge() {
    }

    public static boolean register(PlayerListener listener) {
        if (listener == null) {
            return false;
        }
        AudioStateListener state = AudioStateListener.J;
        if (state == null) {
            return false;
        }
        state.a(listener, true);
        return true;
    }

    public static void unregister(PlayerListener listener) {
        if (listener == null) {
            return;
        }
        AudioStateListener state = AudioStateListener.J;
        if (state != null) {
            state.a(listener);
        }
    }
}
