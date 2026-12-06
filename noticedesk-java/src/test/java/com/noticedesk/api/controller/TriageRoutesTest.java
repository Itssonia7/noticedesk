package com.noticedesk.api.controller;

import com.noticedesk.api.agent.NoticeTriageAgent;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * POST / GET /v1/notices/{id}/triage and the checklist routes against the V16 schema.
 *
 * <p>On a real Postgres the triage routes answered 500: the controller wrote notice_triage.risk_level / triage_id /
 * updated_at and notice_document_requirements.name / description / not_applicable_reason, none of which the
 * migration creates, and left out the NOT NULL prompt_version, label and rationale. The website reads the V16 names
 * (label, rationale, marked_na_reason, position, prompt_version) and sends {@code document_id}. Synthetic data only.
 */
class TriageRoutesTest {

    private static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    private static final UUID NOTICE = UUID.fromString("00000000-0000-4000-8000-000000000d01");

    private NamedParameterJdbcTemplate jdbc;
    private NoticeTriageAgent agent;
    private TriageController controller;
    private final List<String> updates = new ArrayList<>();
    private final List<Map<String, Object>> updateParams = new ArrayList<>();

    @BeforeEach
    void setUp() {
        jdbc = mock(NamedParameterJdbcTemplate.class);
        agent = mock(NoticeTriageAgent.class);
        TenantContextHolder.set(new AuthClaims("00000000-0000-4000-8000-0000000000a1", TENANT, null, "partner"));
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.update(anyString(), anyMap())).thenAnswer(inv -> {
            updates.add(inv.getArgument(0));
            updateParams.add(inv.getArgument(1));
            return 1;
        });
        controller = new TriageController(jdbc, mock(AuditService.class), new AppProperties(), agent);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    void runTriageWritesTheV16ColumnsAndAnswersTheWebsitePayload() {
        when(jdbc.queryForList(contains("FROM notices n"), anyMap())).thenReturn(List.of(new HashMap<>(Map.of("notice_id", NOTICE))));
        when(agent.generateTriage(anyMap(), any())).thenReturn(Map.of("summary", "Synthetic summary", "risk_level", "high",
                "checklist", List.of(Map.of("name", "GSTR-2A for FY 2021-22", "description", "to reconcile ITC", "required", true))));
        Map<String, Object> triageRow = new HashMap<>();
        triageRow.put("summary", "Synthetic summary");
        triageRow.put("status", "ready_to_gather");
        triageRow.put("prompt_version", TriageController.PROMPT_VERSION);
        when(jdbc.queryForList(contains("FROM notice_triage"), anyMap())).thenReturn(List.of(triageRow));
        Map<String, Object> item = new HashMap<>();
        item.put("requirement_id", UUID.randomUUID());
        item.put("label", "GSTR-2A for FY 2021-22");
        item.put("rationale", "to reconcile ITC");
        item.put("is_required", true);
        item.put("status", "pending");
        item.put("position", 0);
        when(jdbc.queryForList(contains("FROM notice_document_requirements r"), anyMap())).thenReturn(List.of(item));

        Map<String, Object> out = controller.runTriage(NOTICE);

        String upsert = updates.stream().filter(s -> s.contains("INSERT INTO notice_triage")).findFirst().orElseThrow();
        assertTrue(upsert.contains("prompt_version"), upsert);
        assertFalse(upsert.contains("risk_level"), upsert);
        int i = indexOf("INSERT INTO notice_document_requirements");
        assertTrue(updates.get(i).contains("label") && updates.get(i).contains("rationale"), updates.get(i));
        assertEquals("GSTR-2A for FY 2021-22", updateParams.get(i).get("label"));
        assertEquals(0, updateParams.get(i).get("pos"));

        assertEquals("ready_to_gather", out.get("status"));
        assertEquals(TriageController.PROMPT_VERSION, out.get("prompt_version"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> checklist = (List<Map<String, Object>>) out.get("checklist");
        assertEquals("GSTR-2A for FY 2021-22", checklist.get(0).get("label"));
        assertTrue(checklist.get(0).containsKey("marked_na_reason"));
    }

    @Test
    void noTriageYetIsNotStarted() {
        when(jdbc.queryForList(contains("FROM notices WHERE notice_id"), anyMap())).thenReturn(List.of(Map.of("notice_id", NOTICE)));
        when(jdbc.queryForList(contains("FROM notice_triage"), anyMap())).thenReturn(List.of());
        Map<String, Object> out = controller.getTriage(NOTICE);
        assertEquals("not_started", out.get("status"));
        assertEquals(List.of(), out.get("checklist"));
    }

    @Test
    void markNotApplicableStoresTheReasonInMarkedNaReason() {
        UUID rid = UUID.randomUUID();
        when(jdbc.queryForList(contains("SELECT requirement_id FROM notice_document_requirements"), anyMap()))
                .thenReturn(List.of(Map.of("requirement_id", rid)));
        when(jdbc.queryForObject(contains("COUNT(*)"), anyMap(), eq(Integer.class))).thenReturn(0);
        when(jdbc.queryForList(contains("FROM notice_triage"), anyMap())).thenReturn(List.of());
        controller.markNotApplicable(NOTICE, rid, new TriageController.MarkNaRequest("not relevant"));
        int i = indexOf("SET status = 'not_applicable'");
        assertTrue(updates.get(i).contains("marked_na_reason"), updates.get(i));
        assertEquals("not relevant", updateParams.get(i).get("reason"));
        assertFalse(updates.stream().anyMatch(s -> s.contains("UPDATE notice_triage") && s.contains("updated_at")), updates.toString());
    }

    @Test
    void attachReadsTheWebsitesDocumentIdAndRefusesAMissingOne() throws Exception {
        var om = Jackson2ObjectMapperBuilder.json().build();
        UUID doc = UUID.fromString("00000000-0000-4000-8000-000000000b01");
        assertEquals(doc, om.readValue("{\"document_id\":\"" + doc + "\"}", TriageController.AttachDocumentRequest.class).documentId());
        UUID rid = UUID.randomUUID();
        when(jdbc.queryForList(contains("SELECT requirement_id FROM notice_document_requirements"), anyMap()))
                .thenReturn(List.of(Map.of("requirement_id", rid)));
        assertThrows(AppValidationException.class,
                () -> controller.attachDocument(NOTICE, rid, new TriageController.AttachDocumentRequest(null)));
    }

    private int indexOf(String fragment) {
        for (int i = 0; i < updates.size(); i++) if (updates.get(i).contains(fragment)) return i;
        fail("no statement with " + fragment + " in " + updates);
        return -1;
    }

    /** With no triage provider key the agent throws; the route answered 500. */
    @Test
    void anUnavailableTriageProviderIs503AndWritesNothing() {
        when(jdbc.queryForList(contains("FROM notices n"), anyMap())).thenReturn(List.of(new HashMap<>(Map.of("notice_id", NOTICE))));
        when(agent.generateTriage(anyMap(), any())).thenThrow(new IllegalArgumentException("API key must be provided"));
        var e = assertThrows(com.noticedesk.api.exception.AppException.class, () -> controller.runTriage(NOTICE));
        assertEquals(503, e.getHttpStatus());
        assertEquals("triage_unavailable", e.getCode());
        assertTrue(updates.isEmpty(), updates.toString());
    }

    /** The privacy check refused the triage call: a clear 503, nothing sent, nothing written. */
    @Test
    void aPrivacyRefusalIs503WithTheReasonAndWritesNothing() {
        when(jdbc.queryForList(contains("FROM notices n"), anyMap())).thenReturn(List.of(new HashMap<>(Map.of("notice_id", NOTICE))));
        when(agent.generateTriage(anyMap(), any())).thenThrow(new com.noticedesk.api.service.llm.PrivacyGuardedLlmProvider
                .PromptPrivacyException("pan"));
        var e = assertThrows(com.noticedesk.api.exception.AppException.class, () -> controller.runTriage(NOTICE));
        assertEquals(503, e.getHttpStatus());
        assertEquals("triage_privacy_refused", e.getCode());
        assertTrue(e.getMessage().contains("privacy check") && e.getMessage().contains("(pan)"), e.getMessage());
        assertTrue(updates.isEmpty(), updates.toString());
    }

    /** The real values could not be put back: nothing written. */
    @Test
    void aPlaceholderLeftInTheResultIs503AndWritesNothing() {
        when(jdbc.queryForList(contains("FROM notices n"), anyMap())).thenReturn(List.of(new HashMap<>(Map.of("notice_id", NOTICE))));
        when(agent.generateTriage(anyMap(), any())).thenThrow(new NoticeTriageAgent.TriageRestoreException("not restored."));
        var e = assertThrows(com.noticedesk.api.exception.AppException.class, () -> controller.runTriage(NOTICE));
        assertEquals("triage_restore_failed", e.getCode());
        assertTrue(updates.isEmpty(), updates.toString());
    }

    /** The firm's record of the client is loaded and passed to the agent for masking. */
    @Test
    void theClientsRecordIsPassedForMasking() {
        when(jdbc.queryForList(contains("FROM notices n"), anyMap())).thenReturn(List.of(new HashMap<>(Map.of("notice_id", NOTICE))));
        Map<String, Object> client = new HashMap<>();
        client.put("legal_name", "Zeta Alloys Private Limited");
        client.put("trade_name", "Zeta Metal Works");
        client.put("pan", "ZZZZZ9999Z");
        client.put("identifier_value", "27ZZZZZ9999Z1Z9");
        when(jdbc.queryForList(contains("FROM clients c"), anyMap())).thenReturn(List.of(client));
        var captured = new java.util.concurrent.atomic.AtomicReference<com.noticedesk.api.service.privacy.KnownIdentifiers>();
        when(agent.generateTriage(anyMap(), any())).thenAnswer(inv -> {
            captured.set(inv.getArgument(1));
            throw new IllegalStateException("stop here");
        });
        assertThrows(com.noticedesk.api.exception.AppException.class, () -> controller.runTriage(NOTICE));
        List<String> values = captured.get().values().stream().map(k -> k.kind() + ":" + k.value()).toList();
        assertTrue(values.contains("taxpayer_name:Zeta Metal Works") && values.contains("pan:ZZZZZ9999Z")
                && values.contains("gstin:27ZZZZZ9999Z1Z9"), values.toString());
    }
}
