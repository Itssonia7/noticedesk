package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.controller.DraftController;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.llm.DraftRunContext;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.testsupport.PostgresRig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The live run of 10 December logged "Failed to persist issue_matches ... bad SQL grammar" and stored nothing. The SQL
 * was valid: the pipeline is built by hand ({@link V7PipelineWiring}), so Spring never called
 * {@code setTransactionTemplate}; the insert ran outside a transaction, the tenant set by {@code set_config(..., true)}
 * ended with its own statement, and row-level security refused the row (SQLState 42501, which Spring reports as
 * BadSqlGrammarException). {@link IssueMatchesOnPostgresTest} set the template itself, so it never saw the production
 * wiring. These tests use the production wiring. Real Postgres (skipped unless {@code NOTICEDESK_TEST_PG_URL} is set).
 */
class IssueMatchesWiringOnPostgresTest {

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
        TenantContextHolder.clear();
        if (pg != null) pg.close();
    }

    private V7DraftingPipelineService productionWiring() {
        AppProperties props = new AppProperties();
        return V7PipelineWiring.build(new V7PipelineWiring.Parts(props, pg.jdbc, new ObjectMapper(), new LlmFactory(props),
                null, null, null, null));
    }

    private UUID draft() {
        return pg.inTenant(tenant, () -> pg.jdbc.queryForObject("""
                INSERT INTO drafts (tenant_id, matter_id, version, status, notice_id, content, sections)
                VALUES (:t, :m, 1, 'generating', :n, '[]'::jsonb, '[]'::jsonb) RETURNING draft_id""",
                Map.of("t", tenant, "m", ids.get("matter"), "n", ids.get("notice")), UUID.class));
    }

    private static IssueMatchRecord record(int no, String status) {
        return new IssueMatchRecord(no, no == 2 ? "defect" : "demand", List.of(String.valueOf(no + 2)), status,
                List.of("CARD-00" + no), List.of("CARD-009"), "Synthetic reason for issue " + no,
                List.of("not a refund case"), List.of("Confirm the supplier filed returns"), List.of("info:x"),
                Map.of("amount", "1,20,000"), no == 2 ? IssueMatchRecord.WRITER_PARTNER : IssueMatchRecord.WRITER_TEMPLATE);
    }

    @Test
    void theProductionWiringStoresTheMatches() {
        V7DraftingPipelineService p = productionWiring();
        assertNotNull(p.transactionTemplate(), "the wiring sets the transaction template");
        UUID draftId = draft();
        String problem;
        try (DraftRunContext ignored = DraftRunContext.open(tenant, draftId)) {
            problem = p.persistIssueMatches(tenant, ids.get("notice"), List.of(new MatchedIssue(1, "full", "demand",
                    List.of("CARD-001"), List.of(), "why", List.of(), Map.of(), List.of("3"), List.of(), List.of())));
        }
        assertNull(problem);
        assertEquals(1, pg.inTenant(tenant, () -> pg.jdbc.queryForObject(
                "SELECT COUNT(*)::int FROM issue_matches WHERE draft_id = :d", Map.of("d", draftId), Integer.class)));
    }

    @Test
    void aFailedInsertRollsBackToItsSavepointAndTheTransactionGoesOn() {
        UUID draftId = draft();
        String[] reason = new String[1];
        Integer drafts = pg.inTenant(tenant, () -> {
            // "maybe" breaks the status CHECK: the insert fails inside the draft's transaction
            reason[0] = IssueMatchStore.saveInSavepoint(pg.jdbc, new ObjectMapper(), tenant, ids.get("notice"), draftId,
                    List.of(record(1, "full"), record(2, "maybe")));
            // the transaction is still usable (no "current transaction is aborted")
            return pg.jdbc.queryForObject("SELECT COUNT(*)::int FROM drafts WHERE draft_id = :d", Map.of("d", draftId), Integer.class);
        });
        assertNotNull(reason[0]);
        assertEquals(1, drafts);
        assertEquals(0, pg.inTenant(tenant, () -> pg.jdbc.queryForObject(
                "SELECT COUNT(*)::int FROM issue_matches", Map.of(), Integer.class)), "the savepoint took back issue 1 too");
    }

    @Test
    void theIssuesRouteReturnsTheRowsForTheCallersFirmOnly() {
        UUID draftId = draft();
        assertNull(pg.inTenant(tenant, () -> IssueMatchStore.saveInSavepoint(pg.jdbc, new ObjectMapper(), tenant,
                ids.get("notice"), draftId, List.of(record(1, "full"), record(2, "none")))));
        DraftController controller = new DraftController(pg.jdbc, null, null, null, null, null);

        TenantContextHolder.set(new AuthClaims(UUID.randomUUID().toString(), tenant.toString(), null));
        Map<String, Object> out = pg.tx.execute(s -> controller.getIssues(draftId));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> issues = (List<Map<String, Object>>) out.get("issues");
        assertEquals(2, issues.size());
        Map<String, Object> first = issues.get(0);
        assertEquals(1, first.get("issue_no"));
        assertEquals("demand", first.get("kind"));
        assertEquals("full", first.get("status"));
        assertEquals(List.of("3"), first.get("notice_paras"));
        assertEquals(List.of("CARD-001"), first.get("card_ids"));
        assertEquals(List.of("CARD-009"), first.get("alternate_card_ids"));
        assertEquals("Synthetic reason for issue 1", first.get("why"));
        assertEquals(List.of("not a refund case"), first.get("not_this_if"));
        assertEquals(List.of("Confirm the supplier filed returns"), first.get("facts_to_confirm"));
        assertEquals(List.of("info:x"), first.get("flags"));
        assertEquals(IssueMatchRecord.WRITER_TEMPLATE, first.get("writer"));
        assertEquals("defect", issues.get(1).get("kind"));
        assertEquals(ids.get("notice").toString(), out.get("notice_id"));

        TenantContextHolder.set(new AuthClaims(UUID.randomUUID().toString(), otherTenant.toString(), null));
        assertThrows(NotFoundException.class, () -> pg.tx.execute(s -> controller.getIssues(draftId)));
    }
}
