// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.spotify;

final class CsvImportStatus {
    private CsvImportStatus() {
    }

    static String reason(String status) {
        if ("paused_captcha".equals(status)) {
            return "VK запрашивает подтверждение (капча)";
        }
        if ("paused_flood".equals(status)) {
            return "VK временно ограничил запросы";
        }
        if ("paused_budget".equals(status)) {
            return "Исчерпан часовой лимит добавлений";
        }
        return "";
    }

    static String savedProgress(String status, int added, int notFound, int total) {
        String counts = "Добавлено: " + added + " · не найдено: " + notFound
                + " · в задании: " + total;
        String reason = reason(status);
        return reason.isEmpty() ? counts : counts + "\n" + reason;
    }
}
