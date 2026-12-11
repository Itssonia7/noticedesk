package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.DraftingAgent.DraftSection;
import com.noticedesk.api.agent.IssueMatchingAgent;
import com.noticedesk.api.agent.ShortlistTitleAgent;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.service.findings.DraftFindings;
import com.noticedesk.api.service.findings.FindingSeverity;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmProvider;
import com.noticedesk.api.service.llm.LlmResponse;
import com.noticedesk.api.service.matching.CatalogueService;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.service.matching.ReplyAssemblyService;
import com.noticedesk.api.service.matching.TemplateFillService;
import com.noticedesk.api.testsupport.SyntheticS73Notice;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Guardrail 4 (phase A3): the matching log of a run, with the real matcher and title pass on fake models (no paid call)
 * and a priced usage service. Synthetic catalogue: five cards carry the label the synthetic Section 73 notice cites
 * ("Section 16(2)(aa)"), three a label it does not ("Rule 86B"). The title pass names NDK-503 (the labels picked it too:
 * kept) and NDK-507 (the labels did not: added).
 */
class MatchingLogTest {

    private static final String MODEL = "claude-sonnet-5-5";
    private static final String TITLES = "{\"card_ids\": [\"NDK-503\", \"NDK-507\"]}";
    private static final String MATCH = """
            {"notice": {}, "issues": [
              {"issue_no": 1, "status": "full", "card_id": "NDK-507", "alternates": ["NDK-501"], "why": "w", "notice_paras": ["2"],
               "facts": {"period": "2021-22", "amount": "444520"}},
              {"issue_no": 2, "status": "partial", "card_id": "NDK-502", "alternates": [], "why": "w", "notice_paras": ["3"],
               "facts": {"period": "2021-22", "amount": "186300"}}],
             "para_map": {}}
            """;

    private static AppProperties props() {
        AppProperties p = new AppProperties();
        p.getLlm().setProviderPrimary("anthropic");
        p.getLlm().setModelMatching(MODEL);
        AppProperties.Pricing.ModelPrice price = new AppProperties.Pricing.ModelPrice();
        price.setInputPerMillion(3.0);
        price.setOutputPerMillion(15.0);
        price.setCacheReadPerMillion(0.3);
        price.setCacheWritePerMillion(3.75);
        p.getPricing().getModels().put(MODEL, price);
        return p;
    }

    private static List<IssueCard> catalogue() {
        List<IssueCard> cards = new ArrayList<>();
        for (int i = 501; i <= 505; i++) cards.add(card("NDK-" + i, "Section 16(2)(aa)"));
        for (int i = 506; i <= 508; i++) cards.add(card("NDK-" + i, "Rule 86B"));
        return cards;
    }

    private static IssueCard card(String id, String keyword) {
        return new IssueCard(id, 1, "Title " + id, "Summary", List.of(), null, null, List.of(), List.of(keyword), List.of(), null,
                "active", null, null, null);
    }

    /** The pipeline with the real matcher (and title pass) answering {@code matchingAnswers} in turn. */
    private static V7DraftingPipelineService pipeline(String... matchingAnswers) {
        AppProperties props = props();
        ApiUsageLogService usage = new ApiUsageLogService(null, props);
        CatalogueService catalogue = mock(CatalogueService.class);
        when(catalogue.getActiveCards()).thenReturn(catalogue());
        when(catalogue.renderCatalogueCompactText(any())).thenReturn("Catalogue Text");
        when(catalogue.renderShortlistText(any(), any())).thenReturn("Shortlist Text");
        when(catalogue.getCatalogueHash(any())).thenReturn("hash");
        LlmProvider titles = mock(LlmProvider.class);
        when(titles.generateWithEffort(any(), any(), any(), anyInt(), any(), anyBoolean()))
                .thenReturn(new LlmResponse(TITLES, MODEL, "anthropic", 300, 40, "end_turn", 0, 0));
        LlmProvider matcher = mock(LlmProvider.class);
        LlmResponse first = new LlmResponse(matchingAnswers[0], MODEL, "anthropic", 1000, 200, "end_turn", 0, 500);
        LlmResponse[] rest = new LlmResponse[matchingAnswers.length - 1];
        for (int i = 1; i < matchingAnswers.length; i++) rest[i - 1] = new LlmResponse(matchingAnswers[i], MODEL, "anthropic", 1100, 210, "end_turn", 0, 500);
        when(matcher.generateWithEffort(any(), any(), any(), anyInt(), any(), anyBoolean())).thenReturn(first, rest);
        LlmFactory factory = mock(LlmFactory.class);
        when(factory.getLlmForAgent("matching")).thenReturn(matcher);
        when(factory.getLlmForAgent(AppProperties.Llm.SHORTLIST)).thenReturn(titles);
        ObjectMapper om = new ObjectMapper();
        IssueMatchingAgent agent = new IssueMatchingAgent(factory, catalogue, usage, props, null, om);
        agent.setShortlistTitleAgent(new ShortlistTitleAgent(props, om, usage, factory));
        return new V7DraftingPipelineService(agent, null, om, new TemplateFillService(null, null, om), new ReplyAssemblyService(null, null, om),
                new DraftCheckService(null));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> card(Map<String, Object> log, String id) {
        List<Map<String, Object>> cards = (List<Map<String, Object>>) ((Map<String, Object>) log.get("shortlist")).get("cards");
        return cards.stream().filter(c -> id.equals(c.get("card_id"))).findFirst().orElseThrow();
    }

    private static BigDecimal inr(double usdPerMillion, int tokens) {
        return BigDecimal.valueOf(tokens).multiply(BigDecimal.valueOf(usdPerMillion)).divide(new BigDecimal("1000000"), 6, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(88.0)).setScale(4, RoundingMode.HALF_UP);
    }

    private static String note(DraftingPipelineResult r) {
        return r.draft().sections().stream().filter(s -> s.num() == 13).map(DraftSection::bodyHtml).findFirst().orElse("");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theLogHoldsTheShortlistAsShown_theCallsWithCosts_andTheRankOfEachChosenCard() {
        DraftingPipelineResult r = pipeline(MATCH).runPipeline(SyntheticS73Notice.input());
        Map<String, Object> log = r.matchingLog();
        assertNotNull(log);

        // the shortlist as shown: the five label cards and the title pass's NDK-507, ranked by label score
        Map<String, Object> sl = (Map<String, Object>) log.get("shortlist");
        assertEquals("shortlist", sl.get("shown"));
        assertEquals(6, ((List<?>) sl.get("cards")).size());
        assertEquals("kept", card(log, "NDK-503").get("title_pass"));
        assertEquals("added", card(log, "NDK-507").get("title_pass"));
        assertEquals("not named", card(log, "NDK-501").get("title_pass"));
        assertEquals(1, card(log, "NDK-501").get("rank"), "equal scores keep the shortlist order");
        assertEquals(6, card(log, "NDK-507").get("rank"));
        assertEquals(0.0, card(log, "NDK-507").get("label_score"));
        assertTrue((Double) card(log, "NDK-501").get("label_score") > 0);
        Map<String, Object> cutoffs = (Map<String, Object>) sl.get("cutoffs");
        assertEquals(0.5, cutoffs.get("relative_cutoff_with_ai"));
        assertEquals(12, cutoffs.get("min_cards_with_ai"));
        assertEquals(true, cutoffs.get("ai_titles"));

        // the two calls, each with model, tokens, max_tokens, effort, retry, duration and the INR split
        Map<String, Object> calls = (Map<String, Object>) log.get("calls");
        Map<String, Object> title = (Map<String, Object>) calls.get("title_pass");
        assertEquals(MODEL, title.get("model"));
        assertEquals(300, title.get("input_tokens"));
        assertEquals(40, title.get("output_tokens"));
        assertEquals(false, title.get("retried"));
        assertNull(title.get("reasoning_tokens"), "the provider does not report thinking tokens separately");
        Map<String, Object> m = (Map<String, Object>) calls.get("matching");
        assertEquals(1, m.get("calls"));
        assertEquals(1000, m.get("input_tokens"));
        assertEquals(200, m.get("output_tokens"));
        assertEquals(500, m.get("cache_read_tokens"));
        assertEquals(props().maxTokensForAgent("matching", false), m.get("max_tokens"));
        assertTrue(((Number) m.get("duration_ms")).longValue() >= 0);
        Map<String, Object> cost = (Map<String, Object>) m.get("cost_inr");
        assertEquals(inr(3.0, 1000), cost.get("input"));
        assertEquals(inr(15.0, 200), cost.get("output"));
        assertEquals(inr(0.3, 500), cost.get("cache"));
        assertEquals(inr(3.0, 1000).add(inr(15.0, 200)).add(inr(0.3, 500)), cost.get("total"));

        // per issue: the chosen card's rank and score, the alternates', and whether it was the top-scored one
        List<Map<String, Object>> issues = (List<Map<String, Object>>) log.get("issues");
        assertEquals(6, ((Map<String, Object>) issues.get(0).get("chosen")).get("rank"));
        assertEquals(1, ((Map<String, Object>) ((List<?>) issues.get(0).get("alternates")).get(0)).get("rank"));
        assertEquals(false, issues.get(0).get("chosen_top_scored"));
        assertEquals(true, issues.get(1).get("chosen_top_scored"));
        Map<String, Object> summary = (Map<String, Object>) log.get("summary");
        assertEquals(2, summary.get("matched_issues"));
        assertEquals(1, summary.get("chosen_top_scored"));

        // the partner note's two lines
        BigDecimal total = ((BigDecimal) summary.get("cost_total_inr"));
        assertTrue(note(r).contains("Matching cost: Rs " + total.toPlainString() + " (input Rs "), note(r));
        assertTrue(note(r).contains("Chosen entry was the top-scored one for 1 of 2 matched issues."), note(r));

        // ids and numbers only
        String json = log.toString();
        for (String s : List.of("Yamuna", "07BBBCC5678B1Z2", "Excess ITC", "NOTICEE COMPANY")) assertFalse(json.contains(s), s);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aMatchingRetryIsRecorded() {
        DraftingPipelineResult r = pipeline("not json at all", MATCH).runPipeline(SyntheticS73Notice.input());
        Map<String, Object> m = (Map<String, Object>) ((Map<String, Object>) r.matchingLog().get("calls")).get("matching");
        assertEquals(2, m.get("calls"));
        assertEquals(true, m.get("retried"));
        assertEquals(2100, m.get("input_tokens"));
    }

    @Test
    void noMeasurements_isAWarning_neverAFailedDraft() {
        IssueMatchingAgent matcher = mock(IssueMatchingAgent.class);
        when(matcher.matchNoticeWithOcrText(anyString(), anyString(), any(), any(), any()))
                .thenReturn(SyntheticS73Notice.matching(SyntheticS73Notice.issues(), SyntheticS73Notice.TAX_TOTAL));
        ObjectMapper om = new ObjectMapper();
        DraftingPipelineResult r = new V7DraftingPipelineService(matcher, null, om, new TemplateFillService(null, null, om),
                new ReplyAssemblyService(null, null, om), new DraftCheckService(null)).runPipeline(SyntheticS73Notice.input());
        assertEquals(15, r.draft().sections().size(), "the draft is complete");
        assertNull(r.matchingLog());
        DraftCheckResult w = r.checkResults().stream().filter(c -> V7DraftingPipelineService.CHECK_MATCHING_LOG.equals(c.checkName()))
                .findFirst().orElseThrow();
        assertEquals(FindingSeverity.WARNING, DraftFindings.fromChecks(List.of(w)).get(0).severity());
    }

    @Test
    void aStoreFailureIsReturned_neverThrown() {
        var jdbc = mock(org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate.class);
        when(jdbc.getJdbcTemplate()).thenReturn(mock(org.springframework.jdbc.core.JdbcTemplate.class));
        when(jdbc.update(anyString(), anyMap())).thenThrow(new IllegalStateException("database unavailable"));
        String why = MatchingLogStore.saveInSavepoint(jdbc, new ObjectMapper(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                Map.of("shortlist", Map.of(), "summary", Map.of("cost_total_inr", new BigDecimal("1.5"))));
        assertEquals("database unavailable", why);
    }
}
