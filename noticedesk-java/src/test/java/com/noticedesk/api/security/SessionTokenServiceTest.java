package com.noticedesk.api.security;

import com.noticedesk.api.config.AppProperties;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseCookie;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.*;

class SessionTokenServiceTest {

    static final byte[] SECRET = "test-only-signing-secret-0123456789abcdefghij".getBytes(StandardCharsets.UTF_8);
    static final String USER = "00000000-0000-4000-8000-0000000000a1";
    static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");

    static SessionTokenService service(byte[] secret, Instant now) {
        return new SessionTokenService(secret, new AppProperties.Auth(), Clock.fixed(now, ZoneOffset.UTC));
    }

    @Test
    void issuedTokenVerifiesWithItsClaims() {
        String token = service(SECRET, T0).issue(USER, TENANT, 3, T0);
        var verified = service(SECRET, T0.plusSeconds(60)).verify(token).orElseThrow();
        assertEquals(USER, verified.userId());
        assertEquals(TENANT, verified.tenantId());
        assertEquals(3, verified.sessionVersion());
        assertEquals(T0, verified.authTime());
    }

    @Test
    void expiredTokenIsRejected() {
        String token = service(SECRET, T0).issue(USER, TENANT, 0, T0);
        assertTrue(service(SECRET, T0.plus(Duration.ofMinutes(59))).verify(token).isPresent());
        assertTrue(service(SECRET, T0.plus(Duration.ofMinutes(61))).verify(token).isEmpty());
    }

    @Test
    void tokenSignedWithAnotherSecretIsRejected() {
        byte[] other = "another-signing-secret-that-is-long-enough-xyz".getBytes(StandardCharsets.UTF_8);
        String token = service(other, T0).issue(USER, TENANT, 0, T0);
        assertTrue(service(SECRET, T0).verify(token).isEmpty());
    }

    @Test
    void tamperedPayloadIsRejected() {
        String token = service(SECRET, T0).issue(USER, TENANT, 0, T0);
        String[] parts = token.split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)
                .replace(TENANT, "00000000-0000-4000-8000-00000000000b");
        String forged = parts[0] + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "." + parts[2];
        assertTrue(service(SECRET, T0).verify(forged).isEmpty());
    }

    @Test
    void unsignedTokenIsRejected() {
        String unsigned = Jwts.builder().subject(USER).claim("tid", TENANT).claim("sv", 0)
                .claim("auth_time", T0.getEpochSecond()).issuer("noticedesk-api").audience().add("noticedesk-web").and()
                .issuedAt(Date.from(T0)).expiration(Date.from(T0.plusSeconds(600))).compact();
        assertTrue(service(SECRET, T0).verify(unsigned).isEmpty());
    }

    @Test
    void wrongIssuerOrAudienceIsRejected() {
        var key = Keys.hmacShaKeyFor(SECRET);
        String wrongAudience = Jwts.builder().subject(USER).claim("tid", TENANT).claim("sv", 0)
                .claim("auth_time", T0.getEpochSecond()).issuer("noticedesk-api").audience().add("someone-else").and()
                .issuedAt(Date.from(T0)).expiration(Date.from(T0.plusSeconds(600))).signWith(key, Jwts.SIG.HS256).compact();
        String wrongIssuer = Jwts.builder().subject(USER).claim("tid", TENANT).claim("sv", 0)
                .claim("auth_time", T0.getEpochSecond()).issuer("elsewhere").audience().add("noticedesk-web").and()
                .issuedAt(Date.from(T0)).expiration(Date.from(T0.plusSeconds(600))).signWith(key, Jwts.SIG.HS256).compact();
        assertTrue(service(SECRET, T0).verify(wrongAudience).isEmpty());
        assertTrue(service(SECRET, T0).verify(wrongIssuer).isEmpty());
    }

    @Test
    void signInOlderThanTheMaximumAgeIsRejectedEvenWithAFreshToken() {
        Instant later = T0.plus(Duration.ofHours(13));
        String token = service(SECRET, later).issue(USER, TENANT, 0, T0);
        assertTrue(service(SECRET, later).verify(token).isEmpty());
    }

    @Test
    void garbageIsRejected() {
        assertTrue(service(SECRET, T0).verify("not-a-token").isEmpty());
        assertTrue(service(SECRET, T0).verify("").isEmpty());
        assertTrue(service(SECRET, T0).verify(null).isEmpty());
    }

    @Test
    void refreshAfterHalfTheLifetime() {
        String token = service(SECRET, T0).issue(USER, TENANT, 0, T0);
        var early = service(SECRET, T0.plus(Duration.ofMinutes(10)));
        var late = service(SECRET, T0.plus(Duration.ofMinutes(40)));
        assertFalse(early.shouldRefresh(early.verify(token).orElseThrow()));
        assertTrue(late.shouldRefresh(late.verify(token).orElseThrow()));
    }

    @Test
    void cookieIsHttpOnlySecureStrict() {
        ResponseCookie c = service(SECRET, T0).sessionCookie("abc");
        assertTrue(c.isHttpOnly());
        assertTrue(c.isSecure());
        assertEquals("Strict", c.getSameSite());
        assertEquals("/", c.getPath());
        assertEquals(Duration.ofMinutes(60), c.getMaxAge());
        assertEquals(Duration.ZERO, service(SECRET, T0).clearedCookie().getMaxAge());
    }
}
