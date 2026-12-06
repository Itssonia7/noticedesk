package com.noticedesk.api.security;

import com.noticedesk.api.exception.AppException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Database access for sign-in, sessions and firm user management.
 *
 * <p>{@code user_credentials} is not under row-level security (sign-in looks a user up by email before any
 * tenant is known), so every statement here that acts for a signed-in firm filters on that firm's tenant_id
 * explicitly. Statements on {@code users} run with {@code app.current_tenant} set, as the rest of the app does.
 */
@Component
public class AuthStore {

    /** A credential row as sign-in needs it. */
    public record Credential(String userId, String tenantId, String passwordHash, int failedAttempts,
                             Instant lockedUntil, int sessionVersion, boolean disabled) {}

    /** What a request needs to know about the user behind a session token. */
    public record SessionState(int sessionVersion, boolean disabled, String role, String email, String name) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public AuthStore(NamedParameterJdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    private void setTenant(String tenantId) {
        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)", Map.of("tid", tenantId), String.class);
    }

    public Optional<Credential> findCredentialByEmail(String email) {
        List<Credential> rows = jdbc.query(
                "SELECT user_id, tenant_id, password_hash, failed_attempts, locked_until, session_version, disabled_at "
                        + "FROM user_credentials WHERE login_email = CAST(:email AS citext)",
                Map.of("email", email),
                (rs, i) -> new Credential(
                        rs.getString("user_id"),
                        rs.getString("tenant_id"),
                        rs.getString("password_hash"),
                        rs.getInt("failed_attempts"),
                        rs.getTimestamp("locked_until") == null ? null : rs.getTimestamp("locked_until").toInstant(),
                        rs.getInt("session_version"),
                        rs.getTimestamp("disabled_at") != null));
        return rows.stream().findFirst();
    }

    public Optional<SessionState> loadSessionState(String userId, String tenantId) {
        return tx.execute(status -> {
            setTenant(tenantId);
            List<SessionState> rows = jdbc.query(
                    "SELECT c.session_version, c.disabled_at, u.role, u.email, u.name "
                            + "FROM user_credentials c JOIN users u ON u.user_id = c.user_id AND u.tenant_id = c.tenant_id "
                            + "WHERE c.user_id = CAST(:uid AS uuid) AND c.tenant_id = CAST(:tid AS uuid)",
                    Map.of("uid", userId, "tid", tenantId),
                    (rs, i) -> new SessionState(
                            rs.getInt("session_version"),
                            rs.getTimestamp("disabled_at") != null,
                            rs.getString("role"),
                            rs.getString("email"),
                            rs.getString("name")));
            return rows.stream().findFirst();
        });
    }

    /** One failed password: count it, and lock the account for {@code lockMinutes} once {@code maxFailures} is reached. */
    public void recordFailure(String userId, int maxFailures, int lockMinutes) {
        jdbc.update(
                "UPDATE user_credentials SET "
                        + "locked_until = CASE WHEN failed_attempts + 1 >= :max "
                        + "THEN NOW() + make_interval(mins => :mins) ELSE locked_until END, "
                        + "failed_attempts = CASE WHEN failed_attempts + 1 >= :max THEN 0 ELSE failed_attempts + 1 END, "
                        + "updated_at = NOW() "
                        + "WHERE user_id = CAST(:uid AS uuid)",
                Map.of("uid", userId, "max", maxFailures, "mins", lockMinutes));
    }

    public void recordSuccess(String userId, String tenantId) {
        tx.executeWithoutResult(status -> {
            jdbc.update("UPDATE user_credentials SET failed_attempts = 0, locked_until = NULL, updated_at = NOW() "
                    + "WHERE user_id = CAST(:uid AS uuid)", Map.of("uid", userId));
            setTenant(tenantId);
            jdbc.update("UPDATE users SET last_login = NOW() WHERE user_id = CAST(:uid AS uuid) "
                    + "AND tenant_id = CAST(:tid AS uuid)", Map.of("uid", userId, "tid", tenantId));
        });
    }

    /** Revokes every session of the user (logout). */
    public void bumpSessionVersion(String userId, String tenantId) {
        jdbc.update("UPDATE user_credentials SET session_version = session_version + 1, updated_at = NOW() "
                + "WHERE user_id = CAST(:uid AS uuid) AND tenant_id = CAST(:tid AS uuid)",
                Map.of("uid", userId, "tid", tenantId));
    }

    public Optional<String> findPasswordHash(String userId, String tenantId) {
        List<String> rows = jdbc.queryForList(
                "SELECT password_hash FROM user_credentials WHERE user_id = CAST(:uid AS uuid) "
                        + "AND tenant_id = CAST(:tid AS uuid)",
                Map.of("uid", userId, "tid", tenantId), String.class);
        return rows.stream().findFirst();
    }

    /** Sets a new password hash in the given firm, unlocks the account and revokes its sessions. */
    public boolean setPasswordHash(String userId, String tenantId, String hash) {
        return jdbc.update("UPDATE user_credentials SET password_hash = :hash, password_changed_at = NOW(), "
                + "session_version = session_version + 1, failed_attempts = 0, locked_until = NULL, updated_at = NOW() "
                + "WHERE user_id = CAST(:uid AS uuid) AND tenant_id = CAST(:tid AS uuid)",
                Map.of("uid", userId, "tid", tenantId, "hash", hash)) > 0;
    }

    /** Disables or re-enables sign-in for a user of the given firm; disabling revokes the user's sessions. */
    public boolean setDisabled(String userId, String tenantId, boolean disabled) {
        String sql = disabled
                ? "UPDATE user_credentials SET disabled_at = NOW(), session_version = session_version + 1, "
                        + "updated_at = NOW() WHERE user_id = CAST(:uid AS uuid) AND tenant_id = CAST(:tid AS uuid)"
                : "UPDATE user_credentials SET disabled_at = NULL, failed_attempts = 0, locked_until = NULL, "
                        + "updated_at = NOW() WHERE user_id = CAST(:uid AS uuid) AND tenant_id = CAST(:tid AS uuid)";
        return jdbc.update(sql, Map.of("uid", userId, "tid", tenantId)) > 0;
    }

    public boolean loginEmailTaken(String email) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM user_credentials WHERE login_email = CAST(:email AS citext)",
                Map.of("email", email), Integer.class);
        return n != null && n > 0;
    }

    /** Creates a user and its credential in the given firm. Returns the new user id. */
    public String createUser(String tenantId, String name, String email, String role, String passwordHash) {
        try {
            return tx.execute(status -> {
                setTenant(tenantId);
                String userId = jdbc.queryForObject(
                        "INSERT INTO users (tenant_id, name, role, email) "
                                + "VALUES (CAST(:tid AS uuid), :name, :role, :email) RETURNING user_id",
                        Map.of("tid", tenantId, "name", name, "role", role, "email", email), String.class);
                insertCredential(userId, tenantId, email, passwordHash);
                return userId;
            });
        } catch (DuplicateKeyException e) {
            throw new AppException("a user with this email already exists", "conflict", 409);
        }
    }

    /** Adds a credential to an existing user of the firm. */
    public void insertCredential(String userId, String tenantId, String email, String passwordHash) {
        jdbc.update("INSERT INTO user_credentials (user_id, tenant_id, login_email, password_hash) "
                        + "VALUES (CAST(:uid AS uuid), CAST(:tid AS uuid), CAST(:email AS citext), :hash)",
                Map.of("uid", userId, "tid", tenantId, "email", email, "hash", passwordHash));
    }

    public List<Map<String, Object>> listUsers(String tenantId) {
        return tx.execute(status -> {
            setTenant(tenantId);
            return jdbc.queryForList(
                    "SELECT u.user_id, u.name, u.email::text AS email, u.role, u.last_login, u.created_at, "
                            + "(c.user_id IS NOT NULL) AS can_sign_in, (c.disabled_at IS NOT NULL) AS disabled "
                            + "FROM users u LEFT JOIN user_credentials c "
                            + "ON c.user_id = u.user_id AND c.tenant_id = u.tenant_id "
                            + "WHERE u.tenant_id = CAST(:tid AS uuid) ORDER BY u.created_at",
                    Map.of("tid", tenantId));
        });
    }

    // ---- bootstrap ---------------------------------------------------------------------------

    public boolean tenantExists(String tenantId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM tenants WHERE tenant_id = CAST(:tid AS uuid)",
                Map.of("tid", tenantId), Integer.class);
        return n != null && n > 0;
    }

    public String createTenant(String legalName) {
        return jdbc.queryForObject("INSERT INTO tenants (legal_name) VALUES (:name) RETURNING tenant_id",
                Map.of("name", legalName), String.class);
    }

    /** The id of the firm's user with this email, if any. */
    public Optional<String> findUserIdByEmail(String tenantId, String email) {
        return tx.execute(status -> {
            setTenant(tenantId);
            List<String> rows = jdbc.queryForList(
                    "SELECT user_id FROM users WHERE tenant_id = CAST(:tid AS uuid) AND email = CAST(:email AS citext)",
                    Map.of("tid", tenantId, "email", email), String.class);
            return rows.stream().findFirst();
        });
    }

    public void setRole(String userId, String tenantId, String role) {
        tx.executeWithoutResult(status -> {
            setTenant(tenantId);
            Map<String, Object> p = new HashMap<>();
            p.put("uid", userId);
            p.put("tid", tenantId);
            p.put("role", role);
            jdbc.update("UPDATE users SET role = :role WHERE user_id = CAST(:uid AS uuid) "
                    + "AND tenant_id = CAST(:tid AS uuid)", p);
        });
    }

    /** Attaches a credential to an existing user, or creates the user, in one transaction. */
    public String bootstrapAdmin(String tenantId, String name, String email, String role, String passwordHash) {
        return tx.execute(status -> {
            Optional<String> existing = findUserIdByEmail(tenantId, email);
            if (existing.isPresent()) {
                setRole(existing.get(), tenantId, role);
                insertCredential(existing.get(), tenantId, email, passwordHash);
                return existing.get();
            }
            return createUser(tenantId, name, email, role, passwordHash);
        });
    }
}
