package com.noticedesk.api.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmProvider;
import com.noticedesk.api.service.llm.LlmResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Regime and hearing provision (mirrors the Python tests in apps/api/tests/test_audit_fixes.py:
 * test_income_tax_guidance_is_direct_tax_only, test_gst_guidance_is_indirect_tax_only for the parts that
 * do not depend on the citation whitelist, test_format_profiles_render and
 * test_prompt_v4_renders_regime_and_format_blocks_without_placeholders), and the one-shot prompt assembly.
 */
class RegimeGuidanceTest {

    @Test
    void incomeTaxGuidanceIsDirectTaxWithFacelessHearing() {
        String g = RegimeGuidance.renderRegimeGuidance("IT", "IT_143(2)");
        assertEquals(RegimeGuidance.Regime.DIRECT, RegimeGuidance.regimeForLaw("IT"));
        assertEquals(RegimeGuidance.Regime.DIRECT, RegimeGuidance.regimeForLaw(" income tax "));
        assertEquals(RegimeGuidance.Regime.DIRECT, RegimeGuidance.regimeForLaw("INCOME_TAX"));
        assertTrue(g.contains("144B(6)(vii)") && g.contains("144B(7)"), g);
        assertTrue(g.contains("DIRECT TAX"), g);
        assertFalse(RegimeGuidance.hearingProvision("IT", "IT_143(2)").contains("142(2)"));
    }

    @Test
    void gstGuidanceIsIndirectTaxWithSection75_4() {
        String g = RegimeGuidance.renderRegimeGuidance("GST", "DRC-01");
        assertEquals(RegimeGuidance.Regime.INDIRECT, RegimeGuidance.regimeForLaw("GST"));
        assertEquals(RegimeGuidance.Regime.INDIRECT, RegimeGuidance.regimeForLaw(null));
        assertTrue(g.contains("75(4)") && g.contains("INDIRECT TAX"), g);
        assertFalse(g.contains("144B"), g);
    }

    @Test
    void asmtScrutinyHearingIsSection61WithSection75_4() {
        assertTrue(RegimeGuidance.hearingProvision("GST", "ASMT-10").startsWith("Section 61 read with Section 75(4)"));
        assertTrue(RegimeGuidance.hearingProvision("GST", "DRC-01").startsWith("Section 75(4)"));
        // The document type does not change the Income Tax provision.
        assertTrue(RegimeGuidance.hearingProvision("IT", "ASMT-10").startsWith("Section 144B(6)(vii)"));
    }

    @Test
    void formatProfilesRender() {
        String adj = RegimeGuidance.renderFormatProfile("adjournment");
        assertTrue(adj.contains("ADJOURNMENT") && adj.contains("No citations"), adj);
        assertTrue(RegimeGuidance.renderFormatProfile("tabular_reconciliation").contains("<table>"));
        assertTrue(RegimeGuidance.renderFormatProfile("bogus").contains("COMPREHENSIVE"));
        assertTrue(RegimeGuidance.renderFormatProfile(null).contains("COMPREHENSIVE"));
        assertTrue(RegimeGuidance.renderFormatProfile("full_submission").contains("01-07, 10-15"));
    }

    @Test
    void userPromptCarriesRegimeFormatToneAndInstructionsWithoutPlaceholders() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("law", "IT");
        ctx.put("document_type", "IT_143(2)");
        Map<String, Object> job = new HashMap<>();
        job.put("format_profile", "tabular_reconciliation");
        job.put("tone", "assertive");
        job.put("partner_instructions", "Lead with the bank reconciliation.");

        String user = WorkflowDispatcher.buildUserPrompt(ctx, job);

        assertTrue(user.contains("REGIME GUIDANCE"));
        assertTrue(user.contains("144B(6)(vii)"));
        assertTrue(user.contains("REPLY FORMAT"));
        assertTrue(user.contains("TABULAR RECONCILIATION"));
        assertTrue(user.contains("Tone: assertive"));
        assertTrue(user.contains("Free-text instructions: Lead with the bank reconciliation."));
        assertFalse(user.contains("{regime_guidance_block}") || user.contains("{format_profile_block}"));
    }

    @Test
    void userPromptDefaultsWhenTheJobHasNoChoices() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("law", "GST");
        ctx.put("document_type", "ASMT-10");

        String user = WorkflowDispatcher.buildUserPrompt(ctx, Map.of());

        assertTrue(user.contains("Section 61 read with Section 75(4)"));
        assertTrue(user.contains("COMPREHENSIVE SUBMISSIONS"));
        assertTrue(user.contains("Tone: formal"));
        assertTrue(user.contains("Free-text instructions: (none)"));
    }

    @Test
    void dispatcherSendsTheAssembledPromptToTheDraftingModel() {
        LlmFactory llmFactory = mock(LlmFactory.class);
        LlmProvider llm = mock(LlmProvider.class);
        when(llmFactory.getLlmForAgent("drafting")).thenReturn(llm);
        when(llm.generateText(anyString(), anyString(), anyInt(), anyDouble()))
                .thenReturn(new LlmResponse("{\"sections\": []}", "stub-model", "stub", 1, 1));
        NamedParameterJdbcTemplate db = mock(NamedParameterJdbcTemplate.class);
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("law", "GST");
        ctx.put("document_type", "DRC-01");
        when(db.queryForList(contains("FROM notices n"), anyMap())).thenReturn(List.of(ctx));
        when(db.queryForObject(contains("MAX(version)"), anyMap(), eq(Integer.class))).thenReturn(0);
        when(db.queryForObject(contains("INSERT INTO drafts"), anyMap(), eq(UUID.class))).thenReturn(UUID.randomUUID());

        Map<String, Object> job = new HashMap<>();
        job.put("notice_id", UUID.randomUUID().toString());
        job.put("matter_id", UUID.randomUUID().toString());
        job.put("tenant_id", "00000000-0000-4000-8000-00000000000a");
        job.put("format_profile", "adjournment");
        new WorkflowDispatcher(llmFactory, db, new ObjectMapper(), oneShotProperties()).dispatchGenerateDraft(job);

        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        verify(llm).generateText(anyString(), user.capture(), anyInt(), anyDouble());
        assertTrue(user.getValue().contains("Section 75(4) of the CGST Act"));
        assertTrue(user.getValue().contains("ADJOURNMENT / TIME-EXTENSION PETITION"));
    }

    /** The one-shot path runs only behind drafting.legacy-one-shot (v7 is the default). */
    private static AppProperties oneShotProperties() {
        AppProperties p = new AppProperties();
        p.getDrafting().setLegacyOneShot(true);
        return p;
    }
}
