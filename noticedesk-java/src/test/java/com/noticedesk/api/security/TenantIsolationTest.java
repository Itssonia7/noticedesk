package com.noticedesk.api.security;

import com.noticedesk.api.testsupport.TestSessions;
import com.noticedesk.api.testsupport.TestSessions.TestUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * A signed-in user of firm A asking for firm B's matters, notices, documents, drafts (and inbox items, clients,
 * registrations, AI sections) gets 404 / 403 on at least one route of every controller, and the firm used for
 * every database statement is firm A, taken from the verified session, even when the request names firm B in
 * a header, a query parameter or the body.
 *
 * <p>There is no Postgres in the unit test run, so the database is a fake that behaves as row-level security
 * does for a caller of another firm: every statement sees no rows, and every {@code set_config} /
 * {@code :tid} value is recorded. All ids are synthetic.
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
class TenantIsolationTest {

    static final String TENANT_A = "00000000-0000-4000-8000-00000000000a";
    static final String TENANT_B = "00000000-0000-4000-8000-00000000000b";
    static final TestUser USER_A = new TestUser("00000000-0000-4000-8000-0000000000a1", TENANT_A,
            "partner@firm-a.example", "partner", 0);
    static final TestUser USER_B = new TestUser("00000000-0000-4000-8000-0000000000b1", TENANT_B,
            "partner@firm-b.example", "partner", 0);

    // firm B's records
    static final String MATTER_B = "00000000-0000-4000-8000-0000000b0001";
    static final String NOTICE_B = "00000000-0000-4000-8000-0000000b0002";
    static final String DOCUMENT_B = "00000000-0000-4000-8000-0000000b0003";
    static final String DRAFT_B = "00000000-0000-4000-8000-0000000b0004";
    static final String INBOX_B = "00000000-0000-4000-8000-0000000b0005";
    static final String CLIENT_B = "00000000-0000-4000-8000-0000000b0006";
    static final String REGISTRATION_B = "00000000-0000-4000-8000-0000000b0007";
    static final String SECTION_B = "00000000-0000-4000-8000-0000000b0008";
    static final String REQUIREMENT_B = "00000000-0000-4000-8000-0000000b0009";

    /** Every tenant id the application handed to the database. */
    static final List<String> TENANTS_SEEN = Collections.synchronizedList(new ArrayList<>());

    /** A database in which the caller sees no rows (another firm's ids under row-level security). */
    static class NoVisibleRows implements Answer<Object> {
        @Override
        public Object answer(InvocationOnMock inv) throws Throwable {
            for (Object arg : inv.getArguments()) {
                if (arg instanceof Map<?, ?> m && m.get("tid") != null) TENANTS_SEEN.add(String.valueOf(m.get("tid")));
                if (arg instanceof SqlParameterSource s && s.hasValue("tid")) TENANTS_SEEN.add(String.valueOf(s.getValue("tid")));
            }
            String name = inv.getMethod().getName();
            Object[] a = inv.getArguments();
            String sql = a.length > 0 && a[0] instanceof String s ? s : "";
            switch (name) {
                case "queryForObject":
                    if (sql.contains("set_config")) return "ok";
                    throw new EmptyResultDataAccessException(1);
                case "queryForMap":
                    throw new EmptyResultDataAccessException(1);
                case "queryForList":
                case "queryForStream":
                    return name.equals("queryForList") ? new ArrayList<>() : java.util.stream.Stream.empty();
                case "query":
                    Object last = a[a.length - 1];
                    if (last instanceof ResultSetExtractor<?> rse) {
                        ResultSet empty = mock(ResultSet.class);
                        when(empty.next()).thenReturn(false);
                        return rse.extractData(empty);
                    }
                    if (last instanceof RowMapper<?>) return new ArrayList<>();
                    if (last instanceof RowCallbackHandler) return null;
                    return null;
                case "update":
                    return 0;
                case "batchUpdate":
                    return new int[0];
                default:
                    return RETURNS_DEFAULTS.answer(inv);
            }
        }
    }

    @TestConfiguration
    static class FakeDatabase {
        @Bean
        @Primary
        NamedParameterJdbcTemplate noVisibleRowsJdbc() {
            return mock(NamedParameterJdbcTemplate.class, new NoVisibleRows());
        }
    }

    record Route(HttpMethod method, String path, String body) {}

    /** At least one route of every controller that reads or writes firm data. */
    static final List<Route> FIRM_B_ROUTES = List.of(
            // matters
            new Route(HttpMethod.GET, "/v1/matters/" + MATTER_B + "/drafts", null),
            new Route(HttpMethod.GET, "/v1/matters/" + MATTER_B + "/documents", null),
            // notices
            new Route(HttpMethod.GET, "/v1/notices/" + NOTICE_B, null),
            new Route(HttpMethod.GET, "/v1/notices/" + NOTICE_B + "/timeline", null),
            new Route(HttpMethod.PATCH, "/v1/notices/" + NOTICE_B, "{\"notice_type\":\"ASMT-10\"}"),
            new Route(HttpMethod.GET, "/v1/notices/" + NOTICE_B + "/triage", null),
            new Route(HttpMethod.POST, "/v1/notices/" + NOTICE_B + "/triage", null),
            new Route(HttpMethod.POST, "/v1/notices/" + NOTICE_B + "/checklist/" + REQUIREMENT_B + "/mark-na",
                    "{\"reason\":\"not needed\"}"),
            new Route(HttpMethod.POST, "/v1/notices/" + NOTICE_B + "/draft", "{}"),
            // documents
            new Route(HttpMethod.GET, "/v1/documents/" + DOCUMENT_B, null),
            new Route(HttpMethod.GET, "/v1/documents/" + DOCUMENT_B + "/file", null),
            new Route(HttpMethod.DELETE, "/v1/documents/" + DOCUMENT_B, null),
            // drafts
            new Route(HttpMethod.GET, "/v1/drafts/" + DRAFT_B, null),
            new Route(HttpMethod.GET, "/v1/drafts/" + DRAFT_B + "/export", null),
            new Route(HttpMethod.PATCH, "/v1/drafts/" + DRAFT_B + "/section",
                    "{\"section_num\":1,\"body_html\":\"<p>x</p>\"}"),
            // inbox documents (DocumentController, RoutingController)
            new Route(HttpMethod.GET, "/v1/inbox/" + INBOX_B + "/ocr", null),
            new Route(HttpMethod.POST, "/v1/documents/inbox/" + INBOX_B + "/retry-ocr", null),
            new Route(HttpMethod.GET, "/v1/inbox/" + INBOX_B + "/parsed", null),
            new Route(HttpMethod.POST, "/v1/inbox/" + INBOX_B + "/reject", "{\"reason\":\"spam\"}"),
            // clients and registrations
            new Route(HttpMethod.GET, "/v1/clients/" + CLIENT_B, null),
            new Route(HttpMethod.DELETE, "/v1/clients/" + CLIENT_B, null),
            new Route(HttpMethod.GET, "/v1/registrations/" + REGISTRATION_B + "/notices", null),
            // AI issue sections
            new Route(HttpMethod.POST, "/api/v7/ai-sections/" + SECTION_B + "/promote", "{}")
    );

    @Autowired MockMvc mvc;
    @Autowired SessionTokenService tokens;
    @MockBean AuthStore store;
    @MockBean PlatformTransactionManager transactionManager;
    TestSessions sessions;

    @BeforeEach
    void setUp() {
        sessions = new TestSessions(tokens, store).register(USER_A).register(USER_B);
        TENANTS_SEEN.clear();
    }

    private MvcResult call(Route r, TestUser user, boolean spoof) throws Exception {
        var req = request(r.method(), r.path()).with(sessions.as(user));
        if (spoof) {
            // every way a request could try to name firm B
            req.header("X-Dev-Tenant-Id", TENANT_B).header("X-Dev-User-Id", USER_B.userId())
                    .header("X-Tenant-Id", TENANT_B).param("tenant_id", TENANT_B);
        }
        if (r.body() != null) {
            String body = r.body();
            if (spoof && body.startsWith("{")) {
                body = "{\"tenant_id\":\"" + TENANT_B + "\"" + (body.equals("{}") ? "}" : "," + body.substring(1));
            }
            req.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(req).andReturn();
    }

    @Test
    void firmAUserGets404Or403OnFirmBRecordsOnEveryController() throws Exception {
        List<String> wrong = new ArrayList<>();
        for (Route r : FIRM_B_ROUTES) {
            MvcResult res = call(r, USER_A, true);
            int status = res.getResponse().getStatus();
            if (status != 404 && status != 403) {
                wrong.add(r.method() + " " + r.path() + " -> " + status + " " + res.getResponse().getContentAsString());
            }
        }
        assertTrue(wrong.isEmpty(), "routes that did not answer 404/403 for another firm's record:\n"
                + String.join("\n", wrong));
    }

    @Test
    void theDatabaseOnlyEverSeesTheSessionsFirm() throws Exception {
        for (Route r : FIRM_B_ROUTES) {
            call(r, USER_A, true);
        }
        mvc.perform(request(HttpMethod.GET, "/v1/search").param("q", "anything").param("tenant_id", TENANT_B)
                .with(sessions.as(USER_A)).header("X-Dev-Tenant-Id", TENANT_B)).andReturn();
        mvc.perform(request(HttpMethod.GET, "/v1/notices").param("tenant_id", TENANT_B)
                .with(sessions.as(USER_A)).header("X-Dev-Tenant-Id", TENANT_B)).andReturn();
        assertFalse(TENANTS_SEEN.isEmpty(), "the routes reached the database");
        assertTrue(TENANTS_SEEN.stream().allMatch(TENANT_A::equals),
                "a statement ran for another firm than the session's: " + TENANTS_SEEN);
    }

    @Test
    void theSameRoutesRunForFirmBWhenFirmBsUserAsks() throws Exception {
        // control: the firm the database sees follows the session, not the route
        for (Route r : FIRM_B_ROUTES) {
            call(r, USER_B, false);
        }
        assertFalse(TENANTS_SEEN.isEmpty());
        assertTrue(TENANTS_SEEN.stream().allMatch(TENANT_B::equals), String.valueOf(TENANTS_SEEN));
    }

    @Test
    void withoutASessionEveryRouteIs401() throws Exception {
        for (Route r : FIRM_B_ROUTES) {
            var req = request(r.method(), r.path())
                    .header("X-Dev-Tenant-Id", TENANT_B).header("X-Dev-User-Id", USER_B.userId())
                    .header("X-Requested-With", "NoticeDesk");
            if (r.body() != null) req.contentType(MediaType.APPLICATION_JSON).content(r.body());
            int status = mvc.perform(req).andReturn().getResponse().getStatus();
            assertEquals(401, status, r.method() + " " + r.path());
        }
        assertTrue(TENANTS_SEEN.isEmpty());
    }
}
