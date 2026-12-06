package com.noticedesk.api.security;

import java.util.Set;

/**
 * The verified caller of a request: user, firm (tenant) and role, taken only from a verified session (or, in
 * development with the dev header flag on, from the X-Dev-* headers).
 */
public record AuthClaims(String userId, String tenantId, String email, String role) {

    /** Roles that manage the firm's users. The users.role column predates sign-in; these are its senior roles. */
    public static final Set<String> ADMIN_ROLES = Set.of("managing_partner", "partner");

    /** Roles a firm user can hold; 'client' (also in users.role) cannot sign in to the firm app. */
    public static final Set<String> FIRM_ROLES = Set.of("managing_partner", "partner", "manager", "staff");

    /** Claims for background work that runs for a firm without a person (no role). */
    public AuthClaims(String userId, String tenantId, String email) {
        this(userId, tenantId, email, null);
    }

    public boolean isAdmin() {
        return role != null && ADMIN_ROLES.contains(role);
    }
}
