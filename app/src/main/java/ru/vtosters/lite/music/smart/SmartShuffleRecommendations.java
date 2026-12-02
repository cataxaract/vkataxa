// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.smart;

import com.vk.api.audio.AudioGetRecommendations;
import com.vk.api.base.ApiCallback;
import com.vk.api.sdk.exceptions.VKApiExecutionException;
import com.vk.dto.music.MusicTrack;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import ru.vtosters.lite.core.net.RateLimiter;

/**
 * One account-bound VK recommendation request per smart-shuffle insertion. No retries here:
 * captcha/flood are surfaced to the controller, which stops the session.
 */
public final class SmartShuffleRecommendations {
    private static final int LIMIT = 10;
    private static final long TIMEOUT_SECONDS = 20L;

    private final RateLimiter limiter = new RateLimiter(350L);

    public List<MusicTrack> load(MusicTrack seed) throws Exception {
        String target = seed == null ? "" : seed.y1();
        if (target == null) {
            target = "";
        }

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<List<MusicTrack>> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();

        limiter.acquire();
        new AudioGetRecommendations(LIMIT, target)
                .a(new ApiCallback<List<MusicTrack>>() {
                    @Override
                    public void a(List<MusicTrack> tracks) {
                        result.set(tracks);
                        latch.countDown();
                    }

                    @Override
                    public void a(VKApiExecutionException e) {
                        error.set(e);
                        latch.countDown();
                    }
                })
                .a();

        if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw new IOException("recommendations timeout");
        }
        Throwable failure = error.get();
        if (failure != null) {
            if (failure instanceof VKApiExecutionException) {
                int code = ((VKApiExecutionException) failure).d();
                if (RateLimiter.isCaptcha(code)) {
                    throw new RateLimiter.CaptchaRequiredException();
                }
                if (RateLimiter.isFloodControl(code)) {
                    limiter.onFloodControl();
                }
            }
            if (failure instanceof Exception) {
                throw (Exception) failure;
            }
            throw new IOException(failure);
        }
        limiter.onSuccess();
        List<MusicTrack> tracks = result.get();
        return tracks == null ? new ArrayList<>() : tracks;
    }
}
