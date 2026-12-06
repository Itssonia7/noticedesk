package com.noticedesk.api.controller;

import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.exception.ForbiddenException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.AuthService;
import com.noticedesk.api.security.AuthStore;
import com.noticedesk.api.security.TenantContextHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Firm user management, for the firm's admins only (managing partner / partner). Users are always created in,
 * and looked up within, the admin's own firm taken from the session; a firm id in the body is ignored.
 */
@Slf4j
@RestController
@RequestMapping("/v1/users")
@RequiredArgsConstructor
public class UserAdminController {

    private final AuthStore store;
    private final AuthService authService;

    public record CreateUserRequest(String name, String email, String role, String password) {}

    public record PasswordResetRequest(String password) {}

    private static AuthClaims admin() {
        AuthClaims c = TenantContextHolder.get();
        if (c == null || !c.isAdmin()) throw new ForbiddenException("only a firm admin can manage users");
        return c;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return store.listUsers(admin().tenantId());
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody CreateUserRequest body) {
        AuthClaims admin = admin();
        String name = body.name() == null ? "" : body.name().trim();
        String email = AuthService.normaliseEmail(body.email());
        String role = body.role() == null || body.role().isBlank() ? "staff" : body.role().trim();
        if (name.isEmpty() || name.length() > 200) throw new AppValidationException("name is required");
        if (!email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$") || email.length() > 320) {
            throw new AppValidationException("a valid email is required");
        }
        if (!AuthClaims.FIRM_ROLES.contains(role)) {
            throw new AppValidationException("role must be one of " + AuthClaims.FIRM_ROLES);
        }
        String hash = authService.hashNewPassword(body.password());
        if (store.loginEmailTaken(email)) {
            throw new AppException("a user with this email already exists", "conflict", 409);
        }
        String userId = store.createUser(admin.tenantId(), name, email, role, hash);
        log.info("users: admin={} created user={} role={} tenant={}", admin.userId(), userId, role, admin.tenantId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user_id", userId);
        out.put("tenant_id", admin.tenantId());
        out.put("name", name);
        out.put("email", email);
        out.put("role", role);
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    /** Sets a new password for a user of the admin's firm, unlocks it and ends its sessions. */
    @PostMapping("/{id}/password")
    public ResponseEntity<Void> resetPassword(@PathVariable UUID id, @RequestBody PasswordResetRequest body) {
        AuthClaims admin = admin();
        String hash = authService.hashNewPassword(body.password());
        if (!store.setPasswordHash(id.toString(), admin.tenantId(), hash)) {
            throw new NotFoundException("user not found");
        }
        log.info("users: admin={} reset the password of user={}", admin.userId(), id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/disable")
    public ResponseEntity<Void> disable(@PathVariable UUID id) {
        AuthClaims admin = admin();
        if (id.toString().equals(admin.userId())) throw new AppValidationException("you cannot disable yourself");
        if (!store.setDisabled(id.toString(), admin.tenantId(), true)) throw new NotFoundException("user not found");
        log.info("users: admin={} disabled user={}", admin.userId(), id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/enable")
    public ResponseEntity<Void> enable(@PathVariable UUID id) {
        AuthClaims admin = admin();
        if (!store.setDisabled(id.toString(), admin.tenantId(), false)) throw new NotFoundException("user not found");
        log.info("users: admin={} enabled user={}", admin.userId(), id);
        return ResponseEntity.noContent().build();
    }
}
