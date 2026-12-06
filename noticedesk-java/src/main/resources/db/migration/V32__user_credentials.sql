-- V32__user_credentials.sql
-- Email + password sign-in for the firm app.
--
-- One row per user who may sign in. The login email is globally unique (a user belongs to exactly one firm,
-- and sign-in has to find the firm from the email alone). The password is stored only as a bcrypt hash.
--
-- This table is deliberately NOT under row-level security: sign-in must look a user up by email before any
-- tenant is known. Only the authentication code reads it, and every write it makes on behalf of a firm admin
-- filters on the admin's tenant_id explicitly. The composite foreign key below guarantees that a credential's
-- tenant_id is always the tenant of the user it belongs to.
--
-- session_version is copied into every session token; bumping it (logout, password change, disable) revokes
-- every session the user holds.

CREATE UNIQUE INDEX IF NOT EXISTS idx_users_user_tenant ON users (user_id, tenant_id);

CREATE TABLE IF NOT EXISTS user_credentials (
    user_id              UUID PRIMARY KEY,
    tenant_id            UUID NOT NULL REFERENCES tenants (tenant_id) ON DELETE RESTRICT,
    login_email          CITEXT NOT NULL,
    password_hash        TEXT NOT NULL,
    failed_attempts      INT NOT NULL DEFAULT 0,
    locked_until         TIMESTAMPTZ,
    session_version      INT NOT NULL DEFAULT 0,
    disabled_at          TIMESTAMPTZ,
    password_changed_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT user_credentials_user_fk FOREIGN KEY (user_id, tenant_id)
        REFERENCES users (user_id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT user_credentials_hash_format CHECK (password_hash LIKE '$2%')
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_user_credentials_login_email ON user_credentials (login_email);
CREATE INDEX IF NOT EXISTS idx_user_credentials_tenant ON user_credentials (tenant_id);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'noticedesk_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON user_credentials TO noticedesk_app;
    END IF;
END $$;
