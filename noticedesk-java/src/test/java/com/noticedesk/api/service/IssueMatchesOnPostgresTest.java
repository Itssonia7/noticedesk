package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.llm.DraftRunContext;
import com.noticedesk.api.testsupport.PostgresRig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * issue_matches is row-level secured and the draft pipeline runs outside any transaction: the rows used to be
 * inserted with no tenant set and every insert was refused (logged as ERROR on every draft). They are now written in a
 * transaction with the tenant set, under the right tenant and with the run's draft id. Real Postgres (skipped unless
 * {@code NOTICEDESK_TEST_PG_URL} is set, see {@link PostgresRig}).
 */
class IssueMatchesOnPostgresTest {

    PostgresRig pg;
    UUID tenant;
    UUID otherTenant;
    Map<String, UUID> ids;

    @BeforeEach
    void setUp() {
        pg = PostgresRig.start();
        tenant = pg.createTenant("Synthetic Firm");
        otherTenant = pg.createTenant("Other Synthetic Firm");
        ids = pg.seedNotice(tenant, "AAACZ1111Q", "27AAACZ1111Q1Z5");
    }

    @AfterEach
    void tearDown() {
        if (pg != null) pg.close();
    }

    private V7DraftingPipelineService pipeline() {
        V7DraftingPipelineService p = new V7DraftingPipelineService(null, pg.jdbc, new ObjectMapper(), null, null, null, null,
                null, null, null, null, new AppProperties(), null);
        p.setTransactionTemplate(pg.tx);
        return p;
    }

    private static MatchedIssue issue(int no) {
        return new MatchedIssue(no, "full", "issue", List.of("CARD-001"), List.of(), "synthetic reason", List.of(),
                Map.of("amount", "10000"), List.of("2"), List.of(), List.of());
    }

    @Test
    void theMatchesAreStoredUnderTheTenantWithTheDraftId() {
        UUID draftId = pg.inTenant(tenant, () -> pg.jdbc.queryForObject("""
                INSERT INTO drafts (tenant_id, matter_id, version, status, notice_id, content, sections)
                VALUES (:t, :m, 1, 'generating', :n, '[]'::jsonb, '[]'::jsonb) RETURNING draft_id""",
                Map.of("t", tenant, "m", ids.get("matter"), "n", ids.get("notice")), UUID.class));
        try (DraftRunContext ignored = DraftRunContext.open(tenant, draftId)) {
            pipeline().persistIssueMatches(tenant, ids.get("notice"), List.of(issue(1), issue(2)));
        }
        List<Map<String, Object>> rows = pg.inTenant(tenant, () -> pg.jdbc.queryForList(
                "SELECT issue_no, draft_id, tenant_id, card_ids::text AS cards FROM issue_matches WHERE notice_id = :n ORDER BY issue_no",
                Map.of("n", ids.get("notice"))));
        assertEquals(2, rows.size(), "both matches were stored (row-level security accepted them)");
        assertEquals(draftId, rows.get(0).get("draft_id"));
        assertEquals(tenant, rows.get(0).get("tenant_id"));
        assertTrue(rows.get(0).get("cards").toString().contains("CARD-001"));
        // invisible to another firm
        assertEquals(0, pg.inTenant(otherTenant, () -> pg.jdbc.queryForObject(
                "SELECT COUNT(*)::int FROM issue_matches", Map.of(), Integer.class)));
    }

    @Test
    void withoutTheTenantTransactionTheInsertIsRefused() {
        // the old behaviour, for the record: an insert outside a tenant transaction violates the policy
        assertThrows(org.springframework.dao.DataAccessException.class, () -> pg.jdbc.update("""
                INSERT INTO issue_matches (tenant_id, notice_id, issue_no, status) VALUES (:t, :n, 1, 'full')""",
                Map.of("t", tenant, "n", ids.get("notice"))));
    }
}
