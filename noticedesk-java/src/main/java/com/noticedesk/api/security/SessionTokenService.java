package com.noticedesk.api.security;

import com.noticedesk.api.config.AppProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

/**
 * Issues and verifies session tokens: compact JWTs signed with HMAC-SHA256 under {@code AUTH_SESSION_SECRET},
 * carried in an HttpOnly, Secure, SameSite=Strict cookie.
 *
 * <p>Verification checks the signature (HS256 only), expiry, issuer and audience. The token names the user,
 * the firm and the credential's session version; the request filter then checks that version against the
 * database so logout, a password change or disabling the user revokes the token at once.
 */
@Component
public class SessionTokenService {

    /** A verified token's contents. */
    public record SessionToken(String userId, String tenantId, int sessionVersion, Instant issuedAt,
                               Instant expiresAt, Instant authTime) {}

    private static final String CLAIM_TENANT = "tid";
    private static final String CLAIM_VERSION = "sv";
    private static final String CLAIM_AUTH_TIME = "auth_time";
    private static final long CLOCK_SKEW_SECONDS = 30;

    private final SecretKey key;
    private final AppProperties.Auth auth;
    private final Clock clock;

    @Autowired
    public SessionTokenService(AuthSettings settings) {
        this(settings.signingSecret(), settings.auth(), Clock.systemUTC());
    }

    SessionTokenService(byte[] secret, AppProperties.Auth auth, Clock clock) {
        this.key = Keys.hmacShaKeyFor(secret);
        this.auth = auth;
        this.clock = clock;
    }

    public Duration ttl() {
        return Duration.ofMinutes(auth.getSessionTtlMinutes());
    }

    public String issue(String userId, String tenantId, int sessionVersion, Instant authTime) {
        Instant now = clock.instant();
        return Jwts.builder()
                .id(UUID.randomUUID().toString())
                .subject(userId)
                .issuer(auth.getIssuer())
                .audience().add(auth.getAudience()).and()
                .claim(CLAIM_TENANT, tenantId)
                .claim(CLAIM_VERSION, sessionVersion)
                .claim(CLAIM_AUTH_TIME, authTime.getEpochSecond())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(ttl())))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    /** The verified token, or empty when the signature, expiry, issuer, audience or shape is wrong. */
    public Optional<SessionToken> verify(String token) {
        if (token == null || token.isBlank() || token.length() > 4096) return Optional.empty();
        try {
            Claims c = Jwts.parser()
                    .verifyWith(key)
                    .requireIssuer(auth.getIssuer())
                    .requireAudience(auth.getAudience())
                    .clockSkewSeconds(CLOCK_SKEW_SECONDS)
                    .clock(() -> Date.from(clock.instant()))
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            String userId = c.getSubject();
            String tenantId = c.get(CLAIM_TENANT, String.class);
            Object version = c.get(CLAIM_VERSION);
            Object authTime = c.get(CLAIM_AUTH_TIME);
            if (userId == null || tenantId == null || !(version instanceof Number) || !(authTime instanceof Number)
                    || c.getIssuedAt() == null || c.getExpiration() == null) {
                return Optional.empty();
            }
            UUID.fromString(userId);
            UUID.fromString(tenantId);
            Instant auth = Instant.ofEpochSecond(((Number) authTime).longValue());
            if (auth.plus(Duration.ofHours(this.auth.getSessionMaxHours())).isBefore(clock.instant())) {
                return Optional.empty();
            }
            return Optional.of(new SessionToken(userId, tenantId, ((Number) version).intValue(), c.getIssuedAt().toInstant(),
                    c.getExpiration().toInstant(), auth));
        } catch (JwtException | IllegalArgumentException | ClassCastException e) {
            return Optional.empty();
        }
    }

    /** True when a valid token has used up half of its lifetime and the sign-in is still within its maximum age. */
    public boolean shouldRefresh(SessionToken token) {
        Instant now = clock.instant();
        Duration age = Duration.between(token.issuedAt(), now);
        boolean withinMax = token.authTime().plus(Duration.ofHours(auth.getSessionMaxHours())).isAfter(now);
        return withinMax && age.compareTo(ttl().dividedBy(2)) >= 0;
    }

    public ResponseCookie sessionCookie(String token) {
        return ResponseCookie.from(auth.getCookieName(), token)
                .httpOnly(true)
                .secure(auth.isCookieSecure())
                .sameSite("Strict")
                .path("/")
                .maxAge(ttl())
                .build();
    }

    public ResponseCookie clearedCookie() {
        return ResponseCookie.from(auth.getCookieName(), "")
                .httpOnly(true)
                .secure(auth.isCookieSecure())
                .sameSite("Strict")
                .path("/")
                .maxAge(0)
                .build();
    }

    public String cookieName() {
        return auth.getCookieName();
    }
}
