package com.noticedesk.api.security;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.exception.AuthException;
import com.noticedesk.api.exception.TooManyAttemptsException;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

/**
 * Email + password sign-in, logout and password change.
 *
 * <p>Every failure answers the same "invalid email or password", whether the email is unknown, the password is
 * wrong, the account is disabled or cannot sign in; an unknown email still costs one bcrypt check. After
 * {@code AUTH_LOGIN_MAX_FAILURES} consecutive failures the account (and, in memory, the email) is locked for
 * {@code AUTH_LOCKOUT_MINUTES}; each client address may try {@code AUTH_LOGIN_MAX_ATTEMPTS_PER_IP} times per
 * lockout window.
 */
@Slf4j
@Service
public class AuthService {

    public static final String INVALID_CREDENTIALS = "invalid email or password";
    /** bcrypt reads at most 72 bytes of a password. */
    static final int MAX_PASSWORD_BYTES = 72;

    /** A successful sign-in: the session token to put in the cookie and who signed in. */
    public record LoginResult(String token, AuthClaims claims, String name) {}

    private final AuthStore store;
    private final SessionTokenService tokens;
    private final PasswordEncoder encoder;
    private final LoginRateLimiter limiter;
    private final AppProperties.Auth auth;
    private final Clock clock;
    private final String dummyHash;

    @Autowired
    public AuthService(AuthStore store, SessionTokenService tokens, PasswordEncoder encoder, LoginRateLimiter limiter,
                       AuthSettings settings) {
        this(store, tokens, encoder, limiter, settings.auth(), Clock.systemUTC());
    }

    AuthService(AuthStore store, SessionTokenService tokens, PasswordEncoder encoder, LoginRateLimiter limiter,
                AppProperties.Auth auth, Clock clock) {
        this.store = store;
        this.tokens = tokens;
        this.encoder = encoder;
        this.limiter = limiter;
        this.auth = auth;
        this.clock = clock;
        this.dummyHash = encoder.encode("timing-equaliser-not-a-real-password");
    }

    public static String normaliseEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private Duration lockout() {
        return Duration.ofMinutes(auth.getLockoutMinutes());
    }

    public LoginResult login(String rawEmail, String password, String clientAddress) {
        String email = normaliseEmail(rawEmail);
        if (email.isEmpty() || email.length() > 320 || password == null || password.isEmpty() || password.length() > 1024) {
            throw new AuthException(INVALID_CREDENTIALS);
        }
        String ipKey = "ip:" + (clientAddress == null ? "unknown" : clientAddress);
        String emailKey = "email:" + email;
        if (limiter.isBlocked(ipKey, auth.getLoginMaxAttemptsPerIp(), lockout())
                || limiter.isBlocked(emailKey, auth.getLoginMaxFailures(), lockout())) {
            throw new TooManyAttemptsException(lockout().toSeconds());
        }
        limiter.record(ipKey, lockout());

        Optional<AuthStore.Credential> found = store.findCredentialByEmail(email);
        if (found.isEmpty()) {
            encoder.matches(password, dummyHash);
            limiter.record(emailKey, lockout());
            throw new AuthException(INVALID_CREDENTIALS);
        }
        AuthStore.Credential cred = found.get();
        Instant now = clock.instant();
        if (cred.lockedUntil() != null && cred.lockedUntil().isAfter(now)) {
            throw new TooManyAttemptsException(Duration.between(now, cred.lockedUntil()).toSeconds() + 1);
        }
        if (!encoder.matches(password, cred.passwordHash())) {
            store.recordFailure(cred.userId(), auth.getLoginMaxFailures(), auth.getLockoutMinutes());
            limiter.record(emailKey, lockout());
            log.info("auth: failed sign-in for user={}", cred.userId());
            throw new AuthException(INVALID_CREDENTIALS);
        }
        if (cred.disabled()) {
            log.info("auth: sign-in refused, user={} is disabled", cred.userId());
            throw new AuthException(INVALID_CREDENTIALS);
        }
        AuthStore.SessionState state = store.loadSessionState(cred.userId(), cred.tenantId())
                .orElseThrow(() -> new AuthException(INVALID_CREDENTIALS));
        if (!AuthClaims.FIRM_ROLES.contains(state.role())) {
            log.info("auth: sign-in refused, user={} has role {}", cred.userId(), state.role());
            throw new AuthException(INVALID_CREDENTIALS);
        }
        store.recordSuccess(cred.userId(), cred.tenantId());
        limiter.reset(emailKey);
        String token = tokens.issue(cred.userId(), cred.tenantId(), state.sessionVersion(), now);
        log.info("auth: signed in user={} tenant={}", cred.userId(), cred.tenantId());
        return new LoginResult(token, new AuthClaims(cred.userId(), cred.tenantId(), state.email(), state.role()),
                state.name());
    }

    /** Revokes every session of the signed-in user. */
    public void logout(AuthClaims claims) {
        if (claims != null && claims.userId() != null) {
            store.bumpSessionVersion(claims.userId(), claims.tenantId());
            log.info("auth: signed out user={}", claims.userId());
        }
    }

    /**
     * Changes the signed-in user's password after checking the current one. Every other session of the user ends;
     * the returned token keeps this browser signed in.
     */
    public String changePassword(AuthClaims claims, String currentPassword, String newPassword) {
        String hash = store.findPasswordHash(claims.userId(), claims.tenantId())
                .orElseThrow(() -> new AuthException("sign-in required"));
        if (currentPassword == null || !encoder.matches(currentPassword, hash)) {
            throw new AppValidationException("current password is wrong");
        }
        validateNewPassword(newPassword);
        store.setPasswordHash(claims.userId(), claims.tenantId(), encoder.encode(newPassword));
        AuthStore.SessionState state = store.loadSessionState(claims.userId(), claims.tenantId())
                .orElseThrow(() -> new AuthException("sign-in required"));
        return tokens.issue(claims.userId(), claims.tenantId(), state.sessionVersion(), clock.instant());
    }

    public String hashNewPassword(String password) {
        validateNewPassword(password);
        return encoder.encode(password);
    }

    public void validateNewPassword(String password) {
        if (password == null || password.length() < auth.getMinPasswordLength()) {
            throw new AppValidationException("password must be at least " + auth.getMinPasswordLength() + " characters");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new AppValidationException("password must be at most " + MAX_PASSWORD_BYTES + " bytes");
        }
        if (password.chars().distinct().count() < 5) {
            throw new AppValidationException("password is too simple");
        }
    }

    /**
     * The client address for rate limiting: the socket peer, or the last X-Forwarded-For hop when the peer is a
     * configured trusted proxy (AUTH_TRUSTED_PROXIES).
     */
    public String clientAddress(HttpServletRequest request) {
        String peer = request.getRemoteAddr();
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank() && auth.getTrustedProxies() != null
                && auth.getTrustedProxies().stream().map(String::trim).anyMatch(p -> p.equals(peer))) {
            String[] hops = xff.split(",");
            String last = hops[hops.length - 1].trim();
            if (!last.isEmpty()) return last;
        }
        return peer;
    }
}
