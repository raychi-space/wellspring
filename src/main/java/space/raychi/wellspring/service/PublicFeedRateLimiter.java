package space.raychi.wellspring.service;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import space.raychi.wellspring.api.ApiException;

/**
 * Bounded, stateless per-IP rate limiter for public post feed & month archive queries.
 * Does not create or touch HttpSession.
 */
@Service
public class PublicFeedRateLimiter {
    private static final long WINDOW_MS = 60_000L;
    private static final int MAX_TRACKED_KEYS = 4_096;
    private static final String OVERFLOW_BUCKET = "__overflow__";

    private record BucketState(long window, int count) {}

    private final int maxRequestsPerMinute;
    private final int maxTrackedKeys;
    private final LongSupplier clockMillis;
    private final ConcurrentHashMap<String, BucketState> buckets = new ConcurrentHashMap<>();
    private final AtomicLong lastSweepWindow = new AtomicLong(-1);

    @Autowired
    public PublicFeedRateLimiter(
            @Value("${raychi.public-feed.max-requests-per-minute:60}") int maxRequestsPerMinute) {
        this(maxRequestsPerMinute, MAX_TRACKED_KEYS, System::currentTimeMillis);
    }

    public PublicFeedRateLimiter(int maxRequestsPerMinute, LongSupplier clockMillis) {
        this(maxRequestsPerMinute, MAX_TRACKED_KEYS, clockMillis);
    }

    public PublicFeedRateLimiter(int maxRequestsPerMinute, int maxTrackedKeys, LongSupplier clockMillis) {
        if (maxRequestsPerMinute < 1) {
            throw new IllegalArgumentException("maxRequestsPerMinute must be >= 1");
        }
        if (maxTrackedKeys < 1) {
            throw new IllegalArgumentException("maxTrackedKeys must be >= 1");
        }
        this.maxRequestsPerMinute = maxRequestsPerMinute;
        this.maxTrackedKeys = maxTrackedKeys;
        this.clockMillis = Objects.requireNonNull(clockMillis);
    }

    public void check(String clientKey) {
        String key = (clientKey == null || clientKey.isBlank()) ? "unknown" : clientKey.trim();
        long currentWindow = clockMillis.getAsLong() / WINDOW_MS;

        // Sweep expired windows at most once per minute window to avoid per-request full scans.
        long previousSweep = lastSweepWindow.get();
        if (previousSweep < currentWindow && lastSweepWindow.compareAndSet(previousSweep, currentWindow)) {
            for (Map.Entry<String, BucketState> entry : buckets.entrySet()) {
                if (entry.getValue().window() < currentWindow) {
                    buckets.remove(entry.getKey(), entry.getValue());
                }
            }
        }

        // Hard capacity cap: unseen keys beyond maxTrackedKeys share the overflow bucket.
        if (!buckets.containsKey(key) && buckets.size() >= maxTrackedKeys) {
            key = OVERFLOW_BUCKET;
        }

        AtomicBoolean allowed = new AtomicBoolean(false);
        buckets.compute(key, (k, existing) -> {
            if (existing == null || existing.window() != currentWindow) {
                allowed.set(true);
                return new BucketState(currentWindow, 1);
            }
            if (existing.count() < maxRequestsPerMinute) {
                allowed.set(true);
                return new BucketState(currentWindow, existing.count() + 1);
            }
            allowed.set(false);
            return existing;
        });

        if (!allowed.get()) {
            throw new ApiException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "PUBLIC_FEED_RATE_LIMITED",
                    "请求过于频繁，请稍后再试。");
        }
    }

    int trackedKeyCount() {
        return buckets.size();
    }
}
