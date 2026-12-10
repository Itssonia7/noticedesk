package com.noticedesk.api.service.citations;

import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.service.findings.DraftFinding;
import com.noticedesk.api.service.findings.DraftFindings;
import com.noticedesk.api.service.findings.FindingSeverity;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** What a draft shows for each stored library status and class (decisions of the firm, phase A2). Synthetic citations. */
class DraftCitationReportTest {

    static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-10T10:00:00Z");

    static LibraryCitation record(String text, String status) {
        LibraryCitation c = LibraryCitation.fresh("TPL-SYN", 3, "CARD-SYN", ReferenceClassifier.classify(text), NOW);
        return switch (status) {
            case "unchecked", "not_searchable" -> c;
            case "verified_manually" -> c.withManual(status, "user-1", "copy on file", "read", NOW);
            default -> c.withSearchResult(status, "partial".equals(status) ? "Example Traders vs State Of Gujarat on 3 March, 2020" : null,
                    "partial".equals(status) ? "Gujarat High Court" : null, "partial".equals(status) ? "2020-03-03" : null, null, null,
                    "partial".equals(status) ? "Name matched; mismatch in year (cited: 2023, IndianKanoon: 2020)" : "No judgment", 1, NOW);
        };
    }

    static final String CASE = "Example Traders v. State of Gujarat, 2023 (70) GSTL 123 (Guj HC)";
    static final String RULING = "In re Example Foods (AAR Karnataka)";

    static Stream<Arguments> rules() {
        return Stream.of(
                // citation, stored status, blocking findings, pending items, official items
                Arguments.of(CASE, "verified", 0, 0, 0),
                Arguments.of(CASE, "verified_manually", 0, 0, 0),
                Arguments.of(CASE, "not_found", 1, 0, 0),
                Arguments.of(CASE, "partial", 1, 0, 0),
                Arguments.of(CASE, "unchecked", 0, 1, 0),
                Arguments.of(RULING, "unchecked", 0, 1, 0),
                Arguments.of(RULING, "verified_manually", 0, 0, 0),
                Arguments.of("Section 16(4), CGST Act", "not_searchable", 0, 0, 1),
                Arguments.of("Circular No. 183/15/2022-GST [VERIFY]", "not_searchable", 0, 0, 1));
    }

    @ParameterizedTest(name = "{0} stored {1}")
    @MethodSource("rules")
    void eachStoredStatusGivesTheDecidedFinding(String text, String status, int blocking, int pending, int official) {
        DraftCitationReport r = DraftCitationReport.of(List.of(record(text, status)), List.of());
        List<DraftFinding> findings = DraftFindings.fromChecks(List.of(r.templateCheck(), r.pendingCheck(), r.officialCheck()));
        assertEquals(blocking, findings.stream().filter(DraftFinding::blocking).count(), findings.toString());
        assertEquals(pending, ((List<?>) r.pendingCheck().details().get("citations")).size());
        assertEquals(official, ((List<?>) r.officialCheck().details().get("references")).size());
        assertEquals(blocking + (pending > 0 ? 1 : 0) + (official > 0 ? 1 : 0), findings.size(), findings.toString());
    }

    @Test
    void theBlockingFindingNamesTheLibraryEntryAndWhatTheCheckFound() {
        DraftCitationReport r = DraftCitationReport.of(List.of(record(CASE, "partial")), List.of());
        DraftFinding f = DraftFindings.fromChecks(List.of(r.templateCheck())).get(0);
        assertTrue(f.blocking());
        assertEquals(FindingSeverity.BLOCKING, f.severity());
        assertTrue(f.message().contains("Template citation " + CASE), f.message());
        assertTrue(f.message().contains("library entry: card CARD-SYN, template TPL-SYN version 3"), f.message());
        assertTrue(f.message().contains("matched only partly"), f.message());
        assertTrue(f.message().contains("Example Traders vs State Of Gujarat on 3 March, 2020, Gujarat High Court, 2020-03-03"), f.message());
        assertTrue(f.message().contains("This is a library problem: fix it in the library entry or have a partner verify it."), f.message());

        DraftFinding nf = DraftFindings.fromChecks(List.of(DraftCitationReport.of(List.of(record(CASE, "not_found")), List.of())
                .templateCheck())).get(0);
        assertTrue(nf.message().contains("no judgment with this name was found on IndianKanoon"), nf.message());
    }

    @Test
    void pendingAndOfficialReferencesAreOneGroupedWarningEach_verifyMarkedFirst() {
        DraftCitationReport r = DraftCitationReport.of(List.of(
                        record(CASE, "unchecked"), record(RULING, "unchecked"), record("Section 16(4), CGST Act", "not_searchable"),
                        record("Circular No. 183/15/2022-GST [VERIFY]", "not_searchable")),
                List.of(new DraftCitationReport.AiReference(ReferenceClassifier.classify("Notification No. 14/2022-Central Tax"), "AI-written, issue #1"),
                        new DraftCitationReport.AiReference(ReferenceClassifier.classify("In re Other Foods (AAR Kerala)"), "AI-written, issue #2"),
                        new DraftCitationReport.AiReference(ReferenceClassifier.classify("Section 16(4) of the CGST Act"), "AI-written, issue #1")));
        List<DraftFinding> findings = DraftFindings.fromChecks(List.of(r.templateCheck(), r.pendingCheck(), r.officialCheck()));
        assertEquals(2, findings.size(), findings.toString());
        assertTrue(findings.stream().noneMatch(DraftFinding::blocking));

        DraftFinding pending = findings.stream().filter(f -> f.check().equals("CHECK_LIBRARY_CITATIONS_PENDING")).findFirst().orElseThrow();
        assertTrue(pending.message().startsWith("3 citation(s) in this reply are not yet verified in the library"), pending.message());
        assertTrue(pending.message().contains("not yet verified in the library"), pending.message());
        assertTrue(pending.message().contains("advance ruling, to be verified by a partner"), pending.message());

        DraftFinding official = findings.stream().filter(f -> f.check().equals("CHECK_OFFICIAL_REFERENCES")).findFirst().orElseThrow();
        assertTrue(official.message().startsWith("Official references used in this reply (not case law, not searched): marked to verify:"
                + " [VERIFY] Circular No. 183/15/2022-GST (circular)"), official.message());
        assertTrue(official.message().contains("statute: Section 16(4), CGST Act"), official.message());
        assertTrue(official.message().contains("notification: Notification No. 14/2022-Central Tax"), official.message());
        assertEquals(3, ((List<?>) r.officialCheck().details().get("references")).size(), "the AI's Section 16(4) is the template's key");
        assertEquals(FindingSeverity.WARNING, FindingSeverity.of("CHECK_LIBRARY_CITATIONS_PENDING"));
        assertEquals(FindingSeverity.WARNING, FindingSeverity.of("CHECK_OFFICIAL_REFERENCES"));
        assertTrue(FindingSeverity.GROUPED_WARNINGS.stream().noneMatch(FindingSeverity::isBlocking));
    }

    @Test
    void thePartnerNoteBlockCountsByClassAndStatusWithSearchesAndCost() {
        DraftCitationReport r = DraftCitationReport.of(List.of(record(CASE, "verified"), record(RULING, "unchecked"),
                record("Section 16(4), CGST Act", "not_searchable")), List.of());
        List<String> lines = r.partnerNoteLines(List.of(), 4, new BigDecimal("2.0"));
        assertEquals("Citations block: case law 1, advance ruling 1, statute 1.", lines.get(0));
        assertTrue(lines.get(1).contains("verified 1, unchecked 1"), lines.get(1));
        assertEquals("Citations block: IndianKanoon searches in this run: 4, cost Rs 2.00 (only AI-written case law is searched).",
                lines.get(lines.size() - 1));
        assertEquals(Map.of("verified", 1, "unchecked", 1), r.templateStatusCounts());
    }

    @Test
    void templateCaseLawGoesToTheCitationsTableWithAMappedStatus_officialReferencesDoNot() {
        DraftCitationReport r = DraftCitationReport.of(List.of(record(CASE, "verified_manually"), record("Section 16(4)", "not_searchable"),
                record("Example Chemicals v. Union of India", "not_found")), List.of());
        List<String> statuses = r.templateCitationRecords().stream().map(c -> c.status()).toList();
        assertEquals(List.of("VERIFIED", "NOT_FOUND"), statuses);
        DraftCheckResult t = r.templateCheck();
        assertEquals(2, t.details().get("total"));
    }
}
