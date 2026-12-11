package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.testsupport.PostgresRig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase A3 migrations on real Postgres (skipped unless {@code NOTICEDESK_TEST_PG_URL} is set, see {@link PostgresRig}):
 * an 'uncovered' issue_matches row with the rejected / proposed card and status reason columns (V39 to V41), and a
 * matching log (V42) stored under the tenant, readable by that firm only. Synthetic data.
 */
class GuardrailsOnPostgresTest {

    PostgresRig pg;
    UUID tenant;
    UUID otherTenant;
    Map<String, UUID> ids;
    UUID draftId;

    @BeforeEach
    void setUp() {
        pg = PostgresRig.start();
        tenant = pg.createTenant("Synthetic Firm");
        otherTenant = pg.createTenant("Other Synthetic Firm");
        ids = pg.seedNotice(tenant, "AAACZ1111Q", "27AAACZ1111Q1Z5");
        draftId = pg.inTenant(tenant, () -> pg.jdbc.queryForObject("""
                INSERT INTO drafts (tenant_id, matter_id, version, status, notice_id, content, sections)
                VALUES (:t, :m, 1, 'generating', :n, '[]'::jsonb, '[]'::jsonb) RETURNING draft_id""",
                Map.of("t", tenant, "m", ids.get("matter"), "n", ids.get("notice")), UUID.class));
    }

    @AfterEach
    void tearDown() {
        if (pg != null) pg.close();
    }

    @Test
    void uncoveredRejectedAndRefusedIssueRowsAreStored() {
        List<IssueMatchRecord> records = List.of(
                new IssueMatchRecord(1, "demand", List.of("2"), "none", List.of(), List.of(), "w", List.of(), List.of(),
                        List.of("card_not_shown: NDK-507"), Map.of(), IssueMatchRecord.WRITER_AI_NEW_ISSUE),
                new IssueMatchRecord(2, "demand", List.of("6"), "none", List.of(), List.of(), "w", List.of(), List.of(),
                        List.of("ready_draft_not_valid: NDK-586: period: the ready draft is valid from 01-01-2021"), Map.of(),
                        IssueMatchRecord.WRITER_AI_NEW_ISSUE),
                new IssueMatchRecord(3, "demand", List.of("8"), V7DraftingPipelineService.STATUS_UNCOVERED, List.of(), List.of(),
                        "not identified", List.of(), List.of(), List.of(), Map.of("label", "Objection 7", "amount_penalty", "25000"),
                        IssueMatchRecord.WRITER_PARTNER));
        String why = pg.inTenant(tenant, () -> IssueMatchStore.saveInSavepoint(pg.jdbc, new ObjectMapper(), tenant, ids.get("notice"),
                draftId, records));
        assertNull(why, "stored: the 'uncovered' status is allowed (V41)");
        List<Map<String, Object>> rows = pg.inTenant(tenant, () -> IssueMatchStore.forDraft(pg.jdbc, tenant, draftId));
        assertEquals(3, rows.size());
        assertEquals("NDK-507", rows.get(0).get("rejected_card_id"));
        assertEquals("NDK-586", rows.get(1).get("proposed_card_id"));
        assertEquals("ready draft not valid for this notice: period: the ready draft is valid from 01-01-2021", rows.get(1).get("status_reason"));
        assertEquals("uncovered", rows.get(2).get("status"));
        assertEquals("partner", rows.get(2).get("writer"));
        // any other status is still refused
        assertThrows(org.springframework.dao.DataAccessException.class, () -> pg.inTenant(tenant, () -> pg.jdbc.update(
                "INSERT INTO issue_matches (tenant_id, notice_id, issue_no, status) VALUES (:t, :n, 9, 'maybe')",
                Map.of("t", tenant, "n", ids.get("notice")))));
    }

    @Test
    void theMatchingLogIsStoredUnderTheTenant_andInvisibleToAnotherFirm() {
        Map<String, Object> log = Map.of(
                "shortlist", Map.of("shown", "shortlist", "cards", List.of(Map.of("card_id", "NDK-501", "rank", 1, "label_score", 1.2))),
                "calls", Map.of("matching", Map.of("model", "synthetic-model", "input_tokens", 1000)),
                "issues", List.of(Map.of("issue_no", 1, "chosen_top_scored", true)),
                "summary", Map.of("cost_total_inr", new BigDecimal("0.4200"), "chosen_top_scored", 1, "matched_issues", 1));
        String why = pg.inTenant(tenant, () -> MatchingLogStore.saveInSavepoint(pg.jdbc, new ObjectMapper(), tenant, ids.get("notice"),
                draftId, log));
        assertNull(why);
        Map<String, Object> row = pg.inTenant(tenant, () -> MatchingLogStore.forDraft(pg.jdbc, tenant, draftId));
        assertNotNull(row);
        assertEquals(0, new BigDecimal("0.4200").compareTo((BigDecimal) row.get("cost_inr")));
        assertTrue(row.get("shortlist").toString().contains("NDK-501"));
        // row-level security: another firm sees nothing, even asking for this draft
        assertNull(pg.inTenant(otherTenant, () -> MatchingLogStore.forDraft(pg.jdbc, otherTenant, draftId)));
        assertEquals(0, pg.inTenant(otherTenant, () -> pg.jdbc.queryForObject("SELECT COUNT(*)::int FROM matching_logs", Map.of(), Integer.class)));
    }
}
