package com.noticedesk.api.security;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppValidationException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Creates the first firm admin at startup from BOOTSTRAP_ADMIN_EMAIL / BOOTSTRAP_ADMIN_PASSWORD (and
 * BOOTSTRAP_ADMIN_NAME, BOOTSTRAP_TENANT_ID or BOOTSTRAP_FIRM_NAME). Does nothing when the email or password is
 * blank, and never changes an existing login: once the email can sign in, the settings are ignored (remove the
 * password from the environment after the first start). A weak password or an unknown tenant stops the start.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BootstrapAdminRunner implements ApplicationRunner {

    static final String ADMIN_ROLE = "managing_partner";

    private final AppProperties properties;
    private final AuthStore store;
    private final AuthService authService;

    @Override
    public void run(ApplicationArguments args) {
        AppProperties.Auth.Bootstrap b = properties.getAuth().getBootstrap();
        String email = AuthService.normaliseEmail(b.getAdminEmail());
        String password = b.getAdminPassword();
        if (email.isEmpty() || password == null || password.isEmpty()) {
            return;
        }
        if (!email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
            throw new IllegalStateException("BOOTSTRAP_ADMIN_EMAIL is not an email address");
        }
        if (store.loginEmailTaken(email)) {
            log.info("bootstrap: the admin email already has a login; nothing changed");
            return;
        }
        String hash;
        try {
            hash = authService.hashNewPassword(password);
        } catch (AppValidationException e) {
            throw new IllegalStateException("BOOTSTRAP_ADMIN_PASSWORD refused: " + e.getMessage());
        }
        String tenantId = b.getTenantId() == null ? "" : b.getTenantId().trim();
        if (!tenantId.isEmpty()) {
            try {
                UUID.fromString(tenantId);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("BOOTSTRAP_TENANT_ID is not a UUID");
            }
            if (!store.tenantExists(tenantId)) {
                throw new IllegalStateException("BOOTSTRAP_TENANT_ID names no firm in the tenants table");
            }
        } else {
            String firm = b.getFirmName() == null ? "" : b.getFirmName().trim();
            if (firm.isEmpty()) {
                throw new IllegalStateException("set BOOTSTRAP_FIRM_NAME (new firm) or BOOTSTRAP_TENANT_ID (existing firm)");
            }
            tenantId = store.createTenant(firm);
            log.info("bootstrap: created firm tenant={}", tenantId);
        }
        String name = b.getAdminName() == null || b.getAdminName().isBlank() ? "Firm Admin" : b.getAdminName().trim();
        String userId = store.bootstrapAdmin(tenantId, name, email, ADMIN_ROLE, hash);
        log.info("bootstrap: admin user={} can now sign in to tenant={}", userId, tenantId);
    }
}
