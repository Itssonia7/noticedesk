package com.noticedesk.api.security;

import com.noticedesk.api.config.AppProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/**
 * Checks the sign-in settings at startup and resolves the session signing secret.
 *
 * <p>Strict mode applies whenever {@code ENVIRONMENT} is not development/test, or a {@code prod} /
 * {@code production} Spring profile is active. In strict mode the app refuses to start when the signing secret
 * is missing, shorter than 32 bytes or a known default, when the session cookie is not Secure, or when the
 * development header bypass is switched on. Outside strict mode a missing secret is replaced by a random one
 * (sessions then end when the app restarts).
 */
@Slf4j
@Component
public class AuthSettings {

    static final int MIN_SECRET_BYTES = 32;

    /** Secrets that must never sign production sessions (placeholders from docs and examples, common defaults). */
    static final Set<String> KNOWN_DEFAULT_SECRETS = Set.of(
            "changeme", "change-me", "change_me", "secret", "dev", "development", "test", "password", "noticedesk",
            "replace-me", "replace-with-a-long-random-secret", "replace-with-at-least-32-random-bytes",
            "your-secret-here", "dev-session-secret-not-for-production-use");

    private static final Set<String> PRODUCTION_PROFILES = Set.of("prod", "production");

    private final AppProperties.Auth auth;
    private final boolean strict;
    private final boolean productionProfile;
    private final byte[] signingSecret;

    public AuthSettings(AppProperties properties, Environment environment) {
        this.auth = properties.getAuth();
        this.productionProfile = Arrays.stream(environment.getActiveProfiles())
                .map(p -> p.toLowerCase(Locale.ROOT))
                .anyMatch(PRODUCTION_PROFILES::contains);
        this.strict = productionProfile || !properties.isDevelopmentEnvironment();
        validate(properties);
        this.signingSecret = resolveSecret();
    }

    private void validate(AppProperties properties) {
        if (auth.isDevHeadersEnabled() && strict) {
            throw new IllegalStateException("AUTH_DEV_HEADERS_ENABLED=true is refused: the dev header bypass only "
                    + "runs with ENVIRONMENT=development or test and no production profile (environment="
                    + properties.getEnvironment() + ")");
        }
        if (strict) {
            String problem = secretProblem(auth.getSessionSecret());
            if (problem != null) {
                throw new IllegalStateException("AUTH_SESSION_SECRET " + problem
                        + ": set a random value of at least " + MIN_SECRET_BYTES + " bytes (e.g. openssl rand -base64 48)");
            }
            if (!auth.isCookieSecure()) {
                throw new IllegalStateException("AUTH_COOKIE_SECURE=false is refused outside development/test");
            }
        }
        if (auth.getSessionTtlMinutes() == null || auth.getSessionTtlMinutes() < 1) {
            throw new IllegalStateException("AUTH_SESSION_TTL_MINUTES must be at least 1");
        }
        if (auth.getSessionMaxHours() == null || auth.getSessionMaxHours() < 1) {
            throw new IllegalStateException("AUTH_SESSION_MAX_HOURS must be at least 1");
        }
        if (auth.isDevHeadersEnabled()) {
            log.warn("auth: X-Dev-* header sign-in is ENABLED (development only); never use this setting on a server");
        }
    }

    /** Why this secret may not sign production sessions, or null when it is acceptable. */
    static String secretProblem(String secret) {
        if (secret == null || secret.isBlank()) return "is missing";
        String trimmed = secret.trim();
        if (KNOWN_DEFAULT_SECRETS.contains(trimmed.toLowerCase(Locale.ROOT))) return "is a known default value";
        if (trimmed.chars().distinct().count() <= 4) return "is not random";
        if (trimmed.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            return "is shorter than " + MIN_SECRET_BYTES + " bytes";
        }
        return null;
    }

    private byte[] resolveSecret() {
        String configured = auth.getSessionSecret();
        if (configured != null && !configured.isBlank()) {
            byte[] bytes = configured.trim().getBytes(StandardCharsets.UTF_8);
            if (bytes.length < MIN_SECRET_BYTES) {
                // HMAC-SHA256 needs a 256-bit key in every environment
                throw new IllegalStateException("AUTH_SESSION_SECRET is shorter than " + MIN_SECRET_BYTES + " bytes");
            }
            String problem = secretProblem(configured);
            if (problem != null) {
                log.warn("auth: AUTH_SESSION_SECRET {}; acceptable only in development", problem);
            }
            return bytes;
        }
        byte[] random = new byte[48];
        new SecureRandom().nextBytes(random);
        log.warn("auth: AUTH_SESSION_SECRET is not set; using a random secret for this run (development only, "
                + "every session ends when the app restarts)");
        return random;
    }

    public byte[] signingSecret() {
        return signingSecret.clone();
    }

    public boolean isStrict() {
        return strict;
    }

    public boolean isProductionProfile() {
        return productionProfile;
    }

    public AppProperties.Auth auth() {
        return auth;
    }
}
