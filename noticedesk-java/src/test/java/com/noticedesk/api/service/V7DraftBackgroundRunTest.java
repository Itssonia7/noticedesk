package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.llm.DraftRunContext;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmProvider;
import com.noticedesk.api.service.llm.LlmResponse;
import com.noticedesk.api.service.llm.PrivacyGuardedLlmProvider;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.service.privacy.AnonymisationMap;
import com.noticedesk.api.service.privacy.KnownIdentifiers;
import com.noticedesk.api.workflow.DraftRunExecutor;
import com.noticedesk.api.workflow.V7DraftRunner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The website's draft run in the background ({@link V7DraftRunner#start} on a {@link DraftRunExecutor}): the POST
 * returns at once with status generating, the run continues on another thread with the caller's tenant, the central
 * privacy guard wraps every model call there, a call with no privacy scope is refused there, and the per-draft cost
 * cap still stops the run. Fake model client, mocked database, synthetic notice only.
 */
class V7DraftBackgroundRunTest {

    private static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    private static final String USER = "00000000-0000-4000-8000-0000000000a1";
    private static final UUID NOTICE = UUID.fromString("00000000-0000-4000-8000-0000000000f1");
    private static final UUID MATTER = UUID.fromString("00000000-0000-4000-8000-0000000000d1");
    private static final UUID DRAFT = UUID.fromString("00000000-0000-4000-8000-0000000000b1");

    private final ExecutorService pool = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-draft-run"));

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
        TenantContextHolder.clear();
    }

    /** What a model call saw on the thread it ran on. */
    record CallSeen(String thread, boolean guarded, boolean privacyScope, boolean strictThread, String tenant) {}

    /** Canned answers per agent; records, for every call, the provider the factory's guard handed out. */
    static final class RecordingModels extends LlmFactory {
        final List<CallSeen> calls = Collections.synchronizedList(new ArrayList<>());
        final Map<String, String> answers;

        RecordingModels(AppProperties props, Map<String, String> answers) {
            super(props);
            this.answers = answers;
        }

        @Override
        public LlmProvider getLlmForAgent(String agentName) {
            LlmProvider canned = new LlmProvider() {
                public String getName() { return "fake"; }
                public String getModel() { return "fake-model"; }
                public LlmResponse generateText(String system, String user, int maxOutputTokens, double temperature) {
                    String a = answers.get(agentName);
                    if (a == null) throw new IllegalStateException("no canned answer for agent " + agentName);
                    return new LlmResponse(a, "fake-model", "fake", 1000, 200, "end_turn", 0, 0, null);
                }
            };
            LlmProvider guarded = LlmFactory.guarded(canned);
            DraftRunContext ctx = DraftRunContext.current();
            calls.add(new CallSeen(Thread.currentThread().getName(), guarded instanceof PrivacyGuardedLlmProvider,
                    ctx != null && ctx.privacy() != null, LlmFactory.onPrivacyStrictThread(), TenantContextHolder.getTenantId()));
            return guarded;
        }
    }

    private static NamedParameterJdbcTemplate db() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForObject(contains("MAX(version)"), anyMap(), eq(Integer.class))).thenReturn(0);
        when(jdbc.queryForObject(contains("INSERT INTO drafts"), anyMap(), eq(UUID.class))).thenReturn(DRAFT);
        Map<String, Object> row = new HashMap<>();
        row.put("notice_id", NOTICE);
        row.put("matter_id", MATTER);
        row.put("document_type", "scn_73");
        row.put("financial_year", "2019-20");
        row.put("legal_name", "Zeta Alloys Private Limited");
        row.put("pan", V7DraftRunPrivacyTest.TAXPAYER_PAN);
        row.put("identifier_value", V7DraftRunPrivacyTest.TAXPAYER_GSTIN);
        row.put("registration_type", "GSTIN");
        row.put("inbox_text", V7DraftRunPrivacyTest.syntheticNotice());
        when(jdbc.queryForList(contains("FROM notices n"), anyMap())).thenReturn(List.of(row));
        when(jdbc.update(anyString(), anyMap())).thenReturn(1);
        return jdbc;
    }

    private static Map<String, Object> job() {
        Map<String, Object> job = new HashMap<>();
        job.put("notice_id", NOTICE.toString());
        job.put("matter_id", MATTER.toString());
        job.put("tenant_id", TENANT);
        job.put("user_id", USER);
        job.put("tone", "formal");
        job.put("format_profile", "full_submission");
        return job;
    }

    private static RecordingModels models(AppProperties props) {
        return new RecordingModels(props, Map.of("matching", V7DraftRunPrivacyTest.MATCHING_JSON,
                "new_issue", V7DraftRunPrivacyTest.NEW_ISSUE_JSON, "partial_drafting", "{\"variables\": {}}",
                "shortlist", "{\"card_ids\": [\"CARD-900\"]}"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> updates(NamedParameterJdbcTemplate jdbc, String sqlPart) {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
        verify(jdbc, atLeast(0)).update(sql.capture(), params.capture());
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < sql.getAllValues().size(); i++) {
            if (sql.getAllValues().get(i).contains(sqlPart)) out.add(params.getAllValues().get(i));
        }
        return out;
    }

    private void awaitBackground() throws InterruptedException {
        pool.shutdown();
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS), "the background run finished");
    }

    @Test
    void startAnswersGeneratingAndTheRunCompletesOnTheBackgroundThreadUnderThePrivacyGuard() throws Exception {
        AppProperties props = V7DraftRunPrivacyTest.props();
        RecordingModels models = models(props);
        NamedParameterJdbcTemplate jdbc = db();
        V7DraftRunner runner = new V7DraftRunner(jdbc, V7DraftRunPrivacyTest.service(props, models), new DraftCheckService(null),
                mock(AuditService.class), new ObjectMapper(), null);

        TenantContextHolder.set(new AuthClaims(USER, TENANT, "partner@example.test", "partner"));
        Map<String, Object> started = runner.start(job(), new DraftRunExecutor(pool));
        assertEquals("generating", started.get("status"));
        assertEquals(DRAFT.toString(), started.get("draftId"));
        awaitBackground();

        assertEquals(1, updates(jdbc, "SET status = 'draft'").size(), "the background run stored the complete draft");
        assertTrue(updates(jdbc, "status = 'failed'").isEmpty());
        assertFalse(models.calls.isEmpty(), "the run made its model calls");
        for (CallSeen c : models.calls) {
            assertEquals("test-draft-run", c.thread(), "every model call ran on the background thread");
            assertTrue(c.guarded(), "the central privacy guard wraps every model call on the background thread");
            assertTrue(c.privacyScope(), "the run's anonymisation scope is open on the background thread");
            assertTrue(c.strictThread(), "the background thread is privacy-strict");
            assertEquals(TENANT, c.tenant(), "the caller's tenant is carried to the background thread");
        }
    }

    @Test
    void aModelCallWithNoPrivacyScopeIsRefusedOnTheBackgroundThread() throws Exception {
        LlmProvider sendsSomewhere = new LlmProvider() {
            public String getName() { return "anthropic"; }
            public String getModel() { return "fake-model"; }
            public LlmResponse generateText(String system, String user, int maxOutputTokens, double temperature) {
                return new LlmResponse("{}", "fake-model", "fake", 1, 1);
            }
        };
        AtomicReference<Throwable> unscoped = new AtomicReference<>();
        AtomicReference<Throwable> leaked = new AtomicReference<>();
        AtomicReference<String> clean = new AtomicReference<>();
        AtomicReference<String> tenantSeen = new AtomicReference<>();
        new DraftRunExecutor(pool).submit(new AuthClaims(USER, TENANT, null), () -> {
            tenantSeen.set(TenantContextHolder.getTenantId());
            try {
                LlmFactory.guarded(sendsSomewhere).generateText("system", "user text", 10, 0);
            } catch (Throwable t) {
                unscoped.set(t);
            }
            KnownIdentifiers known = new KnownIdentifiers().add(AnonymisationMap.KIND_GSTIN, V7DraftRunPrivacyTest.TAXPAYER_GSTIN);
            V7DraftPipelineService.PreparedNotice n = V7DraftPipelineService.prepare(V7DraftRunPrivacyTest.syntheticNotice(), known);
            try (DraftRunContext ignored = DraftRunContext.openPrivacyScope(UUID.fromString(TENANT), n.privacy())) {
                LlmProvider p = LlmFactory.guarded(sendsSomewhere);
                try {
                    p.generateText("system", "GSTIN " + V7DraftRunPrivacyTest.TAXPAYER_GSTIN, 10, 0);
                } catch (Throwable t) {
                    leaked.set(t);
                }
                clean.set(p.generateText("system", "an anonymised prompt", 10, 0).content());
            }
        });
        awaitBackground();

        assertEquals(TENANT, tenantSeen.get());
        assertInstanceOf(PrivacyGuardedLlmProvider.PromptPrivacyException.class, unscoped.get(),
                "a call with no privacy scope is refused on the background draft thread");
        assertTrue(unscoped.get().getMessage().contains("no call was made"));
        assertInstanceOf(PrivacyGuardedLlmProvider.PromptPrivacyException.class, leaked.get(),
                "inside the scope, a prompt with a real identifier is refused");
        assertEquals("{}", clean.get(), "inside the scope, an anonymised prompt goes through");

        // the same unscoped call on an ordinary thread (no website request, not the draft executor) is not refused:
        // the refusal above comes from the executor's privacy-strict mark
        assertFalse(LlmFactory.onPrivacyStrictThread());
        assertEquals("{}", LlmFactory.guarded(sendsSomewhere).generateText("s", "u", 1, 0).content());
    }

    @Test
    void thePerDraftCostCapStillStopsTheBackgroundRunWithTheReasonOnTheRow() throws Exception {
        AppProperties props = V7DraftRunPrivacyTest.props();
        props.getDrafting().setMaxCostInrPerDraft(0.0001);
        NamedParameterJdbcTemplate jdbc = db();
        V7DraftRunner runner = new V7DraftRunner(jdbc, V7DraftRunPrivacyTest.service(props, models(props)),
                new DraftCheckService(null), mock(AuditService.class), new ObjectMapper(), null);

        Map<String, Object> started = runner.start(job(), new DraftRunExecutor(pool));
        assertEquals("generating", started.get("status"));
        awaitBackground();

        List<Map<String, Object>> failed = updates(jdbc, "status = 'failed'");
        assertEquals(1, failed.size());
        String reason = String.valueOf(failed.get(0).get("reason"));
        assertTrue(reason.contains("per-draft cost cap"), reason);
        assertTrue(reason.contains("refused call: "), "names the call: " + reason);
        assertTrue(reason.contains("Spent so far: INR "), "says what was spent: " + reason);
        assertTrue(reason.matches("(?s).*of the INR 0\\.00010* cap.*"), "names the cap: " + reason);
        assertTrue(updates(jdbc, "SET status = 'draft'").isEmpty());
    }

    @Test
    void aPreflightProblemFailsTheRowAtZeroCostBeforeAnythingIsScheduled() {
        NamedParameterJdbcTemplate jdbc = db();
        AppProperties props = V7DraftRunPrivacyTest.props();
        RecordingModels models = models(props);
        V7DraftRunner runner = new V7DraftRunner(jdbc, V7DraftRunPrivacyTest.service(props, models), new DraftCheckService(null),
                mock(AuditService.class), new ObjectMapper(), null);
        runner.addPreflightCheck(j -> "Synthetic pre-flight problem.");
        DraftRunExecutor never = new DraftRunExecutor(r -> fail("nothing may be scheduled"));

        AppException e = assertThrows(AppException.class, () -> runner.start(job(), never));
        assertEquals(422, e.getHttpStatus());
        assertEquals("Synthetic pre-flight problem.", e.getMessage());
        List<Map<String, Object>> failed = updates(jdbc, "status = 'failed'");
        assertEquals(1, failed.size());
        assertEquals(java.math.BigDecimal.ZERO, failed.get(0).get("cost"));
        assertTrue(models.calls.isEmpty(), "no model call");
    }
}
