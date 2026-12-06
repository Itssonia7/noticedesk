package com.noticedesk.api.controller;

import com.noticedesk.api.exception.AuthException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.AuthService;
import com.noticedesk.api.security.SessionTokenService;
import com.noticedesk.api.security.TenantContextHolder;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sign-in, sign-out and password change. There is no self-registration: firm admins create users
 * ({@code /v1/users}) and the first admin comes from the BOOTSTRAP_ADMIN_* settings.
 */
@RestController
@RequestMapping("/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final SessionTokenService tokens;

    public record LoginRequest(String email, String password) {}

    public record PasswordChangeRequest(String current_password, String new_password) {}

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@RequestBody(required = false) LoginRequest body,
                                                     HttpServletRequest request) {
        if (body == null) throw new AuthException(AuthService.INVALID_CREDENTIALS);
        AuthService.LoginResult result = authService.login(body.email(), body.password(),
                authService.clientAddress(request));
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("user_id", result.claims().userId());
        user.put("tenant_id", result.claims().tenantId());
        user.put("name", result.name());
        user.put("email", result.claims().email());
        user.put("role", result.claims().role());
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, tokens.sessionCookie(result.token()).toString())
                .body(user);
    }

    /** Ends every session of the signed-in user and clears the cookie; answers 204 even without a session. */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout() {
        authService.logout(TenantContextHolder.get());
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, tokens.clearedCookie().toString())
                .build();
    }

    @PostMapping("/password")
    public ResponseEntity<Void> changePassword(@RequestBody PasswordChangeRequest body) {
        AuthClaims claims = TenantContextHolder.get();
        String token = authService.changePassword(claims, body.current_password(), body.new_password());
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, tokens.sessionCookie(token).toString())
                .build();
    }
}
