// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.spotify;

import org.json.JSONObject;

final class SpotifyErrors {
    private SpotifyErrors() {
    }

    static String describe(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        try {
            JSONObject json = new JSONObject(raw);
            JSONObject error = json.optJSONObject("error");
            String message = error == null
                    ? json.optString("error_description", "")
                    : error.optString("message", "");
            if (message.isEmpty()) {
                message = json.optString("error", "");
            }
            message = message.trim();
            if (message.isEmpty()) {
                return "";
            }
            if (message.length() > 200) {
                message = message.substring(0, 200);
            }
            return ": " + message;
        } catch (Exception ignored) {
            return "";
        }
    }
}
