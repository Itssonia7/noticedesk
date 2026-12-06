package com.noticedesk.api.security;

import com.noticedesk.api.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

/** Startup refusal rules for the sign-in settings. All secrets here are synthetic test values. */
class AuthSettingsTest {

    static final String GOOD_SECRET = "Zq3vT8pLm2Xr9KdW4sYb7NcHf1GjEuA6oPiQ0wRt5yU";

    static AppProperties props(String environment, String secret) {
        AppProperties p = new AppProperties();
        p.setEnvironment(environment);
        p.getAuth().setSessionSecret(secret);
        return p;
    }

    static MockEnvironment profiles(String... profiles) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profiles);
        return env;
    }

    @Test
    void productionWithAGoodSecretStarts() {
        AuthSettings s = new AuthSettings(props("production", GOOD_SECRET), profiles());
        assertTrue(s.isStrict());
        assertEquals(GOOD_SECRET.length(), s.signingSecret().length);
    }

    @Test
    void productionWithoutASecretRefusesToStart() {
        var e = assertThrows(IllegalStateException.class, () -> new AuthSettings(props("production", ""), profiles()));
        assertTrue(e.getMessage().contains("missing"));
    }

    @Test
    void productionWithAKnownDefaultRefusesToStart() {
        for (String bad : new String[]{"changeme", "replace-with-at-least-32-random-bytes", "secret"}) {
            assertThrows(IllegalStateException.class, () -> new AuthSettings(props("production", bad), profiles()), bad);
        }
    }

    @Test
    void productionWithAShortOrRepetitiveSecretRefusesToStart() {
        assertThrows(IllegalStateException.class, () -> new AuthSettings(props("production", "short-secret"), profiles()));
        assertThrows(IllegalStateException.class,
                () -> new AuthSettings(props("production", "a".repeat(64)), profiles()));
    }

    @Test
    void productionProfileIsStrictEvenWhenEnvironmentSaysDevelopment() {
        assertThrows(IllegalStateException.class, () -> new AuthSettings(props("development", ""), profiles("prod")));
        assertThrows(IllegalStateException.class, () -> new AuthSettings(props("development", ""), profiles("production")));
    }

    @Test
    void devHeadersAreRefusedInProduction() {
        AppProperties p = props("production", GOOD_SECRET);
        p.getAuth().setDevHeadersEnabled(true);
        var e = assertThrows(IllegalStateException.class, () -> new AuthSettings(p, profiles()));
        assertTrue(e.getMessage().contains("AUTH_DEV_HEADERS_ENABLED"));
    }

    @Test
    void devHeadersAreRefusedUnderAProductionProfile() {
        AppProperties p = props("development", GOOD_SECRET);
        p.getAuth().setDevHeadersEnabled(true);
        assertThrows(IllegalStateException.class, () -> new AuthSettings(p, profiles("prod")));
    }

    @Test
    void devHeadersAreRefusedInStaging() {
        AppProperties p = props("staging", GOOD_SECRET);
        p.getAuth().setDevHeadersEnabled(true);
        assertThrows(IllegalStateException.class, () -> new AuthSettings(p, profiles()));
    }

    @Test
    void devHeadersAllowedInDevelopmentOnlyWhenSwitchedOn() {
        AppProperties p = props("development", "");
        assertFalse(p.getAuth().isDevHeadersEnabled(), "off by default");
        p.getAuth().setDevHeadersEnabled(true);
        assertDoesNotThrow(() -> new AuthSettings(p, profiles("dev")));
    }

    @Test
    void insecureCookieRefusedInProduction() {
        AppProperties p = props("production", GOOD_SECRET);
        p.getAuth().setCookieSecure(false);
        assertThrows(IllegalStateException.class, () -> new AuthSettings(p, profiles()));
    }

    @Test
    void developmentWithoutASecretUsesARandomOne() {
        AuthSettings a = new AuthSettings(props("development", ""), profiles());
        AuthSettings b = new AuthSettings(props("development", ""), profiles());
        assertFalse(a.isStrict());
        assertTrue(a.signingSecret().length >= 32);
        assertFalse(java.util.Arrays.equals(a.signingSecret(), b.signingSecret()));
    }

    @Test
    void shortSecretRefusedEvenInDevelopment() {
        assertThrows(IllegalStateException.class, () -> new AuthSettings(props("development", "too-short"), profiles()));
    }
}
