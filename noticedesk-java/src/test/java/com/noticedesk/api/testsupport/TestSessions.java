package com.noticedesk.api.testsupport;

import com.noticedesk.api.security.AuthStore;
import com.noticedesk.api.security.CsrfGuardFilter;
import com.noticedesk.api.security.SessionTokenService;
import jakarta.servlet.http.Cookie;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Instant;
import java.util.Optional;

import static org.mockito.Mockito.when;

/**
 * Authenticated requests for MockMvc tests: a real session token signed by the application's
 * {@link SessionTokenService}, with the (mocked) {@link AuthStore} answering the session check for that user.
 * Tests use this instead of the X-Dev-* headers, which the application no longer trusts.
 */
public final class TestSessions {

    /** A synthetic firm user. */
    public record TestUser(String userId, String tenantId, String email, String role, int sessionVersion) {
        public TestUser withVersion(int v) {
            return new TestUser(userId, tenantId, email, role, v);
        }
    }

    private final SessionTokenService tokens;
    private final AuthStore store;

    public TestSessions(SessionTokenService tokens, AuthStore store) {
        this.tokens = tokens;
        this.store = store;
    }

    /** Makes the mocked store recognise the user's session (active, at the user's session version). */
    public TestSessions register(TestUser user) {
        when(store.loadSessionState(user.userId(), user.tenantId())).thenReturn(Optional.of(
                new AuthStore.SessionState(user.sessionVersion(), false, user.role(), user.email(), "Synthetic User")));
        return this;
    }

    public String tokenFor(TestUser user) {
        return tokens.issue(user.userId(), user.tenantId(), user.sessionVersion(), Instant.now());
    }

    public Cookie cookieFor(TestUser user) {
        return new Cookie(tokens.cookieName(), tokenFor(user));
    }

    /** Session cookie plus the header every state-changing request needs. */
    public RequestPostProcessor as(TestUser user) {
        Cookie cookie = cookieFor(user);
        return request -> {
            request.setCookies(cookie);
            request.addHeader(CsrfGuardFilter.HEADER, CsrfGuardFilter.HEADER_VALUE);
            return request;
        };
    }

    /** Only the CSRF header, no session. */
    public static MockHttpServletRequestBuilder csrf(MockHttpServletRequestBuilder b) {
        return b.header(CsrfGuardFilter.HEADER, CsrfGuardFilter.HEADER_VALUE);
    }
}
