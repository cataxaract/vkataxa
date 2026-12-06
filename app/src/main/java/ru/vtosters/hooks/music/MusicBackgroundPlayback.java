// SPDX-License-Identifier: MIT
package ru.vtosters.hooks.music;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.service.notification.StatusBarNotification;

import java.util.List;

import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.guard.HookGuard;
import ru.vtosters.lite.core.log.VtLog;

public final class MusicBackgroundPlayback {

    private static final String TAG = "MusicBg";
    private static final String PLAYER_SERVICE = "com.vtosters.lite.audio.player.PlayerService";
    private static final String WAKE_LOCK_TAG = "VKataxa:MusicBackground";
    private static final String WIFI_LOCK_TAG = "VKataxa:MusicBackground";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static Context sApp;
    private static MediaController sController;
    private static PowerManager.WakeLock sWakeLock;
    private static WifiManager.WifiLock sWifiLock;
    private static boolean sForeground;
    private static boolean sFallbackActive;
    private static int sConnectAttempts;

    private static final MediaController.Callback CALLBACK = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            HookGuard.safe(TAG, () -> applyState(state));
        }

        @Override
        public void onSessionDestroyed() {
            HookGuard.safe(TAG, MusicBackgroundPlayback::handleSessionDestroyed);
        }
    };

    private MusicBackgroundPlayback() {
    }

    public static void init(Context context) {
        HookGuard.safe(TAG, () -> {
            if (context == null) {
                return;
            }
            Context app = context.getApplicationContext();
            synchronized (MusicBackgroundPlayback.class) {
                if (sApp == null) {
                    sApp = app != null ? app : context;
                }
            }
            connect();
        });
    }

    public static void onActivityResumed(Context context) {
        HookGuard.safe(TAG, () -> {
            synchronized (MusicBackgroundPlayback.class) {
                sForeground = true;
            }
            init(context);
        });
    }

    public static void onActivityPaused() {
        HookGuard.safe(TAG, () -> {
            synchronized (MusicBackgroundPlayback.class) {
                sForeground = false;
            }
            VtLog.i(TAG, "all activities paused");
            connect();
        });
    }

    private static synchronized void connect() {
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_BACKGROUND_PLAYBACK)) {
            sFallbackActive = false;
            releaseResources();
            if (sController != null) {
                try {
                    sController.unregisterCallback(CALLBACK);
                } catch (Throwable ignored) {
                }
                sController = null;
            }
            return;
        }
        if (sController != null) {
            refresh();
            return;
        }
        if (sApp == null) {
            return;
        }
        NotificationManager manager = (NotificationManager) sApp.getSystemService(Context.NOTIFICATION_SERVICE);
        MediaSession.Token token = manager == null ? null : findToken(manager);
        if (token == null) {
            VtLog.i(TAG, "no media token, attempts=" + sConnectAttempts);
            if (sConnectAttempts < 2) {
                sConnectAttempts++;
                MAIN.postDelayed(() -> HookGuard.safe(TAG, MusicBackgroundPlayback::connect), 1500L * sConnectAttempts);
            }
            return;
        }
        sConnectAttempts = 0;
        try {
            sController = new MediaController(sApp, token);
            sController.registerCallback(CALLBACK);
            VtLog.i(TAG, "media controller connected");
            applyState(sController.getPlaybackState());
        } catch (Throwable t) {
            VtLog.w(TAG, "media controller unavailable", t);
            sController = null;
            releaseResources();
        }
    }

    private static synchronized void refresh() {
        MediaController controller = sController;
        if (controller == null) {
            releaseResources();
            return;
        }
        applyState(controller.getPlaybackState());
    }

    private static synchronized void applyState(PlaybackState state) {
        boolean playing = state != null && state.getState() == PlaybackState.STATE_PLAYING;
        boolean enabled = FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_BACKGROUND_PLAYBACK);
        boolean serviceForeground = isPlayerServiceForeground();
        boolean fallback = playing && !sForeground && enabled && !serviceForeground;
        if (fallback != sFallbackActive) {
            sFallbackActive = fallback;
            VtLog.i(TAG, "fallback " + (fallback ? "on" : "off")
                    + ": playing=" + playing + " background=" + !sForeground
                    + " serviceForeground=" + serviceForeground + " flag=" + enabled);
        }
        if (fallback) {
            acquireResources();
        } else {
            releaseResources();
        }
    }

    private static synchronized void handleSessionDestroyed() {
        sController = null;
        sFallbackActive = false;
        releaseResources();
    }

    private static boolean isPlayerServiceForeground() {
        try {
            ActivityManager manager = (ActivityManager) sApp.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningServiceInfo> services = manager == null
                    ? null
                    : manager.getRunningServices(Integer.MAX_VALUE);
            if (services != null) {
                for (ActivityManager.RunningServiceInfo info : services) {
                    if (info != null && info.service != null
                            && PLAYER_SERVICE.equals(info.service.getClassName())) {
                        return info.foreground;
                    }
                }
            }
        } catch (Throwable t) {
            VtLog.w(TAG, "player service state unavailable", t);
        }
        return false;
    }

    private static MediaSession.Token findToken(NotificationManager manager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return null;
        }
        try {
            StatusBarNotification[] notifications = manager.getActiveNotifications();
            if (notifications == null) {
                return null;
            }
            for (StatusBarNotification notification : notifications) {
                if (notification == null) {
                    continue;
                }
                String packageName = sApp == null ? null : sApp.getPackageName();
                if (packageName == null || !packageName.equals(notification.getPackageName())) {
                    // Do not attach fallback locks to another player's media session.
                    continue;
                }
                Notification value = notification.getNotification();
                if (value == null || value.extras == null) {
                    continue;
                }
                Object extra = value.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION);
                if (extra instanceof MediaSession.Token) {
                    return (MediaSession.Token) extra;
                }
            }
        } catch (Throwable t) {
            VtLog.w(TAG, "notification media session unavailable", t);
        }
        return null;
    }

    private static void acquireResources() {
        if (sWakeLock != null && sWakeLock.isHeld()) {
            return;
        }
        try {
            PowerManager power = (PowerManager) sApp.getSystemService(Context.POWER_SERVICE);
            if (power != null) {
                sWakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG);
                sWakeLock.setReferenceCounted(false);
                sWakeLock.acquire();
            }
        } catch (Throwable t) {
            VtLog.w(TAG, "wake lock unavailable", t);
        }
        try {
            WifiManager wifi = (WifiManager) sApp.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                sWifiLock = wifi.createWifiLock(mode, WIFI_LOCK_TAG);
                if (sWifiLock != null) {
                    sWifiLock.setReferenceCounted(false);
                    sWifiLock.acquire();
                }
            }
        } catch (Throwable t) {
            VtLog.w(TAG, "wifi lock unavailable", t);
        }
        if (sWakeLock != null || sWifiLock != null) {
            VtLog.i(TAG, "fallback locks acquired");
        }
    }

    private static void releaseResources() {
        boolean released = false;
        if (sWakeLock != null) {
            try {
                if (sWakeLock.isHeld()) {
                    sWakeLock.release();
                }
            } catch (Throwable t) {
                VtLog.w(TAG, "wake lock release failed", t);
            } finally {
                sWakeLock = null;
            }
            released = true;
        }
        if (sWifiLock != null) {
            try {
                if (sWifiLock.isHeld()) {
                    sWifiLock.release();
                }
            } catch (Throwable t) {
                VtLog.w(TAG, "wifi lock release failed", t);
            } finally {
                sWifiLock = null;
            }
            released = true;
        }
        if (released) {
            VtLog.i(TAG, "fallback locks released");
        }
    }
}
