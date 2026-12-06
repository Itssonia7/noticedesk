package com.noticedesk.api.security;

import com.noticedesk.api.config.AppProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** First-admin bootstrap from environment settings. All values are synthetic placeholders. */
class BootstrapAdminRunnerTest {

    static final String TENANT = "00000000-0000-4000-8000-00000000000a";

    AppProperties props;
    AuthStore store;
    BootstrapAdminRunner runner;

    @BeforeEach
    void setUp() {
        props = new AppProperties();
        store = mock(AuthStore.class);
        AppProperties.Auth auth = props.getAuth();
        var tokens = new SessionTokenService(SessionTokenServiceTest.SECRET, auth, Clock.systemUTC());
        var service = new AuthService(store, tokens, new BCryptPasswordEncoder(4), new LoginRateLimiter(), auth,
                Clock.systemUTC());
        runner = new BootstrapAdminRunner(props, store, service);
    }

    void configure(String email, String password, String tenantId, String firm) {
        var b = props.getAuth().getBootstrap();
        b.setAdminEmail(email);
        b.setAdminPassword(password);
        b.setTenantId(tenantId);
        b.setFirmName(firm);
    }

    @Test
    void doesNothingWhenNotConfigured() {
        runner.run(null);
        verifyNoInteractions(store);
    }

    @Test
    void createsAFirmAndItsAdmin() {
        configure("Admin@Firm.example", "a-long-enough-passphrase", "", "Synthetic Firm LLP");
        when(store.createTenant("Synthetic Firm LLP")).thenReturn(TENANT);
        when(store.bootstrapAdmin(any(), any(), any(), any(), any())).thenReturn("00000000-0000-4000-8000-0000000000a0");
        runner.run(null);
        verify(store).bootstrapAdmin(eq(TENANT), eq("Firm Admin"), eq("admin@firm.example"), eq("managing_partner"),
                startsWith("$2"));
    }

    @Test
    void addsTheAdminToAnExistingFirm() {
        configure("admin@firm.example", "a-long-enough-passphrase", TENANT, "");
        when(store.tenantExists(TENANT)).thenReturn(true);
        runner.run(null);
        verify(store, never()).createTenant(any());
        verify(store).bootstrapAdmin(eq(TENANT), any(), eq("admin@firm.example"), eq("managing_partner"), any());
    }

    @Test
    void neverOverwritesAnExistingLogin() {
        configure("admin@firm.example", "a-long-enough-passphrase", "", "Synthetic Firm LLP");
        when(store.loginEmailTaken("admin@firm.example")).thenReturn(true);
        runner.run(null);
        verify(store, never()).bootstrapAdmin(any(), any(), any(), any(), any());
        verify(store, never()).setPasswordHash(any(), any(), any());
    }

    @Test
    void weakPasswordStopsTheStart() {
        configure("admin@firm.example", "changeme", "", "Synthetic Firm LLP");
        assertThrows(IllegalStateException.class, () -> runner.run(null));
        verify(store, never()).bootstrapAdmin(any(), any(), any(), any(), any());
    }

    @Test
    void unknownTenantStopsTheStart() {
        configure("admin@firm.example", "a-long-enough-passphrase", TENANT, "");
        when(store.tenantExists(TENANT)).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> runner.run(null));
    }

    @Test
    void firmNameOrTenantIsRequired() {
        configure("admin@firm.example", "a-long-enough-passphrase", "", "");
        assertThrows(IllegalStateException.class, () -> runner.run(null));
    }
}
