package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.IssueMatchingAgent.UnsureCandidate;
import com.noticedesk.api.controller.DraftController;
import com.noticedesk.api.controller.IssueChoiceController;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.testsupport.PostgresRig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase A4 migration (V43) on real Postgres (skipped unless {@code NOTICEDESK_TEST_PG_URL} is set, see {@link PostgresRig}):
 * an 'unsure' issue_matches row with its candidates (one marked "ready draft not valid") and deciding facts, read back
 * under the tenant and invisible to another firm; the statuses 'chosen' and 'chosen_new' are allowed, any other is still
 * refused. Synthetic data.
 */
class UnsureOnPostgresTest {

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
        TenantContextHolder.clear();
        if (pg != null) pg.close();
    }

    private IssueMatchRecord unsureRow() {
        return new IssueMatchRecord(3, "demand", List.of("4"), "unsure", List.of(), List.of(), "siblings", List.of(), List.of(),
                List.of(), Map.of("period", "2021-22"), IssueMatchRecord.WRITER_PARTNER,
                List.of(new UnsureCandidate("NDK-921", "agency did not opt for forward charge", null),
                        new UnsureCandidate("NDK-922", "agency opted for forward charge", "period: the ready draft is valid from 01-04-2024")),
                List.of("Did the goods transport agency opt to pay tax under forward charge?"));
    }

    @Test
    void anUnsureRowIsStoredWithItsCandidatesAndDecidingFacts_underTheTenant() throws Exception {
        String why = pg.inTenant(tenant, () -> IssueMatchStore.saveInSavepoint(pg.jdbc, new ObjectMapper(), tenant, ids.get("notice"),
                draftId, List.of(unsureRow())));
        assertNull(why, "stored: the 'unsure' status and the V43 columns exist");
        List<Map<String, Object>> rows = pg.inTenant(tenant, () -> IssueMatchStore.forDraft(pg.jdbc, tenant, draftId));
        assertEquals(1, rows.size());
        Map<String, Object> r = rows.get(0);
        assertEquals("unsure", r.get("status"));
        List<?> cands = new ObjectMapper().readValue(r.get("candidates").toString(), List.class);
        assertEquals(2, cands.size());
        assertEquals("NDK-921", ((Map<?, ?>) cands.get(0)).get("card_id"));
        assertEquals("period: the ready draft is valid from 01-04-2024", ((Map<?, ?>) cands.get(1)).get("ready_draft_not_valid"));
        assertEquals("[\"Did the goods transport agency opt to pay tax under forward charge?\"]", r.get("deciding_facts").toString());
        assertTrue(r.get("status_reason").toString().startsWith("awaiting a CA's choice between NDK-921 and NDK-922"));
        assertNull(r.get("chosen_card_id"));
        // another firm sees nothing
        assertTrue(pg.inTenant(otherTenant, () -> IssueMatchStore.forDraft(pg.jdbc, otherTenant, draftId)).isEmpty());
    }

    @Test
    void chosenAndChosenNewAreAllowed_anyOtherStatusIsStillRefused() {
        for (String status : List.of("chosen", "chosen_new")) {
            assertEquals(1, pg.inTenant(tenant, () -> pg.jdbc.update(
                    "INSERT INTO issue_matches (tenant_id, notice_id, issue_no, status) VALUES (:t, :n, 9, :s)",
                    Map.of("t", tenant, "n", ids.get("notice"), "s", status))));
        }
        assertThrows(org.springframework.dao.DataAccessException.class, () -> pg.inTenant(tenant, () -> pg.jdbc.update(
                "INSERT INTO issue_matches (tenant_id, notice_id, issue_no, status) VALUES (:t, :n, 9, 'maybe')",
                Map.of("t", tenant, "n", ids.get("notice")))));
    }

    @Test
    void theIssuesRouteReturnsTheCandidatesAndDecidingFacts_forTheCallersFirmOnly() {
        assertNull(pg.inTenant(tenant, () -> IssueMatchStore.saveInSavepoint(pg.jdbc, new ObjectMapper(), tenant, ids.get("notice"),
                draftId, List.of(unsureRow()))));
        DraftController controller = new DraftController(pg.jdbc, null, null, null, null, null);
        TenantContextHolder.set(new AuthClaims(UUID.randomUUID().toString(), tenant.toString(), null));
        Map<String, Object> out = pg.tx.execute(s -> controller.getIssues(draftId));
        @SuppressWarnings("unchecked")
        Map<String, Object> issue = ((List<Map<String, Object>>) out.get("issues")).get(0);
        assertEquals("unsure", issue.get("status"));
        assertEquals(List.of(Map.of("card_id", "NDK-921", "reason", "agency did not opt for forward charge"),
                Map.of("card_id", "NDK-922", "reason", "agency opted for forward charge",
                        "ready_draft_not_valid", "period: the ready draft is valid from 01-04-2024")), issue.get("candidates"));
        assertEquals(List.of("Did the goods transport agency opt to pay tax under forward charge?"), issue.get("deciding_facts"));
        assertNull(issue.get("chosen_card_id"));
        TenantContextHolder.set(new AuthClaims(UUID.randomUUID().toString(), otherTenant.toString(), null));
        assertThrows(NotFoundException.class, () -> pg.tx.execute(s -> controller.getIssues(draftId)));
    }

    @Test
    void aMemberChoosesACandidate_theRowRecordsWhoWhenAndTheNote_andAnotherFirmGets404() {
        assertNull(pg.inTenant(tenant, () -> IssueMatchStore.saveInSavepoint(pg.jdbc, new ObjectMapper(), tenant, ids.get("notice"),
                draftId, List.of(unsureRow()))));
        UUID staff = pg.inTenant(tenant, () -> pg.jdbc.queryForObject(
                "INSERT INTO users (tenant_id, name, role) VALUES (:t, 'Synthetic Article', 'staff') RETURNING user_id",
                Map.of("t", tenant), UUID.class));
        IssueChoiceController controller = new IssueChoiceController(pg.jdbc, new IssueChoiceService(pg.jdbc, new ObjectMapper()), null);

        // another firm: 404, nothing changed
        TenantContextHolder.set(new AuthClaims(UUID.randomUUID().toString(), otherTenant.toString(), null, "partner"));
        assertThrows(NotFoundException.class, () -> pg.tx.execute(s -> controller.choose(draftId, 3,
                new IssueChoiceController.ChooseRequest("NDK-921", null, "x"))));

        TenantContextHolder.set(new AuthClaims(staff.toString(), tenant.toString(), null, "staff"));
        Map<String, Object> out = pg.tx.execute(s -> controller.choose(draftId, 3,
                new IssueChoiceController.ChooseRequest("NDK-921", null, "Agency's declaration on file: no forward charge option.")));
        assertEquals("chosen", out.get("status"));
        Map<String, Object> row = pg.inTenant(tenant, () -> IssueMatchStore.forDraft(pg.jdbc, tenant, draftId)).get(0);
        assertEquals("chosen", row.get("status"));
        assertEquals("NDK-921", row.get("chosen_card_id"));
        assertEquals(staff, row.get("chosen_by"));
        assertNotNull(row.get("chosen_at"));
        assertEquals("Agency's declaration on file: no forward charge option.", row.get("chosen_note"));
        assertTrue(row.get("candidates").toString().contains("NDK-922"));

        // a card id that names no user of the firm is stored without a chooser rather than failing
        TenantContextHolder.set(new AuthClaims(UUID.randomUUID().toString(), tenant.toString(), null, "staff"));
        pg.tx.execute(s -> controller.choose(draftId, 3, new IssueChoiceController.ChooseRequest(null, true, "new issue")));
        Map<String, Object> again = pg.inTenant(tenant, () -> IssueMatchStore.forDraft(pg.jdbc, tenant, draftId)).get(0);
        assertEquals("chosen_new", again.get("status"));
        assertNull(again.get("chosen_by"));
        assertNull(again.get("chosen_card_id"));
    }
}
