// SPDX-License-Identifier: MIT
package com.vtosters.lite.audio.player;

import com.vk.dto.music.MusicTrack;
import com.vk.music.player.PlayerTrack;
import com.vk.music.player.TrackInfo;
import com.vtosters.lite.audio.AudioStateListener;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Narrow bridge for MU-17. The app dex and the base VK dex are loaded by the same
 * PathClassLoader, so a class in this package can reach the package-private
 * {@link Player#a(List)} insertion point. Keep all player access here.
 */
public final class SmartShuffleQueueBridge {
    private SmartShuffleQueueBridge() {
    }

    public static Player player() {
        AudioStateListener listener = AudioStateListener.J;
        return listener == null ? null : listener.g();
    }

    public static PlayerTrack current() {
        Player player = player();
        if (player == null) {
            return null;
        }
        TrackInfo info = player.n();
        return info == null ? null : info.f();
    }

    public static List<PlayerTrack> queue() {
        Player player = player();
        if (player == null) {
            return new ArrayList<>();
        }
        List<PlayerTrack> active = new ArrayList<>(player.c());
        if (active.isEmpty()) {
            active.addAll(player.o());
        }
        return active;
    }

    public static boolean isShuffled() {
        Player player = player();
        return player != null && player.s();
    }

    public static boolean setShuffled(boolean shuffled) {
        Player player = player();
        PlayerTrack before = current();
        if (player == null || before == null || before.v1() == null) {
            return false;
        }
        if (player.s() != shuffled) {
            player.c(shuffled);
        }
        PlayerTrack after = current();
        return after != null && before.v1().equals(after.v1()) && player.s() == shuffled;
    }

    public static boolean insertAfterCurrent(MusicTrack track) {
        if (track == null) {
            return false;
        }
        Player player = player();
        if (player == null) {
            return false;
        }
        player.a(Collections.singletonList(track));
        return true;
    }

    public static boolean remove(String uuid) {
        if (uuid == null || uuid.isEmpty()) {
            return false;
        }
        Player player = player();
        if (player == null) {
            return false;
        }
        player.c(uuid);
        return true;
    }
}
