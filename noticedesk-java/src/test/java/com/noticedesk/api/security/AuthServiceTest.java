package com.noticedesk.api.security;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.exception.AuthException;
import com.noticedesk.api.exception.TooManyAttemptsException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Sign-in rules against a mocked credential store. Emails, ids and passwords are synthetic. */
class AuthServiceTest {

    static final String USER = "00000000-0000-4000-8000-0000000000a1";
    static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    static final String EMAIL = "admin@firm-a.example";
    static final String PASSWORD = "correct horse battery staple";
    static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");

    BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    AuthStore store;
    AuthService service;
    SessionTokenService tokens;
    String hash;

    @BeforeEach
    void setUp() {
        store = mock(AuthStore.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        AppProperties.Auth auth = new AppProperties.Auth();
        tokens = new SessionTokenService(SessionTokenServiceTest.SECRET, auth, clock);
        service = new AuthService(store, tokens, encoder, new LoginRateLimiter(clock), auth, clock);
        hash = encoder.encode(PASSWORD);
    }

    void credential(Instant lockedUntil, boolean disabled, String role) {
        when(store.findCredentialByEmail(EMAIL)).thenReturn(Optional.of(
                new AuthStore.Credential(USER, TENANT, hash, 0, lockedUntil, 2, disabled)));
        when(store.loadSessionState(USER, TENANT)).thenReturn(Optional.of(
                new AuthStore.SessionState(2, disabled, role, EMAIL, "Synthetic Admin")));
    }

    @Test
    void correctPasswordSignsInWithTheStoredFirm() {
        credential(null, false, "managing_partner");
        AuthService.LoginResult r = service.login("  Admin@Firm-A.example ", PASSWORD, "10.0.0.1");
        assertEquals(USER, r.claims().userId());
        assertEquals(TENANT, r.claims().tenantId());
        assertTrue(r.claims().isAdmin());
        var t = tokens.verify(r.token()).orElseThrow();
        assertEquals(TENANT, t.tenantId());
        assertEquals(2, t.sessionVersion());
        verify(store).recordSuccess(USER, TENANT);
    }

    @Test
    void wrongPasswordIsCountedAndAnswersTheGenericMessage() {
        credential(null, false, "staff");
        var e = assertThrows(AuthException.class, () -> service.login(EMAIL, "wrong password here", "10.0.0.1"));
        assertEquals(AuthService.INVALID_CREDENTIALS, e.getMessage());
        verify(store).recordFailure(USER, 5, 15);
        verify(store, never()).recordSuccess(any(), any());
    }

    @Test
    void unknownEmailAnswersTheSameMessage() {
        when(store.findCredentialByEmail(anyString())).thenReturn(Optional.empty());
        var e = assertThrows(AuthException.class, () -> service.login("nobody@firm-a.example", PASSWORD, "10.0.0.1"));
        assertEquals(AuthService.INVALID_CREDENTIALS, e.getMessage());
    }

    @Test
    void lockedAccountIsRefusedEvenWithTheRightPassword() {
        credential(NOW.plusSeconds(300), false, "staff");
        assertThrows(TooManyAttemptsException.class, () -> service.login(EMAIL, PASSWORD, "10.0.0.1"));
        verify(store, never()).recordSuccess(any(), any());
    }

    @Test
    void disabledAccountCannotSignIn() {
        credential(null, true, "staff");
        var e = assertThrows(AuthException.class, () -> service.login(EMAIL, PASSWORD, "10.0.0.1"));
        assertEquals(AuthService.INVALID_CREDENTIALS, e.getMessage());
    }

    @Test
    void clientRoleCannotSignInToTheFirmApp() {
        credential(null, false, "client");
        assertThrows(AuthException.class, () -> service.login(EMAIL, PASSWORD, "10.0.0.1"));
    }

    @Test
    void repeatedFailuresOnOneEmailAreThrottledEvenForUnknownEmails() {
        when(store.findCredentialByEmail(anyString())).thenReturn(Optional.empty());
        for (int i = 0; i < 5; i++) {
            assertThrows(AuthException.class, () -> service.login("nobody@firm-a.example", "guess-guess", "10.0.0." + 9));
        }
        assertThrows(TooManyAttemptsException.class,
                () -> service.login("nobody@firm-a.example", "guess-guess", "10.0.0.9"));
    }

    @Test
    void oneAddressIsThrottledAcrossManyEmails() {
        when(store.findCredentialByEmail(anyString())).thenReturn(Optional.empty());
        for (int i = 0; i < 30; i++) {
            String email = "user" + i + "@firm-a.example";
            assertThrows(AuthException.class, () -> service.login(email, "guess-guess", "10.0.0.7"));
        }
        assertThrows(TooManyAttemptsException.class, () -> service.login("other@firm-a.example", "x", "10.0.0.7"));
        // another address is not affected
        assertThrows(AuthException.class, () -> service.login("other@firm-a.example", "x", "10.0.0.8"));
    }

    @Test
    void successResetsTheEmailCounter() {
        credential(null, false, "staff");
        for (int i = 0; i < 4; i++) {
            assertThrows(AuthException.class, () -> service.login(EMAIL, "wrong password", "10.0.0.1"));
        }
        service.login(EMAIL, PASSWORD, "10.0.0.1");
        for (int i = 0; i < 4; i++) {
            assertThrows(AuthException.class, () -> service.login(EMAIL, "wrong password", "10.0.0.1"));
        }
    }

    @Test
    void logoutBumpsTheSessionVersion() {
        service.logout(new AuthClaims(USER, TENANT, EMAIL, "staff"));
        verify(store).bumpSessionVersion(USER, TENANT);
    }

    @Test
    void passwordChangeNeedsTheCurrentPasswordAndAStrongNewOne() {
        when(store.findPasswordHash(USER, TENANT)).thenReturn(Optional.of(hash));
        when(store.loadSessionState(USER, TENANT)).thenReturn(Optional.of(
                new AuthStore.SessionState(3, false, "staff", EMAIL, "Synthetic")));
        AuthClaims me = new AuthClaims(USER, TENANT, EMAIL, "staff");
        assertThrows(AppValidationException.class, () -> service.changePassword(me, "not it", "a-new-long-passphrase"));
        assertThrows(AppValidationException.class, () -> service.changePassword(me, PASSWORD, "short"));
        String token = service.changePassword(me, PASSWORD, "a-new-long-passphrase");
        verify(store).setPasswordHash(eq(USER), eq(TENANT), startsWith("$2"));
        assertEquals(3, tokens.verify(token).orElseThrow().sessionVersion());
    }

    @Test
    void newPasswordRules() {
        assertThrows(AppValidationException.class, () -> service.validateNewPassword("aaaaaaaaaaaaaaaa"));
        assertThrows(AppValidationException.class, () -> service.validateNewPassword("x".repeat(40) + "abcdefghij".repeat(4)));
        assertDoesNotThrow(() -> service.validateNewPassword("a-new-long-passphrase"));
    }

    @Test
    void forwardedForIsBelievedOnlyFromATrustedProxy() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("10.1.1.1");
        req.addHeader("X-Forwarded-For", "203.0.113.5, 198.51.100.7");
        assertEquals("10.1.1.1", service.clientAddress(req));

        AppProperties.Auth auth = new AppProperties.Auth();
        auth.setTrustedProxies(List.of("10.1.1.1"));
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        AuthService behindProxy = new AuthService(store, tokens, encoder, new LoginRateLimiter(clock), auth, clock);
        assertEquals("198.51.100.7", behindProxy.clientAddress(req));
    }
}
