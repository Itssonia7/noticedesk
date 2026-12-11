package com.noticedesk.api.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchingResult;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.service.IssueMatchRecord;
import com.noticedesk.api.service.findings.DraftFinding;
import com.noticedesk.api.service.findings.DraftFindings;
import com.noticedesk.api.service.findings.FindingSeverity;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmProvider;
import com.noticedesk.api.service.llm.LlmResponse;
import com.noticedesk.api.service.matching.CatalogueService;
import com.noticedesk.api.service.matching.IssueFlags;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guardrail 2 (phase A3): the matcher may only choose cards it was shown in that call. Before, chosen and alternate ids
 * were validated against the whole catalogue (IssueMatchingAgent, validCardIds), so a card outside the shortlist the
 * model saw was accepted. Synthetic catalogue: five cards carry the label "Section 16(2)(c)" that the notice cites (they
 * make the label shortlist), three carry "Rule 86B" that it does not (catalogue only, never shown).
 */
class ShortlistOnlyValidationTest {

    private static final String NOTICE = "SHOW CAUSE NOTICE UNDER SECTION 73\n2. ITC availed in contravention of Section 16(2)(c)"
            + " of the CGST Act is proposed to be recovered.";

    private static List<IssueCard> catalogue() {
        List<IssueCard> cards = new ArrayList<>();
        for (int i = 501; i <= 505; i++) cards.add(card("NDK-" + i, "Section 16(2)(c)"));
        for (int i = 506; i <= 508; i++) cards.add(card("NDK-" + i, "Rule 86B"));
        return cards;
    }

    private static IssueCard card(String id, String keyword) {
        return new IssueCard(id, 1, "Title " + id, "Summary", List.of(), null, null, List.of(), List.of(keyword), List.of(), null,
                "active", null, null, null);
    }

    private static MatchingResult run(String json, boolean shortlistOn) {
        AppProperties props = new AppProperties();
        props.getLlm().setProviderPrimary("anthropic");
        props.getLlm().setModelMatching("claude-sonnet-5-5");
        props.getMatching().getShortlist().setEnabled(shortlistOn);
        props.getMatching().getShortlist().setAiTitles(false);
        CatalogueService catalogueService = Mockito.mock(CatalogueService.class);
        Mockito.when(catalogueService.getActiveCards()).thenReturn(catalogue());
        Mockito.when(catalogueService.renderCatalogueCompactText(Mockito.any())).thenReturn("Catalogue Text");
        Mockito.when(catalogueService.renderShortlistText(Mockito.any(), Mockito.any())).thenReturn("Shortlist Text");
        Mockito.when(catalogueService.getCatalogueHash(Mockito.any())).thenReturn("hash");
        LlmProvider llm = Mockito.mock(LlmProvider.class);
        Mockito.when(llm.generateWithEffort(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt(), Mockito.any(), Mockito.anyBoolean()))
                .thenReturn(new LlmResponse(json, "claude-sonnet-5-5", "anthropic", 100, 50, "end_turn", 0, 0));
        LlmFactory factory = Mockito.mock(LlmFactory.class);
        Mockito.when(factory.getLlmForAgent("matching")).thenReturn(llm);
        IssueMatchingAgent agent = new IssueMatchingAgent(factory, catalogueService, Mockito.mock(ApiUsageLogService.class), props,
                null, new ObjectMapper());
        return agent.matchNoticeWithOcrText(NOTICE, "scn_73", UUID.randomUUID(), UUID.randomUUID());
    }

    private static String answer(String primary, String... alternates) {
        StringBuilder alts = new StringBuilder();
        for (String a : alternates) alts.append(alts.length() > 0 ? ", " : "").append('"').append(a).append('"');
        return """
                {"notice": {}, "issues": [{"issue_no": 1, "status": "full", "card_id": "%s", "alternates": [%s], "why": "w",
                  "notice_paras": ["2"], "facts": {"period": "2021-22"}}], "para_map": {}}
                """.formatted(primary, alts);
    }

    @Test
    void theShortlistIsNarrowerThanTheCatalogue() {
        MatchingResult r = run(answer("NDK-501"), true);
        assertNotNull(r.shortlist());
        assertFalse(r.shortlist().isFull());
        assertEquals(List.of("NDK-501", "NDK-502", "NDK-503", "NDK-504", "NDK-505"), r.shortlist().cardIds());
    }

    @Test
    void aChosenCardOnTheShortlistIsKept() {
        MatchedIssue i = run(answer("NDK-502", "NDK-503"), true).issues().get(0);
        assertEquals("full", i.status());
        assertEquals(List.of("NDK-502"), i.cardIds());
        assertEquals(List.of("NDK-503"), i.alternateCardIds());
        assertTrue(i.flags().isEmpty());
    }

    @Test
    void aChosenCardOffTheShortlist_isNone_withTheRejectedIdFlagged_storedAndAWarningFinding() {
        // NDK-507 is a real catalogue card, but it was not in the list this call showed the model
        MatchedIssue i = run(answer("NDK-507", "NDK-501"), true).issues().get(0);
        assertEquals("none", i.status());
        assertTrue(i.cardIds().isEmpty());
        assertEquals(List.of(IssueMatchingAgent.FLAG_CARD_NOT_SHOWN + ": NDK-507"), i.flags(), "no unknown_card_id: it is in the catalogue");
        assertEquals("NDK-507", IssueMatchingAgent.rejectedCardId(i.flags()));
        assertEquals(List.of("NDK-501"), i.alternateCardIds(), "a shown alternate is kept");

        // stored on the issue_matches row
        assertEquals("NDK-507", IssueMatchRecord.of(i, IssueMatchRecord.WRITER_AI_NEW_ISSUE).rejectedCardId());

        // one warning finding for the issue, in plain English
        List<DraftCheckResult> checks = IssueFlags.checkResults(List.of(i));
        assertEquals(1, checks.size());
        assertEquals("CARD_NOT_SHOWN#1", checks.get(0).checkName());
        List<DraftFinding> findings = DraftFindings.fromChecks(checks);
        assertEquals(1, findings.size());
        assertEquals(FindingSeverity.WARNING, findings.get(0).severity());
        assertTrue(findings.get(0).message().contains("the system proposed entry NDK-507, which it was not shown; treated as no match"),
                findings.get(0).message());

        // the partner note line
        List<String> notes = new ArrayList<>();
        com.noticedesk.api.service.V7DraftingPipelineService.recordCardsNotShown(
                new MatchingResult(null, List.of(i), java.util.Map.of(), List.of(), List.of(), "h", 0, 0, 0, 0), notes);
        assertEquals(List.of("Issue #1: the system proposed entry NDK-507, which it was not shown; treated as no match"
                + " (written without a ready draft)."), notes);
    }

    @Test
    void anAlternateOffTheShortlist_isDroppedSilently() {
        MatchedIssue i = run(answer("NDK-501", "NDK-506", "NDK-502"), true).issues().get(0);
        assertEquals("full", i.status());
        assertEquals(List.of("NDK-501"), i.cardIds());
        assertEquals(List.of("NDK-502"), i.alternateCardIds(), "NDK-506 was not shown: dropped");
        assertTrue(i.flags().isEmpty(), "a dropped alternate raises no flag");
    }

    @Test
    void shortlistDisabled_theCatalogueIsWhatWasShown_asToday() {
        MatchingResult r = run(answer("NDK-507", "NDK-506"), false);
        assertNull(r.shortlist());
        MatchedIssue i = r.issues().get(0);
        assertEquals("full", i.status());
        assertEquals(List.of("NDK-507"), i.cardIds());
        assertEquals(List.of("NDK-506"), i.alternateCardIds());
        assertTrue(i.flags().isEmpty());
    }

    @Test
    void titlesOnlySiblingsCountAsShown() {
        IssueCard full = new IssueCard("NDK-601", 1, "t", "s", List.of(), null, null, List.of(), List.of(), List.of(), null, "active", null, null, null);
        IssueCard sibling = new IssueCard("NDK-602", 1, "t", "s", List.of(), null, null, List.of(), List.of(), List.of(), null, "active", null, null, null);
        com.noticedesk.api.service.matching.CardShortlister.Shortlist s = new com.noticedesk.api.service.matching.CardShortlister.Shortlist(
                List.of(full), List.of(sibling), com.noticedesk.api.service.matching.CardShortlister.LEVEL_LABELS, 9, 9,
                java.util.Set.of(), java.util.Set.of(), 0, "off", List.of());
        assertEquals(java.util.Set.of("NDK-601", "NDK-602"), IssueMatchingAgent.shownCardIds(s, java.util.Set.of("NDK-601", "NDK-602", "NDK-603")));
    }
}
