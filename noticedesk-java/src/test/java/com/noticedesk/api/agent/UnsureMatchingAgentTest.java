package com.noticedesk.api.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchingResult;
import com.noticedesk.api.agent.IssueMatchingAgent.UnsureCandidate;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmProvider;
import com.noticedesk.api.service.llm.LlmResponse;
import com.noticedesk.api.service.matching.CatalogueService;
import com.noticedesk.api.service.matching.NoticeObjections;
import com.noticedesk.api.testsupport.SyntheticS73Notice;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase A4, the matcher side: "unsure" is a legal answer (2 or 3 shown candidates with a reason each and the deciding
 * facts, no primary card), an unknown status never crashes (unsure when at least two shown cards are named, else none,
 * with a flag), a candidate that was not shown is dropped and an answer left with fewer than two is reduced, and the v4
 * user message carries the objections the code counted. Synthetic catalogue: NDK-501..505 carry the label the notice
 * cites (shown), NDK-506..508 do not (never shown). No model call: the provider is a mock.
 */
class UnsureMatchingAgentTest {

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

    /** The agent with a provider that answers {@code json}; {@code prompt} null leaves the setting at its default. */
    private static IssueMatchingAgent agent(String json, String prompt, LlmProvider[] providerOut) {
        AppProperties props = new AppProperties();
        props.getLlm().setProviderPrimary("anthropic");
        props.getLlm().setModelMatching("claude-sonnet-5-5");
        props.getMatching().getShortlist().setAiTitles(false);
        if (prompt != null) props.getMatching().setPrompt(prompt);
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
        if (providerOut != null) providerOut[0] = llm;
        return new IssueMatchingAgent(factory, catalogueService, Mockito.mock(ApiUsageLogService.class), props, null, new ObjectMapper());
    }

    private static MatchedIssue one(String issueJson) {
        String json = "{\"notice\": {}, \"issues\": [" + issueJson + "], \"para_map\": {}}";
        MatchingResult r = agent(json, null, null).matchNoticeWithOcrText(NOTICE, "scn_73", UUID.randomUUID(), UUID.randomUUID());
        return r.issues().get(0);
    }

    @Test
    void theDefaultPromptIsV4_andV3StaysSelectable() {
        assertEquals(IssueMatchingAgent.PROMPT_FILE_V4, agent("{}", null, null).promptFile());
        assertEquals(IssueMatchingAgent.PROMPT_VERSION_V4, agent("{}", null, null).promptVersion());
        assertEquals(IssueMatchingAgent.PROMPT_FILE, agent("{}", "issue_matching_v3", null).promptFile());
        assertEquals(IssueMatchingAgent.PROMPT_VERSION, agent("{}", "v3", null).promptVersion());
        assertEquals(IssueMatchingAgent.PROMPT_FILE_V4, agent("{}", "issue_matching_v9", null).promptFile(), "unknown value: v4");
    }

    @Test
    void anUnsureAnswer_keepsTwoShownCandidatesInOrder_withReasonsAndDecidingFacts_andNoPrimary() {
        MatchedIssue i = one("""
                {"issue_no": 1, "status": "unsure", "card_id": null, "alternates": [],
                 "candidates": [{"card_id": "NDK-503", "why": "credit reversed after the notice"},
                                {"card_id": "NDK-501", "why": "credit never reversed"}],
                 "deciding_facts": ["Was the credit reversed before the notice was issued?"],
                 "why": "siblings", "notice_paras": ["2"], "facts": {"period": "2021-22"}}
                """);
        assertEquals(IssueMatchingAgent.STATUS_UNSURE, i.status());
        assertTrue(i.isUnsure());
        assertTrue(i.cardIds().isEmpty(), "no primary card");
        assertNull(i.primaryCardId());
        assertTrue(i.alternateCardIds().isEmpty());
        assertEquals(List.of("NDK-503", "NDK-501"), i.candidateIds(), "most likely first, as the matcher ordered them");
        assertEquals("credit reversed after the notice", i.candidates().get(0).reason());
        assertEquals(List.of("Was the credit reversed before the notice was issued?"), i.decidingFacts());
        assertTrue(i.flags().isEmpty(), i.flags().toString());
    }

    @Test
    void anUnsureAnswer_keepsAtMostThreeCandidates_andReadsBareIds() {
        MatchedIssue i = one("""
                {"issue_no": 1, "status": "Unsure", "candidates": ["NDK-501", "NDK-502", "NDK-503", "NDK-504"],
                 "deciding_facts": "Was tax paid before the notice?", "why": "w", "notice_paras": ["2"], "facts": {}}
                """);
        assertEquals(IssueMatchingAgent.STATUS_UNSURE, i.status());
        assertEquals(List.of("NDK-501", "NDK-502", "NDK-503"), i.candidateIds());
        assertEquals(List.of("Was tax paid before the notice?"), i.decidingFacts());
    }

    @Test
    void anUnsureAnswerWithoutACandidatesArray_readsTheCardAndAlternates() {
        MatchedIssue i = one("""
                {"issue_no": 1, "status": "unsure", "card_id": "NDK-502", "alternates": ["NDK-504"], "why": "w",
                 "notice_paras": ["2"], "facts": {}}
                """);
        assertEquals(IssueMatchingAgent.STATUS_UNSURE, i.status());
        assertEquals(List.of("NDK-502", "NDK-504"), i.candidateIds());
        assertTrue(i.cardIds().isEmpty());
        assertEquals(List.of(IssueMatchingAgent.FLAG_UNSURE_WITHOUT_DECIDING_FACTS), i.flags());
    }

    @Test
    void aCandidateNotShown_isDropped_andOneLeft_isPartialOnIt_withTheReductionFlagged() {
        MatchedIssue i = one("""
                {"issue_no": 1, "status": "unsure", "candidates": [{"card_id": "NDK-507", "why": "a"}, {"card_id": "NDK-502", "why": "b"}],
                 "deciding_facts": ["Q?"], "why": "w", "notice_paras": ["2"], "facts": {}}
                """);
        assertEquals(IssueMatchingAgent.STATUS_PARTIAL, i.status());
        assertEquals(List.of("NDK-502"), i.cardIds(), "written by the partial writer on the one shown candidate");
        assertTrue(i.candidates().isEmpty());
        assertTrue(i.decidingFacts().isEmpty());
        assertEquals(List.of(IssueMatchingAgent.FLAG_CANDIDATE_NOT_SHOWN + ": NDK-507",
                IssueMatchingAgent.FLAG_REDUCED_FROM_UNSURE + ": NDK-507 was not shown to the matcher; partial on NDK-502"), i.flags());
    }

    @Test
    void noShownCandidate_isNone() {
        MatchedIssue i = one("""
                {"issue_no": 1, "status": "unsure", "candidates": ["NDK-506", "NDK-507"], "deciding_facts": ["Q?"], "why": "w",
                 "notice_paras": ["2"], "facts": {}}
                """);
        assertEquals(IssueMatchingAgent.STATUS_NONE, i.status());
        assertTrue(i.cardIds().isEmpty());
        assertTrue(i.flags().contains(IssueMatchingAgent.FLAG_REDUCED_FROM_UNSURE
                + ": NDK-506, NDK-507 were not shown to the matcher; no usable candidate"), i.flags().toString());
    }

    @Test
    void anUnknownStatus_namingTwoShownCards_isUnsure_withAFlag() {
        MatchedIssue i = one("""
                {"issue_no": 1, "status": "ambiguous", "card_id": "NDK-501", "alternates": ["NDK-502"], "why": "w",
                 "notice_paras": ["2"], "facts": {}}
                """);
        assertEquals(IssueMatchingAgent.STATUS_UNSURE, i.status());
        assertEquals(List.of("NDK-501", "NDK-502"), i.candidateIds());
        assertTrue(i.cardIds().isEmpty());
        assertTrue(i.flags().contains(IssueMatchingAgent.FLAG_UNKNOWN_STATUS + ": ambiguous"), i.flags().toString());
    }

    @Test
    void anUnknownStatus_namingOneShownCard_isNone_withAFlag_neverACrash() {
        MatchedIssue i = one("""
                {"issue_no": 1, "status": "probable", "card_id": "NDK-501", "alternates": ["NDK-507"], "why": "w",
                 "notice_paras": ["2"], "facts": {}}
                """);
        assertEquals(IssueMatchingAgent.STATUS_NONE, i.status());
        assertTrue(i.cardIds().isEmpty(), "status none carries no card");
        assertEquals(List.of("NDK-501"), i.alternateCardIds(), "the shown card it named is kept as an alternate; NDK-507 was not shown");
        assertEquals(List.of(IssueMatchingAgent.FLAG_UNKNOWN_STATUS + ": probable"), i.flags());

        MatchedIssue nothing = one("{\"issue_no\": 1, \"status\": 42, \"why\": \"w\", \"facts\": {}}");
        assertEquals(IssueMatchingAgent.STATUS_NONE, nothing.status());
        assertEquals(List.of(IssueMatchingAgent.FLAG_UNKNOWN_STATUS + ": 42"), nothing.flags());
    }

    @Test
    void knownStatuses_areReadInAnyCase_andAMissingStatusIsNone_asBefore() {
        assertEquals("full", one("{\"issue_no\": 1, \"status\": \" FULL \", \"card_id\": \"NDK-501\", \"facts\": {}}").status());
        MatchedIssue missing = one("{\"issue_no\": 1, \"facts\": {}}");
        assertEquals("none", missing.status());
        assertTrue(missing.flags().isEmpty());
    }

    @Test
    void theRecordCopiesKeepTheCandidates() {
        MatchedIssue i = new MatchedIssue(3, "unsure", "demand", List.of(), List.of(), "w", List.of(), java.util.Map.of("period", "2021-22"),
                List.of("4"), List.of(), List.of(), null, List.of(new UnsureCandidate("NDK-1", "a", null), new UnsureCandidate("NDK-2", "b", null)),
                List.of("Q?"));
        assertEquals(List.of("NDK-1", "NDK-2"), i.withNumbers(5, null).candidateIds());
        assertEquals(5, i.withNumbers(5, null).issueNo());
        assertEquals(List.of("Q?"), i.withFlags(List.of("x")).decidingFacts());
        assertEquals(List.of("NDK-1", "NDK-2"), i.withFacts(java.util.Map.of()).candidateIds());
        assertFalse(i.withCandidates(List.of(new UnsureCandidate("NDK-1", "a", "period: outside"))).candidates().get(0).usable());
    }

    // ------------------------------------------------------------------ item 2: the objections block in the user message

    private static String userMessage(String prompt) {
        LlmProvider[] p = new LlmProvider[1];
        agent("{\"notice\": {}, \"issues\": [], \"para_map\": {}}", prompt, p)
                .matchNoticeWithOcrText(SyntheticS73Notice.text(), "scn_73", UUID.randomUUID(), UUID.randomUUID());
        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        Mockito.verify(p[0]).generateWithEffort(system.capture(), user.capture(), Mockito.any(), Mockito.anyInt(), Mockito.any(),
                Mockito.anyBoolean());
        assertFalse(system.getValue().contains("OBJECTIONS COUNTED BY CODE"), "never in the cached system prompt");
        return user.getValue();
    }

    @Test
    void theMatcherIsGivenTheObjectionsTheCodeCounted_inTheUserMessage() {
        String user = userMessage(null);
        assertTrue(user.contains("OBJECTIONS COUNTED BY CODE IN THIS NOTICE (7):"), user);
        for (int n = 1; n <= 7; n++) assertTrue(user.contains("- Objection " + n + " | paragraph " + (n + 1)), "Objection " + n);
        assertTrue(user.contains("- Objection 7 | paragraph 8 | \"Quantum of penalty.\" | penalty, Rs 25,000")
                || user.contains("- Objection 7 | paragraph 8 | \"Quantum of penalty\" | penalty, Rs 25,000"), user);
        assertTrue(user.contains(IssueMatchingAgent.OBJECTIONS_INSTRUCTION));
        assertTrue(user.indexOf("OBJECTIONS COUNTED BY CODE") < user.indexOf("FULL NOTICE OCR TEXT:"), "before the notice");
    }

    @Test
    void theObjectionsBlockIsOmitted_whenTheCodeCountedNothing_orUnderV3() {
        assertEquals("", IssueMatchingAgent.objectionsBlock(NoticeObjections.read("A letter with no numbered objection.")));
        assertFalse(userMessage("issue_matching_v3").contains("OBJECTIONS COUNTED BY CODE"), "v3 runs exactly as before");
    }
}
