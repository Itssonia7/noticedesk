package com.noticedesk.api.security;

import com.noticedesk.api.testsupport.TestSessions;
import com.noticedesk.api.testsupport.TestSessions.TestUser;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * The real security filter chain: which routes are open, what counts as a credential, CSRF rules, sign-in and
 * sign-out. The database is mocked; ids, emails and passwords are synthetic.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://localhost:5432/noticedesk_test",
        "spring.flyway.enabled=false",
        "noticedesk.llm.provider-primary=stub",
        "noticedesk.ocr.provider-primary=stub",
        "noticedesk.storage.backend=local",
        "noticedesk.email.provider=stub",
        "noticedesk.workflow.backend=inline"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class SecurityChainTest {

    static final TestUser MEMBER = new TestUser(
            "00000000-0000-4000-8000-0000000000a1", "00000000-0000-4000-8000-00000000000a",
            "member@firm-a.example", "staff", 4);
    static final String PASSWORD = "correct horse battery staple";

    @Autowired MockMvc mvc;
    @Autowired SessionTokenService tokens;
    @Autowired PasswordEncoder encoder;
    @MockBean AuthStore store;
    @MockBean NamedParameterJdbcTemplate jdbc;
    @MockBean PlatformTransactionManager transactionManager; // no database in the unit test run

    TestSessions sessions;

    @BeforeEach
    void setUp() {
        sessions = new TestSessions(tokens, store).register(MEMBER);
        when(jdbc.queryForList(contains("FROM users WHERE user_id"), anyMap())).thenReturn(List.of(
                Map.of("user_id", MEMBER.userId(), "name", "Synthetic User", "email", MEMBER.email(), "role", "staff")));
    }

    // ---- open routes ---------------------------------------------------------------------------------------

    @Test
    void healthIsOpen() throws Exception {
        mvc.perform(get("/v1/health")).andExpect(status().isOk());
    }

    // ---- everything else needs a verified session -----------------------------------------------------------

    @Test
    void protectedRoutesAnswer401WithoutASession() throws Exception {
        for (String path : List.of("/v1/session", "/v1/notices", "/v1/clients", "/v1/inbox", "/v1/search?q=x",
                "/v1/demo/providers", "/v1/drafts/00000000-0000-4000-8000-000000000001", "/api/v7/ai-sections",
                "/v1/no-such-route", "/actuator/metrics")) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
        }
        mvc.perform(TestSessions.csrf(post("/v1/notices")).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(jdbc);
    }

    @Test
    void devHeadersAreIgnoredByDefault() throws Exception {
        mvc.perform(get("/v1/session")
                        .header("X-Dev-User-Id", MEMBER.userId())
                        .header("X-Dev-Tenant-Id", MEMBER.tenantId()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void validSessionCookieIsAccepted() throws Exception {
        mvc.perform(get("/v1/session").with(sessions.as(MEMBER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenant_id").value(MEMBER.tenantId()));
    }

    @Test
    void tokenSignedWithAnotherKeyIs401() throws Exception {
        var other = new SessionTokenService(
                "some-other-signing-secret-of-enough-length-123".getBytes(), new com.noticedesk.api.config.AppProperties.Auth(),
                java.time.Clock.systemUTC());
        String forged = other.issue(MEMBER.userId(), MEMBER.tenantId(), MEMBER.sessionVersion(), Instant.now());
        mvc.perform(get("/v1/session").cookie(new Cookie("nd_session", forged)))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));
    }

    @Test
    void revokedSessionIs401() throws Exception {
        Cookie old = sessions.cookieFor(MEMBER.withVersion(3)); // logout / password change moved the version on to 4
        mvc.perform(get("/v1/session").cookie(old)).andExpect(status().isUnauthorized());
    }

    @Test
    void disabledUserIs401() throws Exception {
        when(store.loadSessionState(MEMBER.userId(), MEMBER.tenantId())).thenReturn(Optional.of(
                new AuthStore.SessionState(MEMBER.sessionVersion(), true, "staff", MEMBER.email(), "x")));
        mvc.perform(get("/v1/session").with(sessions.as(MEMBER))).andExpect(status().isUnauthorized());
    }

    @Test
    void deletedUserIs401() throws Exception {
        when(store.loadSessionState(MEMBER.userId(), MEMBER.tenantId())).thenReturn(Optional.empty());
        mvc.perform(get("/v1/session").with(sessions.as(MEMBER))).andExpect(status().isUnauthorized());
    }

    @Test
    void sessionForAnotherFirmThanTheCredentialIs401() throws Exception {
        // a token naming firm B for a user whose credential is in firm A finds no credential row
        TestUser spoofed = new TestUser(MEMBER.userId(), "00000000-0000-4000-8000-00000000000b", MEMBER.email(),
                "staff", MEMBER.sessionVersion());
        when(store.loadSessionState(spoofed.userId(), spoofed.tenantId())).thenReturn(Optional.empty());
        mvc.perform(get("/v1/session").with(sessions.as(spoofed))).andExpect(status().isUnauthorized());
    }

    @Test
    void memberCannotReachAdminOnlyActuator() throws Exception {
        mvc.perform(get("/actuator/metrics").with(sessions.as(MEMBER))).andExpect(status().isForbidden());
    }

    // ---- CSRF -------------------------------------------------------------------------------------------

    @Test
    void stateChangingRequestWithoutTheHeaderIs403EvenWithASession() throws Exception {
        mvc.perform(post("/v1/notices").cookie(sessions.cookieFor(MEMBER))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("csrf_rejected"));
    }

    @Test
    void stateChangingRequestFromAnotherOriginIs403() throws Exception {
        mvc.perform(post("/v1/notices").with(sessions.as(MEMBER)).header("Origin", "https://evil.example")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/v1/notices").with(sessions.as(MEMBER)).header("Sec-Fetch-Site", "cross-site")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
    }

    // ---- sign-in / sign-out --------------------------------------------------------------------------------

    void storedCredential() {
        when(store.findCredentialByEmail(MEMBER.email())).thenReturn(Optional.of(new AuthStore.Credential(
                MEMBER.userId(), MEMBER.tenantId(), encoder.encode(PASSWORD), 0, null, MEMBER.sessionVersion(), false)));
    }

    @Test
    void loginSetsAHardenedSessionCookieThatThenWorks() throws Exception {
        storedCredential();
        MvcResult r = mvc.perform(TestSessions.csrf(post("/v1/auth/login"))
                        .header("Origin", "http://localhost:3000")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"member@firm-a.example\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenant_id").value(MEMBER.tenantId()))
                .andExpect(jsonPath("$.role").value("staff"))
                .andReturn();
        String setCookie = r.getResponse().getHeader("Set-Cookie");
        assertNotNull(setCookie);
        assertTrue(setCookie.startsWith("nd_session="));
        assertTrue(setCookie.contains("HttpOnly"));
        assertTrue(setCookie.contains("Secure"));
        assertTrue(setCookie.contains("SameSite=Strict"));
        assertFalse(r.getResponse().getContentAsString().contains(setCookie.substring(11, 40)), "token not in the body");

        Cookie session = r.getResponse().getCookie("nd_session");
        mvc.perform(get("/v1/session").cookie(session)).andExpect(status().isOk());
    }

    @Test
    void loginWithWrongPasswordIs401() throws Exception {
        storedCredential();
        mvc.perform(TestSessions.csrf(post("/v1/auth/login")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"member@firm-a.example\",\"password\":\"wrong password\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist("Set-Cookie"));
    }

    @Test
    void loginWithoutTheCsrfHeaderIs403() throws Exception {
        storedCredential();
        mvc.perform(post("/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"member@firm-a.example\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void logoutRevokesAndClearsTheCookie() throws Exception {
        mvc.perform(post("/v1/auth/logout").with(sessions.as(MEMBER)))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));
        verify(store).bumpSessionVersion(MEMBER.userId(), MEMBER.tenantId());
    }

    @Test
    void logoutWithoutASessionStillClearsTheCookie() throws Exception {
        mvc.perform(TestSessions.csrf(post("/v1/auth/logout")))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));
        verify(store, never()).bumpSessionVersion(any(), any());
    }

    @Test
    void passwordChangeNeedsASession() throws Exception {
        mvc.perform(TestSessions.csrf(post("/v1/auth/password")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"current_password\":\"a\",\"new_password\":\"b\"}"))
                .andExpect(status().isUnauthorized());
    }
}
