// SPDX-License-Identifier: MIT
package ru.vtosters.lite.core.net;

import android.os.Bundle;

import com.vk.api.sdk.exceptions.VKApiExecutionException;

import org.json.JSONObject;

import java.util.List;

/**
 * BUG-16: typed VK captcha data. VK returns it with error 14; the import flow stops,
 * persists the challenge and asks the user for one manual answer. No OCR, no anti-captcha
 * services and no automatic retry loops.
 */
public final class CaptchaChallenge {
    public final String apiMethod;
    public final String sid;
    public final String imageUrl;
    public final String validationUrl;
    public final String confirmationText;

    public CaptchaChallenge(String apiMethod, String sid, String imageUrl,
                            String validationUrl, String confirmationText) {
        this.apiMethod = safe(apiMethod);
        this.sid = safe(sid);
        this.imageUrl = safe(imageUrl);
        this.validationUrl = safe(validationUrl);
        this.confirmationText = safe(confirmationText);
    }

    public static CaptchaChallenge fromFields(
            int code,
            String apiMethod,
            String sid,
            String imageUrl,
            String validationUrl,
            String confirmationText
    ) {
        if (code != RateLimiter.ERROR_CAPTCHA) {
            return null;
        }
        CaptchaChallenge challenge = new CaptchaChallenge(
                apiMethod, sid, imageUrl, validationUrl, confirmationText);
        if (challenge.sid.isEmpty()
                && challenge.imageUrl.isEmpty()
                && challenge.validationUrl.isEmpty()) {
            return null;
        }
        return challenge;
    }

    /** Finds a typed challenge in an error or its cause chain, including batched execute errors. */
    public static CaptchaChallenge from(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof RateLimiter.CaptchaRequiredException) {
                CaptchaChallenge challenge = ((RateLimiter.CaptchaRequiredException) current).challenge();
                if (challenge != null) {
                    return challenge;
                }
            }
            if (current instanceof VKApiExecutionException) {
                CaptchaChallenge challenge = from((VKApiExecutionException) current);
                if (challenge != null) {
                    return challenge;
                }
            }
            current = current.getCause();
        }
        return null;
    }

    private static CaptchaChallenge from(VKApiExecutionException error) {
        if (error == null) {
            return null;
        }
        String sid = error.c();
        String image = error.b();
        String validation = error.l();
        String confirmation = error.k();
        Bundle extra = error.h();
        if (extra != null) {
            // h() is the raw bundle; fall back to it if a named accessor is empty in an older SDK.
            if (sid.isEmpty()) {
                sid = extra.getString("captcha_sid", "");
            }
            if (image.isEmpty()) {
                image = extra.getString("captcha_img", "");
            }
            if (validation.isEmpty()) {
                validation = extra.getString("validation_url", "");
            }
            if (confirmation.isEmpty()) {
                confirmation = extra.getString("confirmation_text", "");
            }
        }
        CaptchaChallenge challenge = fromFields(
                error.d(), error.a(), sid, image, validation, confirmation);
        if (challenge != null) {
            return challenge;
        }
        List<VKApiExecutionException> inner = error.g();
        if (inner != null) {
            for (VKApiExecutionException item : inner) {
                challenge = from(item);
                if (challenge != null) {
                    return challenge;
                }
            }
        }
        return null;
    }

    public boolean hasSid() {
        return !sid.isEmpty();
    }

    public boolean hasImage() {
        return !imageUrl.isEmpty();
    }

    public boolean hasValidationUrl() {
        return !validationUrl.isEmpty();
    }

    public String toJson() {
        try {
            JSONObject json = new JSONObject();
            json.put("api_method", apiMethod);
            json.put("sid", sid);
            json.put("img", imageUrl);
            json.put("validation_url", validationUrl);
            json.put("confirmation", confirmationText);
            return json.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static CaptchaChallenge fromJson(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            JSONObject json = new JSONObject(value);
            CaptchaChallenge challenge = new CaptchaChallenge(
                    json.optString("api_method", ""),
                    json.optString("sid", ""),
                    json.optString("img", ""),
                    json.optString("validation_url", ""),
                    json.optString("confirmation", "")
            );
            return challenge.sid.isEmpty()
                    && challenge.imageUrl.isEmpty()
                    && challenge.validationUrl.isEmpty() ? null : challenge;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }

    /** One user answer for the request method that produced the challenge. */
    public static final class Answer {
        public final String sid;
        public final String key;
        public final String apiMethod;

        public Answer(String sid, String key, String apiMethod) {
            this.sid = safe(sid);
            this.key = key == null ? "" : key.trim();
            this.apiMethod = safe(apiMethod);
        }

        public Answer(CaptchaChallenge challenge, String key) {
            this(challenge == null ? "" : challenge.sid, key,
                    challenge == null ? "" : challenge.apiMethod);
        }

        public boolean valid() {
            return !sid.isEmpty() && !key.isEmpty();
        }

        public boolean matches(String method) {
            if (!valid()) {
                return false;
            }
            if (apiMethod.isEmpty()) {
                return true;
            }
            return method != null && apiMethod.equalsIgnoreCase(method.trim());
        }
    }
}
