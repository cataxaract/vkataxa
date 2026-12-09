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
import java.util.LinkedHashMap;
import java.util.Collections;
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
import ru.vtosters.lite.music.spotify.VkPlaylistApi;
import ru.vtosters.lite.utils.music.MusicTrackUtils;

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
    private static final int MAX_BATCHES = 12;
    private final Map<String, MusicTrack> pool = new LinkedHashMap<>();
    private final Set<String> playlistTrackIds = new HashSet<>();
    private final Set<String> sourceUuids = new HashSet<>();
    private final Set<String> usedSeeds = new HashSet<>();
    private List<MusicTrack> playlistSeeds = Collections.emptyList();
    private String sourceContext;
    private int phase = -1;
    private int batches;
    private boolean playlistRead;
    private int insertedCount;
    private int maxInserts;
    private int failures;
    private volatile int generation;
    private String lastTrackUuid;
    private String stopReason;
    private WeakReference<Runnable> stopListener = new WeakReference<>(null);
    private WeakReference<Runnable> marksListener = new WeakReference<>(null);
    private Set<String> plannedAnchors = Collections.emptySet();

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
        resetPlan();
        insertedCount = 0;
        failures = 0;
        pending = false;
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
        updateMarks(Collections.emptyList());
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

    public Set<String> plannedRecommendationAnchors() {
        return plannedAnchors;
    }

    public void setMarksListener(Runnable listener) {
        marksListener = new WeakReference<>(listener);
    }

    private void updateMarks(List<String> anchors) {
        plannedAnchors = Collections.unmodifiableSet(new HashSet<>(anchors));
        Runnable listener = marksListener.get();
        if (listener != null) listener.run();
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
                    updatePlan();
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
            updateMarks(Collections.emptyList());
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
        updatePlan();
    }

    private void resetPlan() {
        pool.clear();
        playlistTrackIds.clear();
        sourceUuids.clear();
        usedSeeds.clear();
        playlistSeeds = Collections.emptyList();
        sourceContext = null;
        phase = -1;
        batches = 0;
        playlistRead = false;
    }

    private void updatePlan() {
        if (!active || stopped || inserting || removing || account != AccountManagerUtils.getUserId()) return;
        PlayerTrack current = SmartShuffleQueueBridge.current();
        if (current == null || current.v1() == null) return;
        List<PlayerTrack> queue = SmartShuffleQueueBridge.queue();
        var player = SmartShuffleQueueBridge.player();
        String context = player == null || player.j() == null ? "" : player.j().u1();
        // VK can update the launch context while keeping the same playback queue.
        // Track UUIDs identify an actual replacement of the source.
        if (!sourceUuids.isEmpty()
                && queue.stream().noneMatch(track -> track != null && sourceUuids.contains(track.v1()))) {
            generation++;
            pending = false;
            removeFutureInsertions();
            resetPlan();
            insertedUuids.clear();
            insertedTrackIds.clear();
            seenCandidateIds.clear();
            insertedCount = 0;
            failures = 0;
            queue = SmartShuffleQueueBridge.queue();
        }
        if (sourceContext == null || sourceContext.isEmpty()) sourceContext = context;
        List<String> source = new ArrayList<>();
        List<MusicTrack> seeds = new ArrayList<>();
        List<String> future = new ArrayList<>();
        boolean reachedCurrent = false;
        int first = -1;
        sourceUuids.clear();
        sourceTrackIds.clear();
        sourceTrackIds.addAll(playlistTrackIds);
        for (PlayerTrack entry : queue) {
            if (entry == null || entry.t1() == null || entry.v1() == null) continue;
            String uuid = entry.v1();
            if (insertedUuids.contains(uuid)) {
                if (reachedCurrent) future.add(uuid);
                if (uuid.equals(current.v1())) {
                    reachedCurrent = true;
                    first = source.size();
                }
            } else {
                if (uuid.equals(current.v1())) {
                    reachedCurrent = true;
                    first = source.size();
                }
                source.add(uuid);
                seeds.add(entry.t1());
                sourceUuids.add(uuid);
                sourceTrackIds.add(entry.t1().y1());
            }
        }
        if (first < 0 || source.isEmpty()) return;
        if (phase < 0) phase = first % interval;
        maxInserts = SmartShufflePlanner.maxInserts(sourceTrackIds.size());
        List<String> anchors = SmartShufflePlanner.anchors(source, first, phase, interval);
        reconcile(current.v1(), anchors, future);
        int missing = anchors.size() - future.size();
        if (missing > 0 && !pending && insertedCount < maxInserts && batches < MAX_BATCHES) {
            requestCandidates(seeds);
        }
        updateMarks(pending && missing > 0
                ? anchors.subList(future.size(), anchors.size()) : Collections.emptyList());
    }

    private void reconcile(String current, List<String> anchors, List<String> future) {
        int beforeCount = insertedCount;
        inserting = true;
        try {
            for (int i = future.size() - 1; i >= anchors.size(); i--) {
                SmartShuffleQueueBridge.remove(future.remove(i));
            }
            for (int i = 0; i < anchors.size(); i++) {
                String anchor = anchors.get(i);
                if (i < future.size()) {
                    if (!moveAfter(future.get(i), anchor, current)) return;
                    continue;
                }
                if (insertedCount >= maxInserts) return;
                MusicTrack entry = takeCandidate();
                if (entry == null) return;
                List<PlayerTrack> before = SmartShuffleQueueBridge.queue();
                if (!SmartShuffleQueueBridge.insertAfterCurrent(entry)) return;
                String uuid = findInsertedUuid(before, SmartShuffleQueueBridge.queue(), entry.y1());
                if (uuid == null) return;
                insertedUuids.add(uuid);
                if (!moveAfter(uuid, anchor, current)) {
                    SmartShuffleQueueBridge.remove(uuid);
                    return;
                }
                future.add(uuid);
                insertedTrackIds.add(entry.y1());
                seenCandidateIds.add(entry.y1());
                insertedCount++;
            }
        } finally {
            inserting = false;
            if (insertedCount != beforeCount) {
                VtLog.i(TAG, "planned recommendations: added=" + (insertedCount - beforeCount)
                        + ", horizon=" + SmartShufflePlanner.LOOKAHEAD);
            }
        }
    }

    private MusicTrack takeCandidate() {
        var entries = pool.entrySet().iterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            entries.remove();
            if (!sourceTrackIds.contains(entry.getKey()) && !seenCandidateIds.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static int queueIndex(List<PlayerTrack> queue, String uuid) {
        for (int i = 0; i < queue.size(); i++) {
            if (queue.get(i) != null && uuid.equals(queue.get(i).v1())) return i;
        }
        return -1;
    }

    private static boolean moveAfter(String uuid, String anchor, String current) {
        List<PlayerTrack> queue = SmartShuffleQueueBridge.queue();
        int from = queueIndex(queue, uuid);
        int after = queueIndex(queue, anchor);
        if (from < 0 || after < 0) return false;
        if (from == after + 1) return true;
        int target = from < after ? after : after + 1;
        return target < queue.size() && SmartShuffleQueueBridge.move(uuid, queue.get(target).v1(), current);
    }

    private void requestCandidates(List<MusicTrack> queueSeeds) {
        pending = true;
        batches++;
        final int requestGeneration = generation;
        final int requestAccount = account;
        final String context = sourceContext;
        final boolean readPlaylist = !playlistRead;
        final List<MusicTrack> cachedSeeds = playlistSeeds.isEmpty() ? queueSeeds : playlistSeeds;
        final Set<String> alreadyUsed = new HashSet<>(usedSeeds);
        playlistRead = true;
        executor.execute(() -> {
            try {
                List<MusicTrack> full = readPlaylist ? loadSourcePlaylist(requestAccount, context)
                        : Collections.emptyList();
                List<MusicTrack> seeds = contextualSeeds(full.isEmpty() ? cachedSeeds : full, alreadyUsed);
                List<List<MusicTrack>> responses = new ArrayList<>();
                for (MusicTrack seed : seeds) {
                    if (AccountManagerUtils.getUserId() != requestAccount || requestGeneration != generation) return;
                    responses.add(recommendations.load(seed));
                }
                main.post(() -> onCandidates(requestGeneration, full, seeds, responses));
            } catch (RateLimiter.CaptchaRequiredException error) {
                main.post(() -> onFailure(requestGeneration, true, error));
            } catch (VKApiExecutionException error) {
                boolean stop = RateLimiter.isCaptcha(error.d()) || RateLimiter.isFloodLike(error.d());
                main.post(() -> onFailure(requestGeneration, stop, error));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                main.post(() -> onFailure(requestGeneration, true, error));
            } catch (Exception error) {
                main.post(() -> onFailure(requestGeneration, false, error));
            }
        });
    }

    private static List<MusicTrack> loadSourcePlaylist(int account, String context) throws Exception {
        if (context == null || !context.matches("-?[0-9]+_[1-9][0-9]*")) return Collections.emptyList();
        String[] parts = context.split("_", 2);
        try {
            return VkPlaylistApi.getPlaylistTracks(account, Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
        } catch (VKApiExecutionException error) {
            if (RateLimiter.isCaptcha(error.d()) || RateLimiter.isFloodLike(error.d())) throw error;
            return Collections.emptyList();
        }
    }

    private static List<MusicTrack> contextualSeeds(List<MusicTrack> source, Set<String> used) {
        List<MusicTrack> result = new ArrayList<>();
        Set<String> artists = new HashSet<>();
        if (source.isEmpty()) return result;
        for (int offset = 0; offset < source.size() && result.size() < 3; offset++) {
            for (int group = 0; group < 3 && result.size() < 3; group++) {
                int start = group * source.size() / 3;
                int end = (group + 1) * source.size() / 3;
                if (start + offset >= end) continue;
                MusicTrack track = source.get(start + offset);
                if (track != null && track.y1() != null && !track.y1().isEmpty() && !used.contains(track.y1())
                        && artists.add(MusicTrackUtils.getArtists(track))) result.add(track);
            }
        }
        return result;
    }

    private void onCandidates(int requestGeneration, List<MusicTrack> full, List<MusicTrack> seeds,
                              List<List<MusicTrack>> responses) {
        if (requestGeneration != generation || !active || !pending) return;
        pending = false;
        updateMarks(Collections.emptyList());
        if (account != AccountManagerUtils.getUserId() || !SmartShuffleQueueBridge.isShuffled()) {
            deactivate();
            return;
        }
        if (!full.isEmpty()) playlistSeeds = full;
        for (MusicTrack seed : seeds) usedSeeds.add(seed.y1());
        for (MusicTrack track : full) if (track != null) playlistTrackIds.add(track.y1());
        sourceTrackIds.addAll(playlistTrackIds);
        int largest = 0;
        for (List<MusicTrack> response : responses) largest = Math.max(largest, response.size());
        for (int i = 0; i < largest; i++) {
            for (List<MusicTrack> response : responses) {
                if (i >= response.size()) continue;
                MusicTrack track = response.get(i);
                String id = track == null ? null : track.y1();
                if (id != null && !id.isEmpty() && !track.D1()
                        && !sourceTrackIds.contains(id) && !seenCandidateIds.contains(id)) pool.putIfAbsent(id, track);
            }
        }
        if (seeds.isEmpty()) return;
        if (pool.isEmpty()) {
            if (++failures >= 2) stopRecommendations("Умное перемешивание остановлено: нет новых рекомендаций");
            return;
        }
        failures = 0;
        updatePlan();
    }
    private void onFailure(int requestGeneration, boolean stop, Throwable error) {
        if (requestGeneration != generation) {
            return;
        }
        pending = false;
        updateMarks(Collections.emptyList());
        failures++;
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
        return null;
    }
}
