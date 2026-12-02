// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.smart;

import ru.vtosters.hooks.other.Preferences;

public final class SmartShuffleSettings {
    public static final String KEY_INTERVAL = "music_smart_shuffle_interval";

    public static final int DEFAULT_INTERVAL = 3;
    public static final int MIN_INTERVAL = 1;
    public static final int MAX_INTERVAL = 20;

    private SmartShuffleSettings() {
    }

    public static int interval() {
        return clamp(Preferences.getPreferences().getInt(KEY_INTERVAL, DEFAULT_INTERVAL));
    }

    public static void setInterval(int value) {
        Preferences.getPreferences().edit().putInt(KEY_INTERVAL, clamp(value)).apply();
    }

    public static int clamp(int value) {
        if (value < MIN_INTERVAL) {
            return MIN_INTERVAL;
        }
        if (value > MAX_INTERVAL) {
            return MAX_INTERVAL;
        }
        return value;
    }
}
