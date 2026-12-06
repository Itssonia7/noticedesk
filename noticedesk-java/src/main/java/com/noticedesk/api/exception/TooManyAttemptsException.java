package com.noticedesk.api.exception;

import java.util.Map;

public class TooManyAttemptsException extends AppException {
    public TooManyAttemptsException(long retryAfterSeconds) {
        super("too many sign-in attempts; try again later", "too_many_attempts", 429,
                Map.of("retry_after_seconds", retryAfterSeconds));
    }
}
