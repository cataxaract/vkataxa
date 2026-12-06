// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.spotify;

import com.vk.dto.music.MusicTrack;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ru.vtosters.lite.music.wave.TrackMatcher;

/**
 * MU-20: add-only CSV diff for the preview dialog.
 *
 * <p>The diff is based on the stable source ids produced by {@link CsvPlaylistParser} and on the
 * mapping saved by the previous import (source id -> VK track uid). A CSV track that was never
 * mapped falls back to an exact normalized title lookup in the target, so a fresh file imported
 * into an existing playlist still gets a useful estimate without calling audio.search.</p>
 *
 * <p>The plan never removes anything: {@link #extraInTarget} only reports VK tracks that are not
 * present in the CSV, because add-only keeps them.</p>
 */
public final class CsvSyncPlan {
    public final int csvTracks;
    public final int targetTracks;
    public final int exactInTarget;
    public final int titleInTarget;
    public final int toAdd;
    public final int extraInTarget;
    public final boolean sameHash;
    public final boolean partial;

    private CsvSyncPlan(int csvTracks, int targetTracks, int exactInTarget, int titleInTarget,
                        int toAdd, int extraInTarget, boolean sameHash, boolean partial) {
        this.csvTracks = csvTracks;
        this.targetTracks = targetTracks;
        this.exactInTarget = exactInTarget;
        this.titleInTarget = titleInTarget;
        this.toAdd = toAdd;
        this.extraInTarget = extraInTarget;
        this.sameHash = sameHash;
        this.partial = partial;
    }

    public int inTarget() {
        return exactInTarget + titleInTarget;
    }

    /** Full preview: stable-id mapping first, then normalized-title matching inside the target. */
    public static CsvSyncPlan compute(List<SpotifyTrack> tracks, CsvSnapshot snapshot,
                                      Map<String, String> mapping, String previousHash,
                                      List<MusicTrack> target) {
        Map<String, String> saved = mapping == null ? Collections.emptyMap() : mapping;
        List<MusicTrack> targetTracks = target == null ? Collections.emptyList() : target;
        Set<String> targetUids = new HashSet<>();
        Map<String, List<MusicTrack>> byTitle = new HashMap<>();
        for (MusicTrack track : targetTracks) {
            if (track == null) {
                continue;
            }
            String uid = track.y1();
            if (uid != null && !uid.isEmpty()) {
                targetUids.add(uid);
            }
            String title = TrackMatcher.normalize(track.f);
            if (!title.isEmpty()) {
                byTitle.computeIfAbsent(title, key -> new ArrayList<>()).add(track);
            }
        }

        Set<String> consumed = new HashSet<>();
        int exact = 0;
        int titleMatches = 0;
        int toAdd = 0;
        if (tracks != null) {
            for (SpotifyTrack csv : tracks) {
                if (csv == null) {
                    toAdd++;
                    continue;
                }
                String mappedUid = csv.id == null ? null : saved.get(csv.id);
                if (mappedUid != null && targetUids.contains(mappedUid)) {
                    exact++;
                    consumed.add(mappedUid);
                    continue;
                }

                TrackMatcher.Result best = null;
                List<MusicTrack> candidates = byTitle.get(TrackMatcher.normalize(csv.title));
                if (candidates != null && !candidates.isEmpty()) {
                    best = TrackMatcher.pickBest(
                            candidates, csv.artist, csv.title, csv.durationSeconds());
                    if (best != null && best.track != null && consumed.contains(best.track.y1())) {
                        best = null;
                    }
                }
                if (TrackMatcher.acceptable(best)) {
                    titleMatches++;
                    consumed.add(best.track.y1());
                } else {
                    toAdd++;
                }
            }
        }

        int extra = Math.max(0, targetUids.size() - consumed.size());
        return new CsvSyncPlan(
                tracks == null ? 0 : tracks.size(),
                targetTracks.size(),
                exact,
                titleMatches,
                toAdd,
                extra,
                sameHash(snapshot, previousHash),
                snapshot != null && snapshot.partial
        );
    }

    /**
     * Pure add-only diff by stable ids only (no Android/VK types). Used by the repeat/reorder
     * check and as the exact part of {@link #compute}.
     */
    public static CsvSyncPlan computeMapped(List<SpotifyTrack> tracks, CsvSnapshot snapshot,
                                            Map<String, String> mapping, String previousHash,
                                            Set<String> targetUids) {
        Map<String, String> saved = mapping == null ? Collections.emptyMap() : mapping;
        Set<String> target = targetUids == null ? Collections.emptySet() : targetUids;
        Set<String> consumed = new HashSet<>();
        int exact = 0;
        int toAdd = 0;
        if (tracks != null) {
            for (SpotifyTrack csv : tracks) {
                String mappedUid = csv == null || csv.id == null ? null : saved.get(csv.id);
                if (mappedUid != null && target.contains(mappedUid)) {
                    exact++;
                    consumed.add(mappedUid);
                } else {
                    toAdd++;
                }
            }
        }
        int extra = Math.max(0, target.size() - consumed.size());
        return new CsvSyncPlan(
                tracks == null ? 0 : tracks.size(),
                target.size(),
                exact,
                0,
                toAdd,
                extra,
                sameHash(snapshot, previousHash),
                snapshot != null && snapshot.partial
        );
    }

    public String preview(String targetLabel) {
        StringBuilder text = new StringBuilder();
        text.append("CSV: ").append(csvTracks).append(" треков");
        if (partial) {
            text.append(" · файл неполный");
        }
        text.append('\n').append(targetLabel).append(": ").append(targetTracks);
        text.append("\nУже есть: ").append(inTarget());
        if (titleInTarget > 0) {
            text.append(" (по названию ").append(titleInTarget).append(")");
        }
        text.append(" · будет добавлено: ").append(toAdd);
        if (extraInTarget > 0) {
            text.append("\nВне CSV: ").append(extraInTarget)
                    .append(" — не удаляются (add-only)");
        }
        if (sameHash) {
            text.append("\nФайл не изменился с прошлой синхронизации");
        }
        return text.toString();
    }

    private static boolean sameHash(CsvSnapshot snapshot, String previousHash) {
        return snapshot != null && previousHash != null && !previousHash.isEmpty()
                && previousHash.equals(snapshot.fileHash);
    }
}
