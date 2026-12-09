// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.smart;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure MU-17 decisions. Kept free of Android and player classes so it can be checked with
 * fake ids on the JVM.
 */
public final class SmartShufflePlanner {
    public static final int MAX_SESSION_INSERTS = 50;
    public static final int LOOKAHEAD = 15;

    private SmartShufflePlanner() {
    }

    static List<String> anchors(List<String> source, int first, int phase, int interval) {
        List<String> result = new ArrayList<>();
        int end = Math.min(source.size(), first + LOOKAHEAD);
        for (int i = first; i < end; i++) {
            if (i % interval == phase) result.add(source.get(i));
        }
        return result;
    }

    public static boolean shouldRequest(int sourceSinceInsert, int interval, boolean pending,
                                        boolean stopped, int inserted, int maxInserts) {
        return !pending
                && !stopped
                && interval > 0
                && sourceSinceInsert >= interval
                && inserted < maxInserts;
    }

    public static int maxInserts(int sourceCount) {
        if (sourceCount <= 0) {
            return 0;
        }
        return Math.min(MAX_SESSION_INSERTS, sourceCount);
    }

    public static List<String> pickCandidateIds(List<String> candidateIds, Set<String> excluded,
                                                Set<String> seen, int limit) {
        List<String> result = new ArrayList<>();
        if (candidateIds == null || limit <= 0) {
            return result;
        }
        Set<String> localSeen = new HashSet<>();
        if (seen != null) {
            localSeen.addAll(seen);
        }
        for (String id : candidateIds) {
            if (id == null || id.isEmpty()) {
                continue;
            }
            if (excluded != null && excluded.contains(id)) {
                continue;
            }
            if (!localSeen.add(id)) {
                continue;
            }
            result.add(id);
            if (result.size() >= limit) {
                break;
            }
        }
        return result;
    }
}
