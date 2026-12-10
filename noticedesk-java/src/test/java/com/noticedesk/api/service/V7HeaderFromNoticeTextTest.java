package com.noticedesk.api.service;

import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.service.findings.DraftFinding;
import com.noticedesk.api.service.findings.DraftFindings;
import com.noticedesk.api.service.findings.DraftFindingsService;
import com.noticedesk.api.service.matching.NoticeHeaderReader;
import com.noticedesk.api.service.privacy.AnonymisationMap;
import com.noticedesk.api.service.privacy.KnownIdentifiers;
import com.noticedesk.api.workflow.V7DraftRunner;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Fault 1 of the 10 December live run: the website's draft read its header from the quick upload parse (document type
 * DRC-01, no section), so the reply said "issued under [[MISSING: notice_section]]", used the generic DRC-01 stage, and
 * the prayer dropped "Private Limited" from the client's name. The draft now reads the header from the notice text
 * (the same {@link NoticeHeaderReader} the laptop runner uses), the upload parse only as a fallback, and records the
 * disagreement as a warning finding. The website's run ({@link V7DraftRunner}) on the synthetic Section 74 notice with
 * fake models and a mocked database.
 */
class V7HeaderFromNoticeTextTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> completed(NamedParameterJdbcTemplate jdbc) {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
        verify(jdbc, atLeast(0)).update(sql.capture(), params.capture());
        for (int i = 0; i < sql.getAllValues().size(); i++) {
            if (sql.getAllValues().get(i).contains("SET status = 'draft'")) return params.getAllValues().get(i);
        }
        throw new AssertionError("no completed draft stored");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aSection74NoticeWithADrc01SummaryIsDraftedForTheSection74Proceeding() {
        NamedParameterJdbcTemplate jdbc = SyntheticS74Drc01Notice.db("DRC-01");
        V7DraftRunner r = SyntheticS74Drc01Notice.runner(jdbc, 4494680.0);
        DraftFindingsService findings = mock(DraftFindingsService.class);
        r.setFindingsService(findings);
        r.run(SyntheticS74Drc01Notice.job());

        Map<String, Object> stored = completed(jdbc);
        String sections = (String) stored.get("sections");
        String note = sections;   // Section 13 (Internal Partner Note) is stored with the sections
        assertFalse(sections.contains("[[MISSING: notice_section]]"), sections);
        assertTrue(sections.contains("issued under Section 74"), "the executive summary names Section 74");
        assertTrue(note.contains("Stage template: scn_74"), note);
        assertTrue(note.contains("Section: Section 74"), note);
        assertFalse(note.contains("alias of drc-01"), note);
        // header facts read from the notice text
        assertTrue(sections.contains("SCN/74/SYN/2024-25/0117"), "notice number from the text");
        assertTrue(sections.contains("18-11-2024"), "issue date from the text");
        // the client's legal name in full, in the prayer too
        assertTrue(sections.contains("PRAYER: M/s Sahyadri Cement Depot Private Limited prays"), sections);
        assertFalse(sections.contains("M/s Sahyadri Cement Depot prays") || sections.contains("M/s Sahyadri Cement Depot has"), sections);

        ArgumentCaptor<List<DraftCheckResult>> checks = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Map<String, Object>> ctx = ArgumentCaptor.forClass(Map.class);
        verify(findings).storeForNewDraft(any(), any(), any(), checks.capture(), any(), ctx.capture());
        assertEquals("scn_74", ctx.getValue().get(V7DraftingPipelineService.CTX_STAGE));
        assertEquals("Section 74", ctx.getValue().get(V7DraftingPipelineService.CTX_NOTICE_SECTION));
        List<DraftFinding> header = DraftFindings.fromChecks(checks.getValue()).stream()
                .filter(f -> f.check().equals("FLAG_HEADER_READING_DISAGREES")).toList();
        assertEquals(1, header.size());
        assertEquals("warning", header.get(0).severity());
        String msg = header.get(0).message();
        assertTrue(msg.contains("classified this document as DRC-01 with no section"), msg);
        assertTrue(msg.contains("show cause notice under Section 74"), msg);
        assertTrue(msg.contains("Section 74 proceeding"), msg);
    }

    @Test
    void withoutADisagreementThereIsNoWarning() {
        NamedParameterJdbcTemplate jdbc = SyntheticS74Drc01Notice.db("scn_74");
        V7DraftRunner r = SyntheticS74Drc01Notice.runner(jdbc, 4494680.0);
        DraftFindingsService findings = mock(DraftFindingsService.class);
        r.setFindingsService(findings);
        r.run(SyntheticS74Drc01Notice.job());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<DraftCheckResult>> checks = ArgumentCaptor.forClass(List.class);
        verify(findings).storeForNewDraft(any(), any(), any(), checks.capture(), any(), any());
        assertTrue(checks.getValue().stream().noneMatch(c -> c.checkName().equals("FLAG_HEADER_READING_DISAGREES")));
    }

    @Test
    void theLaptopRunnerAndTheWebsiteReadTheSameHeader() {
        // the runner's bench header reader delegates to NoticeHeaderReader: one reading for both paths
        String text = SyntheticS74Drc01Notice.text();
        NoticeHeaderReader.Reading r = NoticeHeaderReader.read(text);
        assertEquals(r.section().value(), BenchNoticeHeader.section(text));
        assertEquals(r.noticeNumber(), BenchNoticeHeader.reference(text));
        assertEquals(r.issueDate(), BenchNoticeHeader.date(text));
        assertEquals(r.financialYear(), BenchNoticeHeader.financialYear(text));
    }

    @Test
    void theLegalNameIsRestoredWithItsSuffix() {
        String text = SyntheticS74Drc01Notice.text();
        KnownIdentifiers k = new KnownIdentifiers().add(AnonymisationMap.KIND_TAXPAYER_NAME, SyntheticS74Drc01Notice.LEGAL_NAME);
        V7DraftPipelineService.PreparedNotice n = V7DraftPipelineService.prepare(text, k);
        assertFalse(n.text().contains("Private Limited"), "the suffix went into the placeholder");
        String placeholder = n.map().entries().stream().filter(e -> e.kind().equals(AnonymisationMap.KIND_TAXPAYER_NAME))
                .findFirst().orElseThrow().placeholder();
        assertEquals("M/s " + SyntheticS74Drc01Notice.LEGAL_NAME, n.restore("M/s " + placeholder));

        // a notice that never writes the suffix: the firm's record gives the full legal name
        String short_ = text.replace(SyntheticS74Drc01Notice.LEGAL_NAME, "Sahyadri Cement Depot");
        V7DraftPipelineService.PreparedNotice s = V7DraftPipelineService.prepare(short_, k);
        List<String> values = new ArrayList<>();
        s.map().entries().forEach(e -> { if (e.kind().equals(AnonymisationMap.KIND_TAXPAYER_NAME)) values.add(e.value()); });
        assertEquals(List.of(SyntheticS74Drc01Notice.LEGAL_NAME), values);
    }
}
