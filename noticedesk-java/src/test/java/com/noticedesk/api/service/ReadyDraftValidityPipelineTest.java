package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.DraftingAgent.DraftSection;
import com.noticedesk.api.agent.IssueMatchingAgent;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchingResult;
import com.noticedesk.api.agent.NewIssueDraftingAgent;
import com.noticedesk.api.agent.NewIssueDraftingAgent.NewIssueDraftingResult;
import com.noticedesk.api.agent.PartialDraftingAgent;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.model.matching.ReplyTemplate;
import com.noticedesk.api.model.matching.StageTemplate;
import com.noticedesk.api.model.matching.TemplateBlock;
import com.noticedesk.api.service.findings.DraftFinding;
import com.noticedesk.api.service.findings.DraftFindings;
import com.noticedesk.api.service.findings.FindingSeverity;
import com.noticedesk.api.service.matching.CatalogueService;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.service.matching.ReplyAssemblyService;
import com.noticedesk.api.service.matching.TemplateFillService;
import com.noticedesk.api.testsupport.SyntheticS74Notice;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Guardrail 3 (phase A3) end to end on the synthetic Section 74 notice (fictional names and figures). Issue No. 5 of that
 * notice is the Rule 86B ground for January to March 2020; a Rule 86B ready draft valid from 01-01-2021 was once used for
 * it (the nearest template version, with a warning). Now the ready draft is refused, the issue becomes 'none' with the
 * reason, it takes the no-ready-draft path (the new-issue writer) and no text of the ready draft reaches the reply.
 */
class ReadyDraftValidityPipelineTest {

    private static final String READY_TEXT = "RULE 86B READY DRAFT PARAGRAPH";

    private IssueMatchingAgent matchingAgent;
    private NewIssueDraftingAgent newIssueAgent;
    private PartialDraftingAgent partialAgent;
    private TemplateFillService fill;
    private V7DraftingPipelineService pipeline;
    private final Map<String, IssueCard> cards = new LinkedHashMap<>();
    private final ObjectMapper om = new ObjectMapper();

    @BeforeEach
    void setUp() {
        fill = new TemplateFillService(null, null, om);
        ReplyAssemblyService assembly = new ReplyAssemblyService(null, null, om);
        assembly.registerInMemoryStageTemplate(new StageTemplate("scn_74", 1, null, null, "active",
                Map.of("12", "<p>Prayer under {{notice.section}}.</p>", "15", "<p>Checklist.</p>"), null, null, null));
        matchingAgent = mock(IssueMatchingAgent.class);
        newIssueAgent = mock(NewIssueDraftingAgent.class);
        partialAgent = mock(PartialDraftingAgent.class);
        when(newIssueAgent.generateNewIssueDraft(any(), any(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenAnswer(inv -> {
                    MatchedIssue i = inv.getArgument(0);
                    return new NewIssueDraftingResult(i.issueNo(), "<p>New-issue ground for issue " + i.issueNo() + ".</p>", "",
                            "<p>New-issue law for issue " + i.issueNo() + ".</p>", List.of(), null, List.of(), "Written afresh.",
                            "test-model", "new_issue_v2");
                });
        pipeline = new V7DraftingPipelineService(matchingAgent, null, om, fill, assembly, new DraftCheckService(null),
                partialAgent, newIssueAgent, null, null);
        CatalogueService catalogue = mock(CatalogueService.class);
        when(catalogue.cardsById()).thenReturn(cards);
        pipeline.setCatalogueService(catalogue);
    }

    private void card(String id, List<String> stages, LocalDate tplFrom, LocalDate tplTo, String text) {
        cards.put(id, new IssueCard(id, 1, "Title " + id, "s", List.of(), null, null, stages, List.of(), List.of(), "TPL-" + id, "active",
                null, null, null));
        fill.registerInMemoryTemplate(new ReplyTemplate("TPL-" + id, 1, id, tplFrom, tplTo, "active",
                List.of(new TemplateBlock("BLK-" + id, 4, "<p>" + text + "</p>", List.of(), null)), List.of(), List.of(),
                "Summary " + id + ".", List.of(), null, null, null));
    }

    /** Issue 5 of the synthetic notice (Rule 86B, Jan to Mar 2020) fully matched to {@code cardId}; issues 1-4 as given. */
    private DraftingPipelineResult run(String cardId, String period) {
        List<MatchedIssue> issues = new ArrayList<>();
        for (MatchedIssue i : SyntheticS74Notice.issues()) {
            if (i.issueNo() != 5) {
                issues.add(i);
                continue;
            }
            Map<String, Object> facts = new LinkedHashMap<>(i.facts());
            facts.put("period", period);
            issues.add(new MatchedIssue(5, "full", "demand", List.of(cardId), List.of(), "w", List.of(), facts, i.noticeParas(),
                    List.of(), List.of()));
        }
        MatchingResult mr = new MatchingResult(SyntheticS74Notice.notice(SyntheticS74Notice.TOTAL), issues, Map.of(), List.of(),
                List.of(), "h", 1, 1, 0, 0);
        when(matchingAgent.matchNoticeWithOcrText(anyString(), anyString(), any(), any(), any())).thenReturn(mr);
        return pipeline.runPipeline(SyntheticS74Notice.input());
    }

    private static String section(DraftingPipelineResult r, int n) {
        return r.draft().sections().stream().filter(s -> s.num() == n).map(DraftSection::bodyHtml).findFirst().orElse("");
    }

    private static String all(DraftingPipelineResult r) {
        StringBuilder sb = new StringBuilder();
        for (DraftSection s : r.draft().sections()) sb.append(s.bodyHtml());
        return sb.toString();
    }

    private static Optional<DraftCheckResult> check(DraftingPipelineResult r, String name) {
        return r.checkResults().stream().filter(c -> c.checkName().equals(name)).findFirst();
    }

    private static IssueMatchRecord row(DraftingPipelineResult r, int no) {
        return r.issueMatches().stream().filter(m -> m.issueNo() == no).findFirst().orElseThrow();
    }

    @Test
    void rule86B_readyDraftValidFrom2021_forJanToMar2020_isRefused_noneWithReason_noTemplateText() {
        card("NDK-586", List.of("scn_73", "scn_74"), LocalDate.of(2021, 1, 1), null, READY_TEXT);

        DraftingPipelineResult r = run("NDK-586", "January 2020 to March 2020");

        IssueMatchRecord m = row(r, 5);
        assertEquals("none", m.status());
        assertTrue(m.cardIds().isEmpty());
        assertEquals("NDK-586", m.proposedCardId(), "the card stays recorded as the proposed entry");
        assertEquals("ready draft not valid for this notice: period: the ready draft is valid from 01-01-2021; the notice period"
                + " 01-01-2020 to 31-03-2020 is not wholly inside it", m.statusReason());
        assertEquals(IssueMatchRecord.WRITER_AI_NEW_ISSUE, m.writer(), "the existing no-ready-draft path");

        assertFalse(all(r).contains(READY_TEXT), "no text of the refused ready draft in the reply");
        assertTrue(section(r, 4).contains("New-issue ground for issue 5."), section(r, 4));
        verify(newIssueAgent).generateNewIssueDraft(argThat(i -> i.issueNo() == 5 && i.flags().stream()
                .anyMatch(f -> f.startsWith(V7DraftingPipelineService.FLAG_READY_DRAFT_NOT_VALID + ": NDK-586: period:"))),
                any(), anyString(), anyString(), any(), anyBoolean(), any());
        verifyNoInteractions(partialAgent);

        // one warning finding naming what was refused and why; nothing blocks for it
        DraftCheckResult flag = check(r, "READY_DRAFT_NOT_VALID#5").orElseThrow();
        List<DraftFinding> f = DraftFindings.fromChecks(List.of(flag));
        assertEquals(FindingSeverity.WARNING, f.get(0).severity());
        assertTrue(f.get(0).message().contains("the ready draft of library entry NDK-586 was not used because it is not valid for this"
                + " notice (period: the ready draft is valid from 01-01-2021"), f.get(0).message());
        // the old "used anyway" flags are not reachable
        assertTrue(check(r, "FLAG_TEMPLATE_WINDOW_MISMATCH").isEmpty());
        assertTrue(check(r, "FLAG_PERIOD_CROSSES_TEMPLATE_VERSION").isEmpty());
        assertTrue(check(r, "FLAG_PERIOD_NOT_NORMALISED").isEmpty());
        assertTrue(section(r, 13).contains("Issue #5: ready draft not valid for this notice (entry NDK-586): period:"), section(r, 13));
    }

    @Test
    void periodSpanningTwoVersions_isRefused() {
        card("NDK-587", List.of("scn_74"), LocalDate.of(2017, 7, 1), LocalDate.of(2019, 12, 31), READY_TEXT);
        fill.registerInMemoryTemplate(new ReplyTemplate("TPL-NDK-587", 2, "NDK-587", LocalDate.of(2020, 1, 1), null, "active",
                List.of(new TemplateBlock("B2", 4, "<p>" + READY_TEXT + " v2</p>", List.of(), null)), List.of(), List.of(), "s", List.of(),
                null, null, null));

        DraftingPipelineResult r = run("NDK-587", "October 2019 to March 2020");

        assertEquals("none", row(r, 5).status());
        assertTrue(row(r, 5).statusReason().contains("spans more than one version of the ready draft"), row(r, 5).statusReason());
        assertFalse(all(r).contains(READY_TEXT));
    }

    @Test
    void sectionMismatch_aSection73EntryOnThisSection74Notice_isRefused() {
        card("NDK-588", List.of("asmt_10", "drc_01a", "scn_73"), LocalDate.of(2017, 7, 1), null, READY_TEXT);

        DraftingPipelineResult r = run("NDK-588", "January 2020 to March 2020");

        assertEquals("none", row(r, 5).status());
        assertEquals("ready draft not valid for this notice: section: the library entry is for Section 73 proceedings; this notice"
                + " is under Section 74", row(r, 5).statusReason());
        assertFalse(all(r).contains(READY_TEXT));
    }

    @Test
    void stageMismatch_aDrc01aEntryOnThisShowCauseNotice_isRefused() {
        card("NDK-589", List.of("drc_01a"), LocalDate.of(2017, 7, 1), null, READY_TEXT);

        DraftingPipelineResult r = run("NDK-589", "January 2020 to March 2020");

        assertEquals("none", row(r, 5).status());
        assertTrue(row(r, 5).statusReason().startsWith("ready draft not valid for this notice: stage: the library entry is for DRC-01A"
                + " intimations; this notice is a show cause notice"), row(r, 5).statusReason());
        assertFalse(all(r).contains(READY_TEXT));
    }

    @Test
    void validReadyDraft_isUsed_andMissingValidityData_isOneGroupedWarning() {
        // NDK-590: valid with every part recorded; NDK-591: no dates and no stages recorded (passes, listed once)
        card("NDK-590", List.of("scn_74"), LocalDate.of(2017, 7, 1), null, "Valid ready draft 590.");
        card("NDK-591", List.of(), null, null, "Ready draft 591 with no validity recorded.");
        List<MatchedIssue> issues = new ArrayList<>(SyntheticS74Notice.issues());
        Map<String, Object> f1 = new LinkedHashMap<>(issues.get(0).facts());
        issues.set(0, new MatchedIssue(1, "full", "demand", List.of("NDK-590"), List.of(), "w", List.of(), f1, issues.get(0).noticeParas(),
                List.of(), List.of()));
        issues.set(1, new MatchedIssue(2, "full", "demand", List.of("NDK-591"), List.of(), "w", List.of(),
                new LinkedHashMap<>(issues.get(1).facts()), issues.get(1).noticeParas(), List.of(), List.of()));
        when(matchingAgent.matchNoticeWithOcrText(anyString(), anyString(), any(), any(), any())).thenReturn(new MatchingResult(
                SyntheticS74Notice.notice(SyntheticS74Notice.TOTAL), issues, Map.of(), List.of(), List.of(), "h", 1, 1, 0, 0));

        DraftingPipelineResult r = pipeline.runPipeline(SyntheticS74Notice.input());

        assertEquals("full", row(r, 1).status());
        assertEquals(IssueMatchRecord.WRITER_TEMPLATE, row(r, 1).writer());
        assertTrue(section(r, 4).contains("Valid ready draft 590."));
        assertTrue(section(r, 4).contains("Ready draft 591 with no validity recorded."), "missing data never blocks or refuses");
        List<DraftCheckResult> grouped = r.checkResults().stream()
                .filter(c -> c.checkName().equals(V7DraftingPipelineService.CHECK_READY_DRAFT_VALIDITY_RECORDED)).toList();
        assertEquals(1, grouped.size(), "one grouped warning per draft");
        List<DraftFinding> f = DraftFindings.fromChecks(grouped);
        assertEquals(1, f.size());
        assertEquals(FindingSeverity.WARNING, f.get(0).severity());
        assertTrue(f.get(0).message().contains("issue #2: entry NDK-591 (ready draft TPL-NDK-591 version 1): period; stage; section"),
                f.get(0).message());
        assertFalse(f.get(0).message().contains("NDK-590"), "a fully recorded entry is not listed");
    }
}
