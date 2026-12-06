// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.smart;

import android.os.Handler;
import android.os.Looper;

import com.vk.api.sdk.exceptions.VKApiExecutionException;
import com.vk.dto.music.MusicTrack;
import com.vk.music.player.PlayState;
import com.vk.music.player.PlayerListener;
import com.vk.music.player.PlayerTrack;
import com.vk.music.player.TrackInfo;
import com.vtosters.lite.audio.SmartShuffleListenerBridge;
import com.vtosters.lite.audio.player.SmartShuffleQueueBridge;

import java.util.ArrayList;
import java.util.HashMap;
import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.log.VtLog;
import ru.vtosters.lite.core.net.RateLimiter;
import ru.vtosters.lite.utils.AccountManagerUtils;

/**
 * MU-17 technical core: listens to the current VK player queue and, in smart mode, inserts
 * one recommendation after every N source tracks. The source queue and playlist are never
 * modified; only future recommendation tracks are added/removed by UUID.
 */
public final class SmartShuffleController extends PlayerListener.a {
    private static final String TAG = "SmartShuffle";
    private static final SmartShuffleController INSTANCE = new SmartShuffleController();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final SmartShuffleRecommendations recommendations = new SmartShuffleRecommendations();
    private final Set<String> sourceTrackIds = new HashSet<>();
    private final Set<String> insertedUuids = new LinkedHashSet<>();
    private final Set<String> insertedTrackIds = new HashSet<>();
    private final Set<String> seenCandidateIds = new HashSet<>();

    private boolean registered;
    private boolean active;
    private boolean pending;
    private boolean stopped;
    private boolean inserting;
    private boolean removing;
    private int account;
    private int interval = SmartShuffleSettings.DEFAULT_INTERVAL;
    private int sourceSinceInsert;
    private int insertedCount;
    private int maxInserts;
    private int failures;
    private int generation;
    private String lastTrackUuid;
    private String pendingTrackUuid;
    private String stopReason;
    private WeakReference<Runnable> stopListener = new WeakReference<>(null);

    private SmartShuffleController() {
    }

    public static SmartShuffleController get() {
        return INSTANCE;
    }

    public boolean isActive() {
        return active;
    }

    public boolean isStopped() {
        return stopped;
    }

    public String statusText() {
        if (!active) {
            return "Выключено";
        }
        return stopped ? "Остановлено" : "Включено";
    }

    public String stopReason() {
        return active && account == AccountManagerUtils.getUserId() ? stopReason : null;
    }

    public void setStopListener(Runnable listener) {
        if (stopListener.get() != listener) {
            stopListener = new WeakReference<>(listener);
        }
    }

    public enum Mode {
        ORDERED("По порядку"),
        SHUFFLE("Перемешивание"),
        SMART("Умное перемешивание");

        public final String label;

        Mode(String label) {
            this.label = label;
        }
    }

    public Mode mode() {
        if (!SmartShuffleQueueBridge.isShuffled()) {
            return Mode.ORDERED;
        }
        return active && !stopped && account == AccountManagerUtils.getUserId()
                ? Mode.SMART : Mode.SHUFFLE;
    }

    public boolean selectMode(Mode mode) {
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE)
                || SmartShuffleQueueBridge.current() == null) {
            return false;
        }
        if (mode == Mode.SMART && mode() == Mode.SMART) {
            return true;
        }
        deactivate();
        return SmartShuffleQueueBridge.setShuffled(mode != Mode.ORDERED)
                && (mode != Mode.SMART || activate());
    }

    /**
     * Starts smart mode on the current queue. Returns false when there is no player/queue.
     */
    public boolean activate() {
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_SMART_SHUFFLE)
                || !SmartShuffleQueueBridge.isShuffled()) {
            return false;
        }
        if (active) {
            return true;
        }
        PlayerTrack current = SmartShuffleQueueBridge.current();
        if (current == null) {
            return false;
        }
        if (!ensureRegistered()) {
            return false;
        }

        account = AccountManagerUtils.getUserId();
        if (account <= 0) {
            return false;
        }
        interval = SmartShuffleSettings.interval();
        insertedUuids.clear();
        insertedTrackIds.clear();
        seenCandidateIds.clear();
        // The current track starts the first recommendation request; later inserts use the interval.
        sourceSinceInsert = interval - 1;
        insertedCount = 0;
        failures = 0;
        pending = false;
        pendingTrackUuid = null;
        stopped = false;
        stopReason = null;
        inserting = false;
        removing = false;
        generation++;
        lastTrackUuid = null;
        active = true;
        List<PlayerTrack> queue = SmartShuffleQueueBridge.queue();
        VtLog.i(TAG, "activate queue=" + queue.size());
        refreshSourceIds();
        maxInserts = SmartShufflePlanner.maxInserts(sourceTrackIds.size());
        main.post(this::handleTrack);
        VtLog.i(TAG, "activated: interval=" + interval + ", source=" + sourceTrackIds.size());
        return true;
    }

    /**
     * Stops smart mode and removes future recommendations. The current track is preserved.
     */
    public void deactivate() {
        if (!active) {
            return;
        }
        active = false;
        pending = false;
        pendingTrackUuid = null;
        stopped = true;
        generation++;
        if (account == AccountManagerUtils.getUserId()) {
            removeFutureInsertions();
        }
        insertedUuids.clear();
        insertedTrackIds.clear();
        seenCandidateIds.clear();
        sourceTrackIds.clear();
        lastTrackUuid = null;
        VtLog.i(TAG, "deactivated");
    }

    public boolean toggle() {
        if (active) {
            deactivate();
        } else {
            return activate();
        }
        return active;
    }

    /**
     * Called from activity lifecycle so a listener survives activity recreation while active.
     */
    public void onActivityResumed() {
        if (active) {
            ensureRegistered();
            main.post(this::handleTrack);
        }
    }

    public boolean isRecommendation(String uuid) {
        return uuid != null && insertedUuids.contains(uuid);
    }

    @Override
    public void a(PlayState state, TrackInfo info) {
        main.post(this::handleTrack);
    }

    @Override
    public void a(TrackInfo info) {
        main.post(this::handleTrack);
    }

    @Override
    public void b(TrackInfo info) {
        main.post(this::handleTrack);
    }

    @Override
    public void c(List<PlayerTrack> tracks) {
        if (!inserting && !removing) {
            main.post(() -> {
                if (active && !SmartShuffleQueueBridge.isShuffled()) {
                    deactivate();
                } else {
                    refreshSourceIds();
                }
            });
        }
    }

    private boolean ensureRegistered() {
        if (!registered) {
            registered = SmartShuffleListenerBridge.register(this);
        }
        return registered;
    }

    private void handleTrack() {
        if (!active) {
            return;
        }
        if (AccountManagerUtils.getUserId() != account) {
            VtLog.w(TAG, "account changed: stopping smart shuffle");
            active = false;
            pending = false;
            pendingTrackUuid = null;
            stopped = true;
            generation++;
            insertedUuids.clear();
            insertedTrackIds.clear();
            seenCandidateIds.clear();
            sourceTrackIds.clear();
            return;
        }
        if (!SmartShuffleQueueBridge.isShuffled()) {
            deactivate();
            return;
        }
        PlayerTrack current = SmartShuffleQueueBridge.current();
        if (current == null) {
            return;
        }
        String uuid = current.v1();
        if (uuid != null && uuid.equals(lastTrackUuid)) {
            return;
        }
        lastTrackUuid = uuid;
        if (pending && !Objects.equals(pendingTrackUuid, uuid)) {
            // The answer was requested for the previous track. Do not insert it after a manual
            // skip: invalidate the request and wait for the next interval instead of retrying.
            cancelPendingRequest();
        }
        if (uuid != null && insertedUuids.contains(uuid)) {
            return;
        }
        sourceSinceInsert++;
        maybeRequest(current.t1(), uuid);
    }

    private void cancelPendingRequest() {
        pending = false;
        pendingTrackUuid = null;
        sourceSinceInsert = 0;
        generation++;
        VtLog.i(TAG, "late recommendation invalidated: track changed");
    }

    private void maybeRequest(MusicTrack current, String currentUuid) {
        if (!SmartShufflePlanner.shouldRequest(sourceSinceInsert, interval, pending, stopped,
                insertedCount, maxInserts)) {
            return;
        }
        MusicTrack seed = seedFor(current);
        if (seed == null) {
            sourceSinceInsert = 0;
            return;
        }
        pending = true;
        pendingTrackUuid = currentUuid;
        final int requestGeneration = ++generation;
        executor.execute(() -> {
            try {
                List<MusicTrack> candidates = recommendations.load(seed);
                main.post(() -> onCandidates(requestGeneration, candidates));
            } catch (RateLimiter.CaptchaRequiredException error) {
                main.post(() -> onFailure(requestGeneration, true, error));
            } catch (VKApiExecutionException error) {
                boolean stop = RateLimiter.isCaptcha(error.d())
                        || RateLimiter.isFloodLike(error.d());
                main.post(() -> onFailure(requestGeneration, stop, error));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                main.post(() -> onFailure(requestGeneration, true, error));
            } catch (Throwable error) {
                main.post(() -> onFailure(requestGeneration, false, error));
            }
        });
    }

    private MusicTrack seedFor(MusicTrack current) {
        if (current != null && current.y1() != null && !current.y1().isEmpty()) {
            return current;
        }
        for (PlayerTrack track : SmartShuffleQueueBridge.queue()) {
            if (track == null || track.t1() == null) {
                continue;
            }
            MusicTrack candidate = track.t1();
            if (!insertedUuids.contains(track.v1())
                    && candidate.y1() != null && !candidate.y1().isEmpty()) {
                return candidate;
            }
        }
        return null;
    }

    private void onCandidates(int requestGeneration, List<MusicTrack> candidates) {
        if (requestGeneration != generation || !active || !pending) {
            return;
        }
        if (account != AccountManagerUtils.getUserId() || !SmartShuffleQueueBridge.isShuffled()) {
            deactivate();
            return;
        }
        PlayerTrack current = SmartShuffleQueueBridge.current();
        String currentUuid = current == null ? null : current.v1();
        if (!Objects.equals(pendingTrackUuid, currentUuid)) {
            // Defensive check for a queue change that was not observed as a track event yet.
            pending = false;
            pendingTrackUuid = null;
            sourceSinceInsert = 0;
            VtLog.i(TAG, "late recommendation discarded: current track changed");
            return;
        }
        pending = false;
        pendingTrackUuid = null;
        if (stopped) {
            return;
        }

        Map<String, MusicTrack> byId = new HashMap<>();
        List<String> ids = new ArrayList<>();
        if (candidates != null) {
            for (MusicTrack track : candidates) {
                if (track == null || track.y1() == null || track.y1().isEmpty()) {
                    continue;
                }
                String id = track.y1();
                if (!byId.containsKey(id)) {
                    byId.put(id, track);
                    ids.add(id);
                }
            }
        }
        Set<String> excluded = new HashSet<>(sourceTrackIds);
        excluded.addAll(insertedTrackIds);
        List<String> picked = SmartShufflePlanner.pickCandidateIds(ids, excluded,
                seenCandidateIds, 1);
        if (picked.isEmpty()) {
            onNoCandidates();
            return;
        }
        String id = picked.get(0);
        MusicTrack candidate = byId.get(id);
        if (candidate == null) {
            onNoCandidates();
            return;
        }

        List<PlayerTrack> before = SmartShuffleQueueBridge.queue();
        boolean inserted;
        inserting = true;
        try {
            inserted = SmartShuffleQueueBridge.insertAfterCurrent(candidate);
        } finally {
            inserting = false;
        }
        if (!inserted) {
            onFailure(requestGeneration, false, null);
            return;
        }

        List<PlayerTrack> after = SmartShuffleQueueBridge.queue();
        String uuid = findInsertedUuid(before, after, id);
        if (uuid != null) {
            insertedUuids.add(uuid);
        } else {
            VtLog.w(TAG, "inserted recommendation but uuid not found: " + id);
        }
        insertedTrackIds.add(id);
        seenCandidateIds.add(id);
        insertedCount++;
        failures = 0;
        sourceSinceInsert = 0;
        VtLog.i(TAG, "inserted recommendation after source track");
    }

    private void onNoCandidates() {
        failures++;
        sourceSinceInsert = 0;
        if (failures >= 2) {
            stopRecommendations("Умное перемешивание остановлено: нет новых рекомендаций");
            VtLog.w(TAG, "no candidates twice: smart shuffle stopped");
        }
    }

    private void onFailure(int requestGeneration, boolean stop, Throwable error) {
        if (requestGeneration != generation) {
            return;
        }
        pending = false;
        pendingTrackUuid = null;
        failures++;
        sourceSinceInsert = 0;
        if (stop || failures >= 2) {
            String reason = "Умное перемешивание остановлено: не удалось получить рекомендации";
            if (error instanceof RateLimiter.CaptchaRequiredException
                    || (error instanceof VKApiExecutionException
                    && RateLimiter.isCaptcha(((VKApiExecutionException) error).d()))) {
                reason = "Умное перемешивание остановлено: VK запросил капчу";
            } else if (error instanceof VKApiExecutionException
                    && RateLimiter.isFloodLike(((VKApiExecutionException) error).d())) {
                reason = "Умное перемешивание остановлено: VK ограничил запросы";
            }
            stopRecommendations(reason);
        }
        VtLog.w(TAG, "recommendation request failed", error);
    }

    private void stopRecommendations(String reason) {
        stopped = true;
        stopReason = reason;
        Runnable listener = stopListener.get();
        if (listener != null) {
            listener.run();
        }
    }

    private void refreshSourceIds() {
        if (!active) {
            return;
        }
        sourceTrackIds.clear();
        for (PlayerTrack track : SmartShuffleQueueBridge.queue()) {
            if (track == null || track.t1() == null) {
                continue;
            }
            String uuid = track.v1();
            if (uuid != null && insertedUuids.contains(uuid)) {
                continue;
            }
            String id = track.t1().y1();
            if (id != null && !id.isEmpty()) {
                sourceTrackIds.add(id);
            }
        }
        maxInserts = SmartShufflePlanner.maxInserts(sourceTrackIds.size());
    }

    private void removeFutureInsertions() {
        PlayerTrack current = SmartShuffleQueueBridge.current();
        String currentUuid = current == null ? null : current.v1();
        List<String> uuids = new ArrayList<>(insertedUuids);
        int removed = 0;
        removing = true;
        try {
            for (String uuid : uuids) {
                if (uuid == null || uuid.equals(currentUuid)) {
                    continue;
                }
                if (SmartShuffleQueueBridge.remove(uuid)) {
                    removed++;
                }
            }
        } finally {
            removing = false;
        }
        VtLog.i(TAG, "removed future recommendations=" + removed
                + ", current kept=" + (currentUuid != null));
    }

    private static String findInsertedUuid(List<PlayerTrack> before, List<PlayerTrack> after,
                                           String trackId) {
        Set<String> oldUuids = new HashSet<>();
        for (PlayerTrack track : before) {
            if (track != null && track.v1() != null) {
                oldUuids.add(track.v1());
            }
        }
        for (PlayerTrack track : after) {
            if (track == null || track.v1() == null || oldUuids.contains(track.v1())) {
                continue;
            }
            if (track.t1() != null && trackId.equals(track.t1().y1())) {
                return track.v1();
            }
        }
        for (PlayerTrack track : after) {
            if (track != null && track.v1() != null && !oldUuids.contains(track.v1())) {
                return track.v1();
            }
        }
        return null;
    }
}
