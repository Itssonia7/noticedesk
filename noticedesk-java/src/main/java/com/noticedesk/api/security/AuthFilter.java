package com.noticedesk.api.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Establishes who the caller is, from the session cookie only.
 *
 * <p>The token's signature, expiry, issuer and audience are checked, then the user's credential row: it must
 * still exist in the token's firm, not be disabled, carry the token's session version (logout and password
 * changes bump it) and the user must hold a firm role. Only then are the user id, tenant id and role put on the
 * request ({@link TenantContextHolder} and the Spring Security context). A missing or invalid credential leaves
 * the request anonymous; the security chain answers 401 for every route that is not open.
 *
 * <p>With {@code AUTH_DEV_HEADERS_ENABLED=true} (refused at startup outside development/test) the X-Dev-* headers
 * are accepted instead, for local curl use.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthFilter extends OncePerRequestFilter {

    private final AuthSettings settings;
    private final SessionTokenService tokens;
    private final AuthStore store;

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain
    ) throws ServletException, IOException {
        try {
            AuthClaims claims = null;
            if (settings.auth().isDevHeadersEnabled() && !settings.isStrict()) {
                claims = fromDevHeaders(request);
            }
            if (claims == null) {
                claims = fromSessionCookie(request, response);
            }
            if (claims != null) {
                TenantContextHolder.set(claims);
                var authorities = List.of(new SimpleGrantedAuthority(claims.isAdmin() ? "ROLE_ADMIN" : "ROLE_MEMBER"));
                SecurityContextHolder.getContext().setAuthentication(
                        new UsernamePasswordAuthenticationToken(claims, null, authorities));
            }
            filterChain.doFilter(request, response);
        } finally {
            TenantContextHolder.clear();
            SecurityContextHolder.clearContext();
        }
    }

    private AuthClaims fromSessionCookie(HttpServletRequest request, HttpServletResponse response) {
        String token = readCookie(request, tokens.cookieName());
        if (token == null) return null;
        Optional<SessionTokenService.SessionToken> verified = tokens.verify(token);
        if (verified.isEmpty()) {
            response.addHeader(HttpHeaders.SET_COOKIE, tokens.clearedCookie().toString());
            return null;
        }
        SessionTokenService.SessionToken t = verified.get();
        Optional<AuthStore.SessionState> state = store.loadSessionState(t.userId(), t.tenantId());
        if (state.isEmpty() || state.get().disabled() || state.get().sessionVersion() != t.sessionVersion()
                || !AuthClaims.FIRM_ROLES.contains(state.get().role())) {
            response.addHeader(HttpHeaders.SET_COOKIE, tokens.clearedCookie().toString());
            return null;
        }
        if (tokens.shouldRefresh(t)) {
            String fresh = tokens.issue(t.userId(), t.tenantId(), t.sessionVersion(), t.authTime());
            response.addHeader(HttpHeaders.SET_COOKIE, tokens.sessionCookie(fresh).toString());
        }
        return new AuthClaims(t.userId(), t.tenantId(), state.get().email(), state.get().role());
    }

    private AuthClaims fromDevHeaders(HttpServletRequest request) {
        String userId = request.getHeader("x-dev-user-id");
        String tenantId = request.getHeader("x-dev-tenant-id");
        if (userId == null || userId.isBlank() || tenantId == null || tenantId.isBlank()) {
            return null;
        }
        String role = request.getHeader("x-dev-role");
        return new AuthClaims(userId.trim(), tenantId.trim(), request.getHeader("x-dev-email"),
                role == null || role.isBlank() ? "staff" : role.trim());
    }

    private static String readCookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (Cookie c : cookies) {
            if (name.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                return c.getValue();
            }
        }
        return null;
    }
}
