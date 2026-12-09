package com.noticedesk.api.testsupport;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * A throwaway Postgres database with every Flyway migration applied, for tests that must see real transaction and
 * row-level-security behaviour (an aborted transaction, a foreign key, a policy).
 *
 * <p>Runs only when {@code NOTICEDESK_TEST_PG_URL} names a Postgres 16 server with pgvector installed, as a superuser
 * JDBC URL (for example {@code jdbc:postgresql://localhost:5432/postgres?user=postgres}); otherwise the test is
 * skipped (JUnit assumption). The superuser creates the app role {@code noticedesk_app} if missing, a fresh database
 * owned by it and the extensions (vector, pgcrypto, citext); Flyway then migrates as {@code noticedesk_app} and the
 * test connects as {@code noticedesk_app}, a non-superuser, so row-level security applies exactly as in the app.
 * {@link #close} drops the database.
 */
public final class PostgresRig implements AutoCloseable {

    public static final String ENV = "NOTICEDESK_TEST_PG_URL";
    private static final String APP_ROLE = "noticedesk_app";
    private static final String APP_PASSWORD = "noticedesk_app";

    private final String adminUrl;
    private final String dbName;
    public final DataSource dataSource;
    public final NamedParameterJdbcTemplate jdbc;
    public final TransactionTemplate tx;

    private PostgresRig(String adminUrl, String dbName, DataSource ds) {
        this.adminUrl = adminUrl;
        this.dbName = dbName;
        this.dataSource = ds;
        this.jdbc = new NamedParameterJdbcTemplate(ds);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    }

    /** A fresh migrated database, or the calling test is skipped when {@value #ENV} is not set. */
    public static PostgresRig start() {
        String adminUrl = System.getenv(ENV);
        Assumptions.assumeTrue(adminUrl != null && !adminUrl.isBlank(),
                ENV + " is not set: the real-Postgres test is skipped");
        String db = "nd_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toLowerCase(Locale.ROOT);
        try (Connection c = DriverManager.getConnection(adminUrl); Statement s = c.createStatement()) {
            s.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '" + APP_ROLE + "') THEN "
                    + "CREATE ROLE " + APP_ROLE + " LOGIN PASSWORD '" + APP_PASSWORD + "' NOSUPERUSER; END IF; END $$");
            s.execute("CREATE DATABASE " + db + " OWNER " + APP_ROLE);
        } catch (Exception e) {
            throw new IllegalStateException("could not create the test database: " + e.getMessage(), e);
        }
        String dbAdminUrl = withDatabase(adminUrl, db);
        try (Connection c = DriverManager.getConnection(dbAdminUrl); Statement s = c.createStatement()) {
            s.execute("CREATE EXTENSION IF NOT EXISTS vector");
            s.execute("CREATE EXTENSION IF NOT EXISTS pgcrypto");
            s.execute("CREATE EXTENSION IF NOT EXISTS citext");
        } catch (Exception e) {
            throw new IllegalStateException("could not create the extensions (is pgvector installed?): " + e.getMessage(), e);
        }
        String appUrl = stripCredentials(dbAdminUrl);
        DriverManagerDataSource ds = new DriverManagerDataSource(appUrl, APP_ROLE, APP_PASSWORD);
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        return new PostgresRig(adminUrl, db, ds);
    }

    /** Runs {@code sql} in one transaction with {@code app.current_tenant} set (row-level security). */
    public <T> T inTenant(UUID tenantId, java.util.function.Supplier<T> work) {
        return tx.execute(s -> {
            jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                    Map.of("tid", tenantId.toString()), String.class);
            return work.get();
        });
    }

    /** A tenant row (tenants is not row-level secured). */
    public UUID createTenant(String name) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (tenant_id, legal_name, slug) VALUES (:id, :n, :s)",
                Map.of("id", id, "n", name, "s", "t-" + id.toString().substring(0, 8)));
        return id;
    }

    /** Synthetic client + GST registration + matter + notice of {@code tenantId}; ids by name. */
    public Map<String, UUID> seedNotice(UUID tenantId, String pan, String gstin) {
        return inTenant(tenantId, () -> {
            UUID client = jdbc.queryForObject("""
                    INSERT INTO clients (tenant_id, pan, legal_name) VALUES (:t, :pan, 'Zeta Synthetic Traders Pvt Ltd')
                    RETURNING client_id""", Map.of("t", tenantId, "pan", pan), UUID.class);
            UUID reg = jdbc.queryForObject("""
                    INSERT INTO client_registrations (tenant_id, client_id, registration_type, identifier_value, state_code)
                    VALUES (:t, :c, 'GST', :g, '27') RETURNING registration_id""",
                    Map.of("t", tenantId, "c", client, "g", gstin), UUID.class);
            UUID matter = jdbc.queryForObject("""
                    INSERT INTO matters (tenant_id, client_id, registration_id, law) VALUES (:t, :c, :r, 'GST')
                    RETURNING matter_id""", Map.of("t", tenantId, "c", client, "r", reg), UUID.class);
            UUID notice = jdbc.queryForObject("""
                    INSERT INTO notices (tenant_id, matter_id, client_id, registration_id, law, ingest_channel)
                    VALUES (:t, :m, :c, :r, 'GST', 'web_upload') RETURNING notice_id""",
                    Map.of("t", tenantId, "m", matter, "c", client, "r", reg), UUID.class);
            return Map.of("client", client, "registration", reg, "matter", matter, "notice", notice);
        });
    }

    static String withDatabase(String url, String db) {
        int q = url.indexOf('?');
        String base = q >= 0 ? url.substring(0, q) : url;
        String query = q >= 0 ? url.substring(q) : "";
        int slash = base.lastIndexOf('/');
        return base.substring(0, slash + 1) + db + query;
    }

    static String stripCredentials(String url) {
        int q = url.indexOf('?');
        return q >= 0 ? url.substring(0, q) : url;
    }

    @Override
    public void close() {
        try (Connection c = DriverManager.getConnection(adminUrl); Statement s = c.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '" + dbName + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + dbName);
        } catch (Exception ignored) {
            // best effort
        }
    }
}
