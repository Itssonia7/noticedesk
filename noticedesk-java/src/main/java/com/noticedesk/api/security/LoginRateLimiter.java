package com.noticedesk.api.security;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory fixed-window counters for sign-in attempts, per client address and per email. They complement the
 * per-account lockout stored in the database: they also cover emails that have no account (so a locked and an
 * unknown email look the same) and throttle one address trying many emails. Per instance, not shared.
 */
@Component
public class LoginRateLimiter {

    private record Window(Instant start, int count) {}

    private static final int MAX_KEYS = 50_000;

    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final Clock clock;

    public LoginRateLimiter() {
        this(Clock.systemUTC());
    }

    LoginRateLimiter(Clock clock) {
        this.clock = clock;
    }

    /** True when {@code key} has reached {@code max} within the current window. */
    public boolean isBlocked(String key, int max, Duration window) {
        Window w = windows.get(key);
        return w != null && !expired(w, window) && w.count() >= max;
    }

    public void record(String key, Duration window) {
        if (windows.size() > MAX_KEYS) prune(window);
        Instant now = clock.instant();
        windows.compute(key, (k, w) -> w == null || expired(w, window) ? new Window(now, 1) : new Window(w.start(), w.count() + 1));
    }

    public void reset(String key) {
        windows.remove(key);
    }

    private boolean expired(Window w, Duration window) {
        return !w.start().plus(window).isAfter(clock.instant());
    }

    private void prune(Duration window) {
        windows.entrySet().removeIf(e -> expired(e.getValue(), window));
    }
}
