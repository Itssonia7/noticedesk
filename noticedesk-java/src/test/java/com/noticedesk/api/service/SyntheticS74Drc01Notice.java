package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.matching.StageTemplate;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.workflow.V7DraftRunner;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The synthetic Section 74 show cause notice with a DRC-01 summary (src/test/resources/fixtures/synthetic_s74_scn_drc01.txt):
 * five tax demand lines (Rs 28,64,200 + 3,96,480 + 1,20,000 + 9,03,000 + 2,11,000 = Rs 44,94,680), interest "as
 * applicable", a Section 74 penalty equal to the tax and a stated total of Rs 89,89,360. Same structure as the notice of
 * the 10 December live test; every name and number is synthetic (GSTIN from .githooks/allowed_ids.txt).
 */
final class SyntheticS74Drc01Notice {

    static final String GSTIN = "27AAACA1234A1Z5";
    static final String PAN = "AAACA1234A";
    static final String LEGAL_NAME = "Sahyadri Cement Depot Private Limited";
    static final UUID NOTICE = UUID.fromString("00000000-0000-4000-8000-0000000074f1");
    static final UUID MATTER = UUID.fromString("00000000-0000-4000-8000-0000000074d1");
    static final UUID DRAFT = UUID.fromString("00000000-0000-4000-8000-0000000074b1");
    static final String TENANT = "00000000-0000-4000-8000-00000000000a";

    private SyntheticS74Drc01Notice() {}

    static String text() {
        try {
            return Files.readString(Path.of("src/test/resources/fixtures/synthetic_s74_scn_drc01.txt"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A matcher answer: the five demand issues with their charging provisions (none names the proceeding provision, as
     * in the live run), no card, and the matcher's total demand read wrong (a model output).
     */
    static String matchingJson(Double matcherTotal) {
        StringBuilder issues = new StringBuilder();
        String[][] rows = {{"2", "2864200", "Section 16(2)(c)"}, {"3", "396480", "Section 16(2)(aa)"},
                {"4", "120000", "Section 17(5)"}, {"5", "903000", "Section 37 read with Section 39"}, {"6", "211000", "Rule 42"}};
        for (int i = 0; i < rows.length; i++) {
            if (i > 0) issues.append(',');
            issues.append("{\"issue_no\": ").append(i + 1).append(", \"status\": \"none\", \"card_ids\": [], \"why\": \"no card\",")
                    .append(" \"not_this_if_checked\": [], \"facts\": {\"period\": \"April 2019 to March 2020\", \"amount\": ")
                    .append(rows[i][1]).append(", \"legal_section\": \"").append(rows[i][2]).append("\"},")
                    .append(" \"notice_paras\": [\"").append(rows[i][0]).append("\"], \"flags\": []}");
        }
        return "{\"notice\": {\"notice_number\": null, \"din\": null, \"issue_date\": null, \"reply_due_date\": null,"
                + " \"financial_year\": null, \"tax_period\": null, \"total_demand_amount\": " + matcherTotal + ", \"authority\": null},"
                + " \"issues\": [" + issues + "], \"para_map\": {\"8\": [1, 2, 3, 4, 5]}, \"missing_or_doubtful\": [], \"defect_checks\": []}";
    }

    static final String NEW_ISSUE_JSON = """
            {"section04_html": "<p>The credit is supported by tax invoices and payment; the demand is not sustainable.</p>",
             "section05_html": "<ol><li>Denied.</li></ol>",
             "section06_html": "<p>The conditions of Section 16(2) are met.</p>",
             "citations": [], "strength_note": "Moderate.", "documents": ["Tax invoices"],
             "summary_line": "The credit is admissible."}
            """;

    static final String HIGH_STAKES_JSON = """
            {"section01_html": "<p>The extended period under Section 74 is not invocable.</p>",
             "section03_html": "<p>The noticee filed all returns on time.</p>", "citations": []}
            """;

    static LlmFactory models(AppProperties props, Double matcherTotal) {
        return new V7DraftRunPrivacyTest.FakeModels(props, Map.of("matching", matchingJson(matcherTotal), "new_issue", NEW_ISSUE_JSON,
                "high_stakes", HIGH_STAKES_JSON, "partial_drafting", "{\"variables\": {}}",
                "shortlist", "{\"card_ids\": [\"CARD-900\"]}"));
    }

    /** The website's draft run with the notices row of the live test: document type DRC-01, no section. */
    static NamedParameterJdbcTemplate db(String documentType) {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForObject(contains("MAX(version)"), anyMap(), eq(Integer.class))).thenReturn(0);
        when(jdbc.queryForObject(contains("INSERT INTO drafts"), anyMap(), eq(UUID.class))).thenReturn(DRAFT);
        Map<String, Object> row = new HashMap<>();
        row.put("notice_id", NOTICE);
        row.put("matter_id", MATTER);
        row.put("document_type", documentType);
        row.put("issue_date", "2024-11-18");
        row.put("financial_year", "2019-20");
        row.put("legal_name", LEGAL_NAME);
        row.put("pan", PAN);
        row.put("identifier_value", GSTIN);
        row.put("registration_type", "GSTIN");
        row.put("inbox_text", text());
        when(jdbc.queryForList(contains("FROM notices n"), anyMap())).thenReturn(List.of(row));
        when(jdbc.update(anyString(), anyMap())).thenReturn(1);
        return jdbc;
    }

    static V7DraftRunner runner(NamedParameterJdbcTemplate jdbc, Double matcherTotal) {
        AppProperties props = V7DraftRunPrivacyTest.props();
        V7DraftPipelineService service = service(props, models(props, matcherTotal));
        // the prayer of a Section 74 notice names the taxpayer, the notice and the total demand
        service.pipeline().replyAssemblyService().registerInMemoryStageTemplate(new StageTemplate("scn_74", 1, null, null, "active",
                Map.of("12", "<p>PRAYER: {{client.legal_name}} prays that the proceedings initiated by notice {{notice.reference}}"
                        + " under {{notice.section}} proposing a total demand of Rs {{notice.total_demand_amount}} be dropped.</p>",
                        "15", "<p>Checklist.</p>"), null, null, null));
        return new V7DraftRunner(jdbc, service, new DraftCheckService(null), mock(AuditService.class), new ObjectMapper(), null);
    }

    /** As {@link V7DraftRunPrivacyTest#service} with a catalogue whose shortlist renders (a Section 74 card set). */
    static V7DraftPipelineService service(AppProperties props, LlmFactory models) {
        ObjectMapper om = new ObjectMapper();
        com.noticedesk.api.service.llm.ApiUsageLogService usage = new com.noticedesk.api.service.llm.ApiUsageLogService(null, props);
        com.noticedesk.api.service.matching.CatalogueService catalogue = mock(com.noticedesk.api.service.matching.CatalogueService.class);
        com.noticedesk.api.model.matching.IssueCard card = new com.noticedesk.api.model.matching.IssueCard("CARD-900", 1,
                "Unrelated synthetic card", "summary", List.of(), null, null, List.of("scn_73", "scn_74"), List.of(), List.of(),
                null, "active", null, null, null);
        when(catalogue.getActiveCards()).thenReturn(List.of(card));
        when(catalogue.renderCatalogueCompactText(any())).thenReturn("CATALOGUE (synthetic)");
        when(catalogue.renderShortlistText(any(), any())).thenReturn("CATALOGUE (synthetic shortlist)");
        when(catalogue.getCatalogueHash(any())).thenReturn("synthetic-hash");
        V7DraftingPipelineService pipeline = V7PipelineWiring.build(new V7PipelineWiring.Parts(props, null, om, models, usage,
                catalogue, null, null));
        return new V7DraftPipelineService(props, usage, pipeline);
    }

    static Map<String, Object> job() {
        Map<String, Object> job = new HashMap<>();
        job.put("notice_id", NOTICE.toString());
        job.put("matter_id", MATTER.toString());
        job.put("tenant_id", TENANT);
        job.put("user_id", "00000000-0000-4000-8000-0000000000a1");
        job.put("tone", "formal");
        return job;
    }
}
