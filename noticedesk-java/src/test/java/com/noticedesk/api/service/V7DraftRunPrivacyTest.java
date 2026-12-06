package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.model.matching.StageTemplate;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmProvider;
import com.noticedesk.api.service.llm.LlmResponse;
import com.noticedesk.api.service.matching.CatalogueService;
import com.noticedesk.api.service.privacy.AnonymisationMap;
import com.noticedesk.api.service.privacy.KnownIdentifiers;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The website's v7 draft run end to end with the production wiring ({@link V7PipelineWiring}) and the real agents,
 * on a synthetic notice (fictional party "ZETA ALLOYS", allow-listed placeholder GSTINs, a fictional officer). The
 * model client is a fake that records every outgoing prompt (system prompt, cached prefix and user prompt) and
 * answers each agent with canned JSON. No network, no database, no paid call.
 */
class V7DraftRunPrivacyTest {

    static final String TAXPAYER_GSTIN = "27ZZZZZ9999Z1Z9";
    static final String TAXPAYER_PAN = "ZZZZZ9999Z";
    static final String SUPPLIER_GSTIN = "24YYYYY8888Y1Z8";
    static final String OFFICER = "Suresh Narayan Iyer";

    /** A synthetic Section 73 notice, longer than the old 10,000-character cut so the whole text must arrive. */
    static String syntheticNotice() {
        StringBuilder sb = new StringBuilder(String.join("\n", List.of(
                "FORM GST DRC-01",
                "Reference No.: ZD270326001234X   Dated: 24.05.2024",
                "To,",
                "M/s ZETA ALLOYS PRIVATE LIMITED",
                "Plot No. 12, MIDC Industrial Area, Andheri (East),",
                "Mumbai, Maharashtra - 400093",
                "GSTIN: " + TAXPAYER_GSTIN,
                "Sub: Show cause notice under Section 73 of the CGST Act, 2017 for FY 2019-20",
                "1. M/s Zeta Alloys Private Limited has availed ITC of Rs. 10,000 on hire charges from",
                "M/s Alpha Traders, GSTIN " + SUPPLIER_GSTIN + ", which is proposed to be denied under Section 17(5).",
                "2. The taxpayer is directed to show cause why the amount should not be recovered with interest.")));
        sb.append('\n');
        for (int i = 3; sb.length() < 12_000; i++) {
            sb.append(i).append(". The proper officer has examined the returns filed for the period and the ")
              .append("reconciliation statement; the tax, interest and penalty are computed in the annexure.\n");
        }
        sb.append("LAST PARAGRAPH MARKER: the reply is due within thirty days.\n");
        sb.append("(").append(OFFICER).append(")\nAssistant Commissioner of State Tax\nMumbai\n");
        return sb.toString();
    }

    static KnownIdentifiers known() {
        return new KnownIdentifiers()
                .add(AnonymisationMap.KIND_TAXPAYER_NAME, "Zeta Alloys Private Limited")
                .add(AnonymisationMap.KIND_PAN, TAXPAYER_PAN)
                .add(AnonymisationMap.KIND_GSTIN, TAXPAYER_GSTIN);
    }

    /** Every seeded identifier, lower-cased: none may reach a model. */
    static final List<String> SEEDED = List.of("zeta", TAXPAYER_GSTIN.toLowerCase(Locale.ROOT), TAXPAYER_PAN.toLowerCase(Locale.ROOT),
            SUPPLIER_GSTIN.toLowerCase(Locale.ROOT), "alpha traders", "plot no. 12", "midc industrial", "400093",
            "suresh", "narayan iyer");

    static final String MATCHING_JSON = """
            {"notice": {"notice_number": null, "din": null, "issue_date": "24-05-2024", "reply_due_date": null,
              "financial_year": "2019-20", "tax_period": "2019-20", "total_demand_amount": 10000,
              "authority": "Assistant Commissioner of State Tax"},
             "issues": [{"issue_no": 1, "status": "none", "card_ids": [],
               "why": "ITC on hire charges denied under Section 17(5); no card covers it.",
               "not_this_if_checked": [], "facts": {"period": "2019-20", "amount": 10000, "legal_section": "Section 17(5)"},
               "notice_paras": ["1"], "flags": []}],
             "para_map": {"1": [1], "2": [1]},
             "missing_or_doubtful": [],
             "defect_checks": []}
            """;

    static final String NEW_ISSUE_JSON = """
            {"section04_html": "<p>NOTICEE COMPANY PRIVATE LIMITED (GSTIN 27AAAAA0001A1Z1) used the hired vehicles in the course of business; Section 17(5) does not bar the credit.</p>",
             "section05_html": "<ol><li>Para 1: Denied.</li><li>Para 2: Denied.</li></ol>",
             "section06_html": "<p>The conditions of Section 16(2) are met.</p>",
             "citations": [], "strength_note": "Moderate.", "documents": ["Hire agreements"],
             "summary_line": "Credit on hire charges is not blocked."}
            """;

    /** Fake model client: records every outgoing text, answers each agent, goes through the production privacy guard. */
    static final class FakeModels extends LlmFactory {
        final List<String> prompts = new ArrayList<>();
        final List<String> agents = new ArrayList<>();
        final Map<String, String> answers;

        FakeModels(AppProperties props, Map<String, String> answers) {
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
            return new LlmProvider() {
                public String getName() { return "fake"; }
                public String getModel() { return "fake-model"; }
                public LlmResponse generateText(String system, String user, int maxOutputTokens, double temperature) {
                    record(system, user);
                    return guarded.generateText(system, user, maxOutputTokens, temperature);
                }
                @Override
                public LlmResponse generateWithEffort(String systemPrompt, String cachedUserPrefix, String userPrompt, String model,
                                                      int maxTokens, String effort, boolean cacheSystemPrompt) {
                    record(systemPrompt, cachedUserPrefix, userPrompt);
                    return guarded.generateWithEffort(systemPrompt, cachedUserPrefix, userPrompt, model, maxTokens, effort, cacheSystemPrompt);
                }
                @Override
                public LlmResponse generateWithEffort(String systemPrompt, String userPrompt, String model, int maxTokens,
                                                      String effort, boolean cacheSystemPrompt) {
                    record(systemPrompt, userPrompt);
                    return guarded.generateWithEffort(systemPrompt, userPrompt, model, maxTokens, effort, cacheSystemPrompt);
                }
                private void record(String... texts) {
                    agents.add(agentName);
                    StringBuilder all = new StringBuilder();
                    for (String t : texts) if (t != null) all.append(t).append('\n');
                    prompts.add(all.toString());
                }
            };
        }
    }

    static AppProperties props() {
        AppProperties props = new AppProperties();
        props.getLlm().setProviderPrimary("anthropic");
        for (Function<AppProperties.Llm, Void> f : List.<Function<AppProperties.Llm, Void>>of(
                l -> { l.setModelMatching("fake-model"); return null; },
                l -> { l.setModelPartialDrafting("fake-model"); return null; },
                l -> { l.setModelNewIssue("fake-model"); return null; },
                l -> { l.setModelHighStakes("fake-model"); return null; })) {
            f.apply(props.getLlm());
        }
        AppProperties.Pricing.ModelPrice price = new AppProperties.Pricing.ModelPrice();
        price.setInputPerMillion(1.0);
        price.setOutputPerMillion(5.0);
        props.getPricing().getModels().put("fake-model", price);
        props.getMatching().getShortlist().setAiRequired(false);
        return props;
    }

    static V7DraftPipelineService service(AppProperties props, LlmFactory models) {
        ObjectMapper om = new ObjectMapper();
        ApiUsageLogService usage = new ApiUsageLogService(null, props);
        CatalogueService catalogue = Mockito.mock(CatalogueService.class);
        IssueCard card = new IssueCard("CARD-900", 1, "Unrelated synthetic card", "summary", List.of(), null, null,
                List.of("scn_73"), List.of(), List.of(), null, "active", null, null, null);
        Mockito.when(catalogue.getActiveCards()).thenReturn(List.of(card));
        Mockito.when(catalogue.renderCatalogueCompactText(Mockito.any())).thenReturn("CATALOGUE (synthetic)");
        Mockito.when(catalogue.getCatalogueHash(Mockito.any())).thenReturn("synthetic-hash");
        V7DraftingPipelineService pipeline = V7PipelineWiring.build(new V7PipelineWiring.Parts(props, null, om, models, usage,
                catalogue, null, null));
        pipeline.replyAssemblyService().registerInMemoryStageTemplate(new StageTemplate("scn_73", 1, null, null, "active",
                Map.of("12", "<p>Prayer.</p>", "15", "<p>Checklist.</p>"), null, null, null));
        return new V7DraftPipelineService(props, usage, pipeline);
    }

    static V7DraftPipelineService.DraftRequest request(String text) {
        return new V7DraftPipelineService.DraftRequest(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), text, known(),
                "scn_73", "Section 73", "2024-05-24", "2019-20", "formal");
    }

    @Test
    void noSeededIdentifierReachesAnyModelAndTheWholeTextIsSent() {
        AppProperties props = props();
        FakeModels models = new FakeModels(props, Map.of("matching", MATCHING_JSON, "new_issue", NEW_ISSUE_JSON,
                "partial_drafting", "{\"variables\": {}}", "shortlist", "{\"card_ids\": [\"CARD-900\"]}"));
        String notice = syntheticNotice();
        assertTrue(notice.length() > 10_000, "longer than the old excerpt cut");

        V7DraftPipelineService.DraftOutcome out = service(props, models).run(request(notice));

        assertTrue(models.agents.contains("matching") && models.agents.contains("new_issue"), models.agents.toString());
        for (int i = 0; i < models.prompts.size(); i++) {
            String p = models.prompts.get(i).toLowerCase(Locale.ROOT);
            for (String seeded : SEEDED) {
                assertFalse(p.contains(seeded), "prompt #" + i + " (" + models.agents.get(i) + ") carries a seeded identifier: " + seeded);
            }
        }
        // the full notice text reached the matcher: its last paragraph is past the old 10,000-character cut
        int matching = models.agents.indexOf("matching");
        assertTrue(models.prompts.get(matching).contains("LAST PARAGRAPH MARKER"), "the matcher got the whole notice");
        assertTrue(models.prompts.get(matching).contains("NOTICEE COMPANY"), "the placeholder is what the model sees");
        assertTrue(out.spentInr().signum() > 0);
    }

    @Test
    void theStoredResultHasTheRealValuesBackAndNoPlaceholders() {
        AppProperties props = props();
        FakeModels models = new FakeModels(props, Map.of("matching", MATCHING_JSON, "new_issue", NEW_ISSUE_JSON,
                "partial_drafting", "{\"variables\": {}}", "shortlist", "{\"card_ids\": [\"CARD-900\"]}"));
        V7DraftPipelineService.DraftOutcome out = service(props, models).run(request(syntheticNotice()));

        StringBuilder anon = new StringBuilder();
        out.anonymised().draft().sections().forEach(s -> anon.append(s.bodyHtml()).append('\n'));
        assertTrue(anon.toString().contains("NOTICEE COMPANY"), "the pipeline worked on placeholders");

        StringBuilder restored = new StringBuilder();
        out.restored().draft().sections().forEach(s -> restored.append(s.title()).append('\n').append(s.bodyHtml()).append('\n'));
        String text = restored.toString();
        assertFalse(V7DraftPipelineService.carriesPlaceholder(text, out.notice().map()), "a placeholder is left in the stored draft");
        assertTrue(text.contains(TAXPAYER_GSTIN), "the real GSTIN is back");
        assertTrue(text.toUpperCase(Locale.ROOT).contains("ZETA ALLOYS"), "the real name is back");
    }

    // ---------------------------------------------------------------- the run stops, never a half-written draft

    private static Map<String, String> answers(String matching, String newIssue) {
        return Map.of("matching", matching, "new_issue", newIssue, "partial_drafting", "{\"variables\": {}}",
                "shortlist", "{\"card_ids\": [\"CARD-900\"]}");
    }

    @Test
    void theCostCapStopsTheRunBeforeTheCallThatWouldPassIt() {
        AppProperties props = props();
        props.getDrafting().setMaxCostInrPerDraft(0.0001);
        FakeModels models = new FakeModels(props, answers(MATCHING_JSON, NEW_ISSUE_JSON));
        V7DraftPipelineService.DraftRunFailedException e = assertThrows(V7DraftPipelineService.DraftRunFailedException.class,
                () -> service(props, models).run(request(syntheticNotice())));
        assertTrue(e.getMessage().startsWith("Stopped at the per-draft cost cap of INR 0.0001"), e.getMessage());
        assertEquals(List.of(), models.prompts, "no model call was made");
    }

    @Test
    void aWriterThatFailsTwiceFailsTheDraft() {
        AppProperties props = props();
        FakeModels models = new FakeModels(props, answers(MATCHING_JSON, "not json at all"));
        V7DraftPipelineService.DraftRunFailedException e = assertThrows(V7DraftPipelineService.DraftRunFailedException.class,
                () -> service(props, models).run(request(syntheticNotice())));
        assertTrue(e.getMessage().startsWith("A model call failed and the draft run was stopped: 2 consecutive failed"), e.getMessage());
        assertEquals(2, models.agents.stream().filter("new_issue"::equals).count(), "one attempt and one retry, then stop");
    }

    @Test
    void noIssueFoundFailsTheDraft() {
        AppProperties props = props();
        String none = MATCHING_JSON.replaceAll("(?s)\"issues\": \\[.*?\\]}\\],", "\"issues\": [],");
        assertTrue(none.contains("\"issues\": [],"), none);
        FakeModels models = new FakeModels(props, answers(none, NEW_ISSUE_JSON));
        V7DraftPipelineService.DraftRunFailedException e = assertThrows(V7DraftPipelineService.DraftRunFailedException.class,
                () -> service(props, models).run(request(syntheticNotice())));
        assertTrue(e.getMessage().contains(V7DraftingPipelineService.NO_ISSUES_FOUND), e.getMessage());
        assertFalse(models.agents.contains("new_issue"));
    }

    @Test
    void aNoticeWithoutTextFailsBeforeAnyCall() {
        AppProperties props = props();
        FakeModels models = new FakeModels(props, answers(MATCHING_JSON, NEW_ISSUE_JSON));
        V7DraftPipelineService.DraftRunFailedException e = assertThrows(V7DraftPipelineService.DraftRunFailedException.class,
                () -> service(props, models).run(request("  ")));
        assertTrue(e.getMessage().contains("no text"), e.getMessage());
        assertEquals(List.of(), models.prompts);
    }

    @Test
    void aWriterPlaceholderLeftInTheDraftIsNotComplete() {
        var sections = List.of(new com.noticedesk.api.agent.DraftingAgent.DraftSection(4, "Grounds",
                "<p>" + V7DraftingPipelineService.AI_FAILED_PLACEHOLDER + "</p>"));
        var draft = new com.noticedesk.api.agent.DraftingAgent.GeneratedDraft(sections, "", "", "v7", "m", "p", 0, 0);
        var checks = List.of(new com.noticedesk.api.model.matching.DraftCheckResult("X", "info", true, Map.of()));
        DraftingPipelineResult r = new DraftingPipelineResult(draft, List.of(), Map.of(), 0, 0, 0, 0, 0, "end_turn", List.of(), checks);
        String why = V7DraftPipelineService.incompleteReason(r, null);
        assertNotNull(why);
        assertTrue(why.contains("section 4"), why);
        DraftingPipelineResult noChecks = new DraftingPipelineResult(draft, List.of(), Map.of(), 0, 0, 0, 0, 0, "end_turn", List.of(), List.of());
        assertTrue(V7DraftPipelineService.incompleteReason(noChecks, null).contains("checks did not run"));
    }
}
