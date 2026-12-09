package com.noticedesk.api.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.testsupport.PostgresRig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Draft run states on a real Postgres (skipped unless {@code NOTICEDESK_TEST_PG_URL} is set, see {@link PostgresRig}):
 * one run in progress per notice is enforced by the database (V36), not by memory, and a run orphaned by a restart is
 * marked failed with a clear reason.
 */
class DraftRunStateOnPostgresTest {

    PostgresRig pg;
    UUID tenant;
    Map<String, UUID> ids;
    final List<Runnable> scheduled = new ArrayList<>();

    @BeforeEach
    void setUp() {
        pg = PostgresRig.start();
        tenant = pg.createTenant("Synthetic Firm");
        ids = pg.seedNotice(tenant, "AAACZ1111Q", "27AAACZ1111Q1Z5");
    }

    @AfterEach
    void tearDown() {
        if (pg != null) pg.close();
    }

    V7DraftRunner runner() {
        // no pipeline: these tests never let the background work run (the executor only records it)
        return new V7DraftRunner(pg.jdbc, null, null, new AuditService(pg.jdbc, new ObjectMapper()), new ObjectMapper(), pg.tx);
    }

    Map<String, Object> job() {
        Map<String, Object> job = new HashMap<>();
        job.put("notice_id", ids.get("notice").toString());
        job.put("matter_id", ids.get("matter").toString());
        job.put("tenant_id", tenant.toString());
        job.put("user_id", null);
        job.put("tone", "formal");
        job.put("format_profile", "full_submission");
        return job;
    }

    String status(UUID draftId) {
        return pg.inTenant(tenant, () -> pg.jdbc.queryForObject("SELECT status FROM drafts WHERE draft_id = :d",
                Map.of("d", draftId), String.class));
    }

    @Test
    void aSecondGenerateWhileOneIsGeneratingIs409AndNoSecondRunIsScheduled() {
        DraftRunExecutor recording = new DraftRunExecutor(scheduled::add);
        Map<String, Object> first = runner().start(job(), recording);
        assertEquals("generating", first.get("status"));
        assertEquals(1, scheduled.size());

        // a different runner instance (no shared memory): the database refuses the second row
        AppException e = assertThrows(AppException.class, () -> runner().start(job(), recording));
        assertEquals(409, e.getHttpStatus());
        assertEquals("draft_in_progress", e.getCode());
        assertEquals(first.get("draftId"), e.getDetails().get("draft_id"));
        assertEquals(1, scheduled.size(), "no second paid run was scheduled");
        assertEquals(1, pg.inTenant(tenant, () -> pg.jdbc.queryForObject(
                "SELECT COUNT(*)::int FROM drafts WHERE notice_id = :n", Map.of("n", ids.get("notice")), Integer.class)));
    }

    @Test
    void theDatabaseItselfRefusesASecondGeneratingRowForTheNotice() {
        runner().start(job(), new DraftRunExecutor(scheduled::add));
        assertThrows(org.springframework.dao.DuplicateKeyException.class, () -> pg.inTenant(tenant, () -> pg.jdbc.update("""
                INSERT INTO drafts (tenant_id, matter_id, version, status, notice_id, content, sections)
                VALUES (:t, :m, 99, 'generating', :n, '[]'::jsonb, '[]'::jsonb)""", Map.of("t", tenant, "m", ids.get("matter"), "n", ids.get("notice")))));
    }

    @Test
    void aRunOrphanedByARestartIsMarkedFailedAtStartupAndANewRunCanStart() {
        UUID draftId = UUID.fromString((String) runner().start(job(), new DraftRunExecutor(scheduled::add)).get("draftId"));
        assertEquals("generating", status(draftId));

        // the server restarts: the scheduled work is lost, the startup hook runs
        assertEquals(1, runner().failOrphanedRuns());
        assertEquals("failed", status(draftId));
        String reason = pg.inTenant(tenant, () -> pg.jdbc.queryForObject("SELECT failure_reason FROM drafts WHERE draft_id = :d",
                Map.of("d", draftId), String.class));
        assertEquals(V7DraftRunner.ORPHANED_REASON, reason);

        Map<String, Object> again = runner().start(job(), new DraftRunExecutor(scheduled::add));
        assertEquals("generating", again.get("status"));
        assertEquals(2, ((Number) again.get("version")).intValue());
    }

    @Test
    void aFailedRunKeepsItsReasonForTheWebsiteAfterAReload() {
        V7DraftRunner r = runner();
        r.addPreflightCheck(j -> "Synthetic pre-flight refusal.");
        AppException e = assertThrows(AppException.class, () -> r.start(job(), new DraftRunExecutor(scheduled::add)));
        assertEquals(422, e.getHttpStatus());
        UUID draftId = UUID.fromString((String) e.getDetails().get("draft_id"));
        Map<String, Object> row = pg.inTenant(tenant, () -> pg.jdbc.queryForMap(
                "SELECT status, failure_reason, cost_inr FROM drafts WHERE draft_id = :d", Map.of("d", draftId)));
        assertEquals("failed", row.get("status"));
        assertEquals("Synthetic pre-flight refusal.", row.get("failure_reason"));
        assertEquals(0, ((java.math.BigDecimal) row.get("cost_inr")).signum());
        assertTrue(scheduled.isEmpty());
    }
}
