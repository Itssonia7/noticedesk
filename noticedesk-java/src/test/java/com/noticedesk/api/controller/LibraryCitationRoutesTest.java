package com.noticedesk.api.controller;

import com.noticedesk.api.agent.IndianKanoonClient;
import com.noticedesk.api.security.AuthStore;
import com.noticedesk.api.security.SessionTokenService;
import com.noticedesk.api.service.citations.LibraryCitation;
import com.noticedesk.api.service.citations.LibraryCitationStore;
import com.noticedesk.api.service.citations.ReferenceClassifier;
import com.noticedesk.api.testsupport.TestSessions;
import com.noticedesk.api.testsupport.TestSessions.TestUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** The citation library routes are admin-only; members are refused before anything is read, synced or searched. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://localhost:5432/noticedesk_test",
        "spring.flyway.enabled=false"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class LibraryCitationRoutesTest {

    static final String TENANT_A = "00000000-0000-4000-8000-00000000000a";
    static final TestUser ADMIN_A = new TestUser("00000000-0000-4000-8000-0000000000a0", TENANT_A,
            "admin@firm-a.example", "partner", 0);
    static final TestUser MEMBER_A = new TestUser("00000000-0000-4000-8000-0000000000a1", TENANT_A,
            "member@firm-a.example", "staff", 0);

    @Autowired MockMvc mvc;
    @Autowired SessionTokenService tokens;
    @MockBean AuthStore authStore;
    @MockBean NamedParameterJdbcTemplate jdbc;
    @MockBean PlatformTransactionManager transactionManager;
    @MockBean LibraryCitationStore store;
    @MockBean IndianKanoonClient ik;
    TestSessions sessions;

    LibraryCitation ruling;

    @BeforeEach
    void setUp() {
        sessions = new TestSessions(tokens, authStore).register(ADMIN_A).register(MEMBER_A);
        ruling = LibraryCitation.fresh("TPL-1", 1, "CARD-1", ReferenceClassifier.classify("In re Example Foods (AAR Karnataka)"),
                OffsetDateTime.now());
        when(store.list(any(), any(), any(), anyBoolean())).thenReturn(List.of(ruling));
        when(store.byId(ruling.citationId())).thenReturn(Optional.of(ruling));
        when(store.byKey(ruling.normalisedKey())).thenReturn(List.of(ruling));
        when(store.templates()).thenReturn(List.of());
    }

    @Test
    void membersAreRefusedEveryRoute() throws Exception {
        mvc.perform(get("/v1/library/citations").with(sessions.as(MEMBER_A))).andExpect(status().isForbidden());
        mvc.perform(post("/v1/library/citations/sync").with(sessions.as(MEMBER_A))).andExpect(status().isForbidden());
        mvc.perform(post("/v1/library/citations/verify").with(sessions.as(MEMBER_A)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"max_searches\":5}")).andExpect(status().isForbidden());
        mvc.perform(post("/v1/library/citations/" + ruling.citationId() + "/manual").with(sessions.as(MEMBER_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"verified_manually\",\"source\":\"x\",\"note\":\"y\"}")).andExpect(status().isForbidden());
        verifyNoInteractions(store);
        verifyNoInteractions(ik);
    }

    @Test
    void anonymousIs401() throws Exception {
        mvc.perform(get("/v1/library/citations")).andExpect(status().isUnauthorized());
        // an anonymous POST is stopped by the CSRF guard before sign-in is checked
        mvc.perform(post("/v1/library/citations/verify")).andExpect(status().isForbidden());
        verifyNoInteractions(ik);
    }

    @Test
    void anAdminListsTheRecords() throws Exception {
        mvc.perform(get("/v1/library/citations").with(sessions.as(ADMIN_A)).param("status", "unchecked").param("class", "advance_ruling"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.citations[0].ref_class").value("advance_ruling"))
                .andExpect(jsonPath("$.citations[0].status").value("unchecked"));
        verify(store).list("unchecked", "advance_ruling", null, false);
        mvc.perform(get("/v1/library/citations").with(sessions.as(ADMIN_A)).param("status", "bogus"))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void verifyWithoutAMaximumIsADryRunAndSearchesNothing() throws Exception {
        mvc.perform(post("/v1/library/citations/verify").with(sessions.as(ADMIN_A)).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dry_run").value(true))
                .andExpect(jsonPath("$.searches_made").value(0));
        mvc.perform(post("/v1/library/citations/verify").with(sessions.as(ADMIN_A)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"max_searches\":-1}"))
                .andExpect(status().isUnprocessableEntity());
        verifyNoInteractions(ik);
        verify(store, never()).update(any());
    }

    @Test
    void anAdminRecordsAManualVerification_sourceAndNoteRequired() throws Exception {
        mvc.perform(post("/v1/library/citations/" + ruling.citationId() + "/manual").with(sessions.as(ADMIN_A))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"verified_manually\",\"note\":\"read\"}"))
                .andExpect(status().isUnprocessableEntity());
        verify(store, never()).update(any());
        mvc.perform(post("/v1/library/citations/" + ruling.citationId() + "/manual").with(sessions.as(ADMIN_A))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"verified_manually\",\"source\":\"AAR order copy on file\",\"note\":\"read by the partner\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.updated").value(1))
                .andExpect(jsonPath("$.citations[0].status").value("verified_manually"))
                .andExpect(jsonPath("$.citations[0].manual_by").value(ADMIN_A.userId()));
        verify(store).update(argThat(c -> "verified_manually".equals(c.status()) && "AAR order copy on file".equals(c.manualSource())));
        mvc.perform(post("/v1/library/citations/" + UUID.randomUUID() + "/manual").with(sessions.as(ADMIN_A))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"not_found\",\"note\":\"n\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void anAdminSyncsTheLibraryWithoutSearching() throws Exception {
        mvc.perform(post("/v1/library/citations/sync").with(sessions.as(ADMIN_A)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.templates").value(0));
        verifyNoInteractions(ik);
    }
}
