package com.noticedesk.api.service.matching;

import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.model.matching.ReplyTemplate;
import com.noticedesk.api.model.matching.TemplateBlock;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guardrail 3 (phase A3): the three parts of a ready draft's validity, from structured fields only (template
 * effective dates, card period dates, card stages).
 */
class ReadyDraftValidityTest {

    private static final ReadyDraftValidity.NoticeContext SCN_74 = new ReadyDraftValidity.NoticeContext("Section 74(1)", List.of("scn_74"));
    private static final ReadyDraftValidity.NoticeContext SCN_73 = new ReadyDraftValidity.NoticeContext("Section 73(1)", List.of("scn_73"));
    private static final ReadyDraftValidity.NoticeContext SCN_74A = new ReadyDraftValidity.NoticeContext("Section 74A", List.of("scn_74a"));
    private static final ReadyDraftValidity.NoticeContext DRC_01A = new ReadyDraftValidity.NoticeContext("Section 73(5)", List.of("drc_01a"));

    static ReplyTemplate tpl(int version, String from, String to) {
        return new ReplyTemplate("TPL-X", version, "NDK-X", from != null ? LocalDate.parse(from) : null, to != null ? LocalDate.parse(to) : null,
                "active", List.of(new TemplateBlock("B", 4, "<p>x</p>", List.of(), null)), List.of(), List.of(), "s", List.of(), null, null, null);
    }

    static IssueCard card(List<String> stages, String periodFrom, String periodTo) {
        return new IssueCard("NDK-X", 1, "t", "s", List.of(), periodFrom, periodTo, stages, List.of(), List.of(), "TPL-X", "active",
                null, null, null);
    }

    // ------------------------------------------------------------------ period

    @Test
    void rule86B_templateFrom2021_noticePeriodJanToMar2020_isNotValid() {
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(card(List.of("scn_73", "scn_74"), null, null),
                List.of(tpl(1, "2021-01-01", null)), "January 2020 to March 2020", SCN_74);
        assertFalse(v.valid());
        assertNull(v.template());
        assertEquals("period: the ready draft is valid from 01-01-2021; the notice period 01-01-2020 to 31-03-2020 is not wholly"
                + " inside it", v.reason());
    }

    @Test
    void periodWhollyInsideOneVersion_isValid_highestCoveringVersionChosen() {
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(card(List.of("scn_74"), null, null),
                List.of(tpl(1, "2017-07-01", "2020-12-31"), tpl(2, "2021-01-01", null)), "FY 2021-22", SCN_74);
        assertTrue(v.valid());
        assertEquals(2, v.template().version());
        assertTrue(v.notRecorded().isEmpty());
    }

    @Test
    void periodOnlyPartlyCovered_isNotValid() {
        // every month must be covered, not merely overlapped
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(card(List.of("scn_74"), null, null),
                List.of(tpl(1, "2020-03-01", "2022-02-28")), "FY 2019-20", SCN_74);
        assertFalse(v.valid());
        assertTrue(v.reason().contains("valid from 01-03-2020 to 28-02-2022; the notice period 01-04-2019 to 31-03-2020 is not wholly"
                + " inside it"), v.reason());
    }

    @Test
    void periodSpanningTwoVersions_isNotValid_reasonSaysItSpansVersions() {
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(card(List.of("scn_74"), null, null),
                List.of(tpl(1, "2017-07-01", "2020-12-31"), tpl(2, "2021-01-01", null)), "FY 2020-21", SCN_74);
        assertFalse(v.valid());
        assertEquals("period: the notice period 01-04-2020 to 31-03-2021 spans more than one version of the ready draft (version 1"
                + " from 01-07-2017 to 31-12-2020, version 2 from 01-01-2021); no single version covers the whole period", v.reason());
    }

    @Test
    void cardPeriodWindow_isAlsoAPeriodLimit() {
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(card(List.of("scn_74"), "2017-07-01", "2024-03-31"),
                List.of(tpl(1, "2017-07-01", null)), "FY 2024-25", SCN_74);
        assertFalse(v.valid());
        assertTrue(v.reason().startsWith("period: the library entry applies from 01-07-2017 to 31-03-2024; the notice period"
                + " 01-04-2024 to 31-03-2025 is not wholly inside it"), v.reason());
        // day-first card dates are read too
        assertFalse(ReadyDraftValidity.check(card(List.of("scn_74"), "01-07-2017", "31-03-2024"),
                List.of(tpl(1, "2017-07-01", null)), "FY 2024-25", SCN_74).valid());
    }

    @Test
    void unreadablePeriod_withDatesRecorded_isNotValid() {
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(card(List.of("scn_74"), null, null),
                List.of(tpl(1, "2017-07-01", null)), "the audit period", SCN_74);
        assertFalse(v.valid());
        assertTrue(v.reason().contains("the issue period \"the audit period\" could not be read as dates"), v.reason());
    }

    @Test
    void fy2017_18_isReadFromTheGstStart() {
        assertTrue(ReadyDraftValidity.check(card(List.of("scn_73"), "2017-07-01", null), List.of(tpl(1, "2017-07-01", null)),
                "FY 2017-18", SCN_73).valid());
    }

    // ------------------------------------------------------------------ section

    @Test
    void sectionMismatch_aSection73EntryOnASection74Notice_isNotValid() {
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(card(List.of("asmt_10", "drc_01a", "scn_73"), null, null),
                List.of(tpl(1, "2017-07-01", null)), "FY 2021-22", SCN_74);
        assertFalse(v.valid());
        assertEquals("section: the library entry is for Section 73 proceedings; this notice is under Section 74", v.reason());
    }

    @Test
    void section74A_takesEitherEntry_genericShowCauseTakesAnySection() {
        assertTrue(ReadyDraftValidity.check(card(List.of("scn_73"), null, null), List.of(tpl(1, "2017-07-01", null)), "FY 2024-25", SCN_74A).valid());
        assertTrue(ReadyDraftValidity.check(card(List.of("generic_scn"), null, null), List.of(tpl(1, "2017-07-01", null)), "FY 2021-22", SCN_74).valid());
        assertTrue(ReadyDraftValidity.check(card(List.of("scn_73", "scn_74"), null, null), List.of(tpl(1, "2017-07-01", null)), "FY 2021-22", SCN_73).valid());
    }

    @Test
    void sectionIsNotTestedOutsideAShowCauseNotice() {
        // a DRC-01A intimation: the card's scn_73 entry says nothing about it; its drc_01a entry passes the stage
        assertTrue(ReadyDraftValidity.check(card(List.of("drc_01a", "scn_74"), null, null), List.of(tpl(1, "2017-07-01", null)),
                "FY 2021-22", DRC_01A).valid());
    }

    // ------------------------------------------------------------------ stage

    @Test
    void stageMismatch_aShowCauseEntryOnADrc01aIntimation_isNotValid() {
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(card(List.of("scn_73"), null, null),
                List.of(tpl(1, "2017-07-01", null)), "FY 2021-22", DRC_01A);
        assertFalse(v.valid());
        assertEquals("stage: the library entry is for Section 73 show cause notices; this notice is a DRC-01A intimation", v.reason());
    }

    @Test
    void stageMismatch_anAppealEntryOnAShowCauseNotice_isNotValid_andOtherPassesEveryStage() {
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(card(List.of("order_appeal"), null, null),
                List.of(tpl(1, "2017-07-01", null)), "FY 2021-22", SCN_73);
        assertEquals("stage: the library entry is for appeals against orders; this notice is a show cause notice under Section 73", v.reason());
        assertTrue(ReadyDraftValidity.check(card(List.of("other"), null, null), List.of(tpl(1, "2017-07-01", null)), "FY 2021-22", SCN_73).valid());
    }

    @Test
    void stageAndSectionBothFail_bothPartsAreReported() {
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(card(List.of("scn_73"), null, null),
                List.of(tpl(1, "2021-01-01", null)), "January 2020 to March 2020", SCN_74);
        assertEquals(List.of("period", "section"), v.failures().stream().map(ReadyDraftValidity.Failure::part).toList());
    }

    // ------------------------------------------------------------------ data not recorded

    @Test
    void missingValidityData_passes_andIsListedForTheGroupedWarning() {
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(card(List.of(), null, null), List.of(tpl(1, null, null)), "FY 2021-22", SCN_74);
        assertTrue(v.valid(), "never refused for missing data");
        assertEquals(List.of("period", "stage", "section"), v.notRecorded());
        // an unknown card (no catalogue entry): section and stage are not recorded either
        assertEquals(List.of("stage", "section"), ReadyDraftValidity.check(null, List.of(tpl(1, "2017-07-01", null)), "FY 2021-22", SCN_74).notRecorded());
    }

    @Test
    void noTemplate_isNotAVerdict() {
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(card(List.of("scn_74"), null, null), List.of(), "FY 2021-22", SCN_74);
        assertNull(v.template());
        assertTrue(v.failures().isEmpty());
    }

    @Test
    void noticeContext_readsTheStageFromTheHeaderAndTheText() {
        ReadyDraftValidity.NoticeContext c = ReadyDraftValidity.NoticeContext.of("Section 74(1)", "scn_74", null,
                "SHOW CAUSE NOTICE UNDER SECTION 74(1)\nSummary in Form GST DRC-01");
        assertTrue(c.noticeKeys().contains("scn_74"), c.noticeKeys().toString());
        assertEquals("74", ReadyDraftValidity.noticeSectionNumber("Section 74(1)"));
        assertEquals("74A", ReadyDraftValidity.noticeSectionNumber("Section 74A of the CGST Act"));
        assertNull(ReadyDraftValidity.noticeSectionNumber(null));
    }
}
