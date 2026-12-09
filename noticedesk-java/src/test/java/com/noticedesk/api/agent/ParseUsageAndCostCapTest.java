package com.noticedesk.api.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.IdentityService;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.llm.CostCapExceededException;
import com.noticedesk.api.service.llm.DraftRunGuard;
import com.noticedesk.api.service.llm.LlmFatalException;
import com.noticedesk.api.service.llm.NoticeCallBudget;
import com.noticedesk.api.testsupport.CapturingLlmFactory;
import com.noticedesk.api.testsupport.TestAppProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Item 6: the per-draft cap defaults to INR 60 and a refusal names the call, the amount spent so far and the cap; the
 * upload-time parse call is written to api_usage_logs with its cost and has its own small cap.
 */
class ParseUsageAndCostCapTest {

    private static AppProperties priced() {
        AppProperties p = CapturingLlmFactory.props();
        AppProperties.Pricing.ModelPrice price = new AppProperties.Pricing.ModelPrice();
        price.setInputPerMillion(1.0);
        price.setOutputPerMillion(5.0);
        p.getPricing().getModels().put("fake-model", price);
        return p;
    }

    @Test
    void theDefaultCapIs60() {
        assertEquals(0, new BigDecimal("60").compareTo(DraftRunGuard.fromProperties(TestAppProperties.fromApplicationYml()).maxCostInr()));
        assertEquals(5.0, TestAppProperties.fromApplicationYml().getDocumentParsing().getMaxCostInr());
    }

    @Test
    void aRefusalNamesTheCallTheSpendSoFarAndTheCap() {
        AppProperties p = priced();
        NoticeCallBudget budget = new DraftRunGuard(new BigDecimal("0.01"), 2).budget(p, new ApiUsageLogService(null, p));
        CostCapExceededException e = assertThrows(CostCapExceededException.class,
                () -> budget.refusalReason("new_issue", "fake-model", 4000, 6000));
        String m = e.getMessage();
        assertTrue(m.contains("refused call: new-issue writer"), m);
        assertTrue(m.contains("spent INR 0"), m);
        assertTrue(m.contains("cap of INR 0.01"), m);
        assertTrue(m.contains("up to 6000 output tokens"), m);
    }

    @Test
    void theParseCallIsWrittenToTheUsageLogWithItsCost() {
        AppProperties p = priced();
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        ApiUsageLogService usage = new ApiUsageLogService(jdbc, p);
        List<ApiUsageLogService.UsageCall> calls = new ArrayList<>();
        usage.addCallListener(calls::add);
        CapturingLlmFactory models = new CapturingLlmFactory(p, DocumentParsingPrivacyTest::echo);
        DocumentParsingAgent agent = new DocumentParsingAgent(models, new IdentityService(Mockito.mock(NamedParameterJdbcTemplate.class)),
                p, new ObjectMapper());
        agent.setUsage(usage);
        UUID tenant = UUID.randomUUID();

        agent.parseDocument(DocumentParsingPrivacyTest.input(), tenant);

        assertEquals(1, calls.size());
        assertEquals(DocumentParsingAgent.USAGE_STEP, calls.get(0).step());
        assertTrue(calls.get(0).costInr().signum() > 0, "the parse call has a cost");
        ArgumentCaptor<MapSqlParameterSource> row = ArgumentCaptor.forClass(MapSqlParameterSource.class);
        verify(jdbc).update(contains("INSERT INTO api_usage_logs"), row.capture());
        assertEquals("document_parsing", row.getValue().getValue("step"));
        assertEquals(tenant.toString(), row.getValue().getValue("tenantId"));
        assertTrue(((BigDecimal) row.getValue().getValue("costInr")).signum() > 0);
    }

    @Test
    void theParseCallHasItsOwnCapAndIsNotMadePastIt() {
        AppProperties p = priced();
        p.getDocumentParsing().setMaxCostInr(0.0001);
        CapturingLlmFactory models = new CapturingLlmFactory(p, DocumentParsingPrivacyTest::echo);
        DocumentParsingAgent agent = new DocumentParsingAgent(models, new IdentityService(Mockito.mock(NamedParameterJdbcTemplate.class)),
                p, new ObjectMapper());
        agent.setUsage(new ApiUsageLogService(null, p));
        LlmFatalException e = assertThrows(LlmFatalException.class, () -> agent.parseDocument(DocumentParsingPrivacyTest.input()));
        assertTrue(e.getMessage().contains("DOCUMENT_PARSING_MAX_COST_INR"), e.getMessage());
        assertTrue(e.getMessage().contains("refused call: document parsing"), e.getMessage());
        assertTrue(models.sent.isEmpty(), "no call was made");
    }
}
