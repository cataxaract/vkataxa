// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.spotify;

import com.vk.dto.music.MusicTrack;

import ru.vtosters.lite.music.repository.MusicBulkService;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class MusicDedupeDeletion {
    private MusicDedupeDeletion() {
    }

    static Set<String> protectedUids(MusicDedupe.Section section) {
        Set<String> result = new HashSet<>();
        for (MusicDedupe.Group group : section.exact) {
            result.addAll(trackUids(group.tracks));
        }
        return result;
    }

    static boolean removesAllDistinct(Map<MusicDedupe.Section, List<MusicTrack>> selected) {
        for (Map.Entry<MusicDedupe.Section, List<MusicTrack>> entry : selected.entrySet()) {
            Set<String> chosen = trackUids(entry.getValue());
            List<MusicDedupe.Group> groups = new ArrayList<>(entry.getKey().exact);
            groups.addAll(entry.getKey().similar);
            for (MusicDedupe.Group group : groups) {
                Set<String> versions = trackUids(group.tracks);
                if (!versions.isEmpty() && chosen.containsAll(versions)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Set<String> trackUids(List<MusicTrack> tracks) {
        Set<String> result = new HashSet<>();
        for (MusicTrack track : tracks) {
            result.add(track.y1());
        }
        return result;
    }

    static void remove(Iterator<Map.Entry<MusicDedupe.Section, List<MusicTrack>>> sections,
                       BooleanSupplier active, Consumer<String> result) {
        removeNext(sections, active, result, 0, 0);
    }

    private static void removeNext(Iterator<Map.Entry<MusicDedupe.Section, List<MusicTrack>>> sections,
                                   BooleanSupplier active, Consumer<String> result, int ok, int failed) {
        if (!active.getAsBoolean()) {
            return;
        }
        String summary = "Удалено: " + ok + ". Ошибок: " + failed;
        if (!sections.hasNext()) {
            result.accept(summary);
            return;
        }
        Map.Entry<MusicDedupe.Section, List<MusicTrack>> entry = sections.next();
        MusicDedupe.Section section = entry.getKey();
        if (section.account != VkPlaylistApi.currentUserId()) {
            result.accept("Аккаунт сменился. Удаление остановлено. " + summary);
            return;
        }
        MusicBulkService.Action action = section.myMusic
                ? MusicBulkService.Action.REMOVE_FROM_MY_MUSIC
                : MusicBulkService.Action.REMOVE_FROM_PLAYLIST;
        String playlistId = section.myMusic ? null : section.ownerId + "_" + section.playlistId;
        boolean started = MusicBulkService.start(entry.getValue(), action, playlistId,
                new MusicBulkService.Listener() {
                    @Override
                    public void onProgress(int done, int total) {
                    }

                    @Override
                    public void onFinished(int removed, int errors, boolean canceled, boolean captcha) {
                        if (!active.getAsBoolean()) {
                            return;
                        }
                        int totalOk = ok + removed;
                        int totalFailed = failed + errors;
                        if (captcha || canceled) {
                            String reason = captcha ? "VK запросил капчу. Удаление остановлено."
                                    : "Удаление остановлено.";
                            result.accept(reason + " Удалено: " + totalOk + ". Ошибок: " + totalFailed);
                        } else {
                            removeNext(sections, active, result, totalOk, totalFailed);
                        }
                    }
                });
        if (!started) {
            result.accept("Не удалось запустить удаление. " + summary);
        }
    }
}
