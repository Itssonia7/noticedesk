package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.llm.LlmException;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.workflow.DraftPreflightChecks;
import com.noticedesk.api.workflow.DraftRunExecutor;
import com.noticedesk.api.workflow.V7DraftRunner;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Item: the v7 writers must not fall back to ANTHROPIC_MODEL. Every model a draft run could use is checked before the
 * first model call (set, and priced), and one message lists everything missing; the run fails at zero cost.
 */
class V7ModelPreflightTest {

    private static AppProperties anthropic() {
        AppProperties p = new AppProperties();
        p.getLlm().setProviderPrimary("anthropic");
        p.getLlm().getAnthropic().setApiKey("test-key-not-used");
        p.getLlm().getAnthropic().setModel("default-model-that-must-not-be-used");
        return p;
    }

    private static void price(AppProperties p, String model) {
        AppProperties.Pricing.ModelPrice price = new AppProperties.Pricing.ModelPrice();
        price.setInputPerMillion(1.0);
        price.setOutputPerMillion(5.0);
        p.getPricing().getModels().put(model, price);
    }

    @Test
    void everyEmptyModelIsListedInOneMessage() {
        AppProperties p = anthropic();
        String msg = V7ModelPreflight.message(p, new ApiUsageLogService(null, p));
        assertNotNull(msg);
        assertTrue(msg.contains("LLM_MODEL_MATCHING is empty"), msg);
        assertTrue(msg.contains("LLM_MODEL_PARTIAL_DRAFTING is empty"), msg);
        assertTrue(msg.contains("LLM_MODEL_NEW_ISSUE is empty"), msg);
        assertFalse(msg.contains("LLM_MODEL_HIGH_STAKES"), "high-stakes is off by default: " + msg);
        assertTrue(msg.contains("No model call was made (cost INR 0)"), msg);
        assertFalse(msg.contains("default-model-that-must-not-be-used"), "never the ANTHROPIC_MODEL fall-back");
    }

    @Test
    void anUnpricedModelIsListedAndAPricedCompleteSetPasses() {
        AppProperties p = anthropic();
        p.getLlm().setModelMatching("m-match");
        p.getLlm().setModelPartialDrafting("m-partial");
        p.getLlm().setModelNewIssue("m-new");
        price(p, "m-match");
        price(p, "m-partial");
        String msg = V7ModelPreflight.message(p, new ApiUsageLogService(null, p));
        assertNotNull(msg);
        assertTrue(msg.contains("LLM_MODEL_NEW_ISSUE = m-new has no price"), msg);
        assertFalse(msg.contains("LLM_MODEL_MATCHING"), msg);

        price(p, "m-new");
        assertNull(V7ModelPreflight.message(p, new ApiUsageLogService(null, p)));
    }

    @Test
    void theHighStakesWriterIsCheckedOnlyWhenHighStakesIsOn() {
        AppProperties p = anthropic();
        p.getLlm().setModelMatching("m");
        p.getLlm().setModelPartialDrafting("m");
        p.getLlm().setModelNewIssue("m");
        price(p, "m");
        assertNull(V7ModelPreflight.message(p, new ApiUsageLogService(null, p)));
        p.getDrafting().getHighStakes().setSection74(true);
        String msg = V7ModelPreflight.message(p, new ApiUsageLogService(null, p));
        assertNotNull(msg);
        assertTrue(msg.contains("LLM_MODEL_HIGH_STAKES is empty"), msg);
    }

    @Test
    void theStubProviderNeedsNoModels() {
        AppProperties p = new AppProperties();
        p.getLlm().setProviderPrimary("stub");
        assertNull(V7ModelPreflight.message(p, new ApiUsageLogService(null, p)));
    }

    @Test
    void theFactoryRefusesAWriterWithNoModelInsteadOfFallingBack() {
        AppProperties p = anthropic();
        LlmFactory f = new LlmFactory(p);
        for (String[] agentAndSetting : List.of(new String[]{"new_issue", "LLM_MODEL_NEW_ISSUE"},
                new String[]{"partial_drafting", "LLM_MODEL_PARTIAL_DRAFTING"},
                new String[]{"high_stakes", "LLM_MODEL_HIGH_STAKES"},
                new String[]{"matching", "LLM_MODEL_MATCHING"})) {
            LlmException e = assertThrows(LlmException.class, () -> f.getLlmForAgent(agentAndSetting[0]));
            assertTrue(e.getMessage().contains(agentAndSetting[1]), e.getMessage());
        }
    }

    @Test
    void theDraftRunFailsAtZeroCostBeforeAnyModelCall() {
        AppProperties props = V7DraftRunPrivacyTest.props();
        props.getLlm().setModelNewIssue("");
        props.getLlm().setModelPartialDrafting("");
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForObject(contains("MAX(version)"), anyMap(), eq(Integer.class))).thenReturn(0);
        UUID draft = UUID.randomUUID();
        when(jdbc.queryForObject(contains("INSERT INTO drafts"), anyMap(), eq(UUID.class))).thenReturn(draft);
        LlmFactory models = mock(LlmFactory.class);
        V7DraftRunner runner = new V7DraftRunner(jdbc, V7DraftRunPrivacyTest.service(props, models), new DraftCheckService(null),
                mock(AuditService.class), new ObjectMapper(), null);
        new DraftPreflightChecksProbe(runner, props).register();

        Map<String, Object> job = new HashMap<>();
        job.put("notice_id", UUID.randomUUID().toString());
        job.put("matter_id", UUID.randomUUID().toString());
        job.put("tenant_id", UUID.randomUUID().toString());
        job.put("user_id", null);
        AppException e = assertThrows(AppException.class,
                () -> runner.start(job, new DraftRunExecutor(r -> fail("nothing may be scheduled"))));
        assertEquals(422, e.getHttpStatus());
        assertTrue(e.getMessage().contains("LLM_MODEL_NEW_ISSUE is empty"), e.getMessage());
        assertTrue(e.getMessage().contains("LLM_MODEL_PARTIAL_DRAFTING is empty"), e.getMessage());
        verifyNoInteractions(models);
    }

    /** Registers the production pre-flight checks on a hand-built runner. */
    static final class DraftPreflightChecksProbe {
        private final DraftPreflightChecks checks;

        DraftPreflightChecksProbe(V7DraftRunner runner, AppProperties props) {
            this.checks = new DraftPreflightChecks(runner, props, new ApiUsageLogService(null, props));
        }

        void register() {
            try {
                var m = DraftPreflightChecks.class.getDeclaredMethod("register");
                m.setAccessible(true);
                m.invoke(checks);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
