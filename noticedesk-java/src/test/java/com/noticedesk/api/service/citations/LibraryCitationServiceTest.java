package com.noticedesk.api.service.citations;

import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.model.matching.ReplyTemplate;
import com.noticedesk.api.model.matching.TemplateBlock;
import com.noticedesk.api.service.citations.TemplateCitationExtractor.TemplateCitation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** The template citation library: extraction, sync (new, kept, retired, results kept by key) and manual records. Synthetic templates. */
class LibraryCitationServiceTest {

    static final String CASE_A = "Example Traders v. State of Gujarat, 2023 (70) GSTL 123 (Guj HC)";
    static final String CASE_B = "Example Chemicals v. Union of India (2019) 5 SCC 1";
    static final String RULING = "In re Example Foods (AAR Karnataka)";
    static final String SECTION = "Section 16(4), CGST Act";
    static final String CIRCULAR = "Circular No. 183/15/2022-GST dated 27.12.2022 [VERIFY]";

    InMemoryLibraryCitationStore store;
    LibraryCitationService library;

    @BeforeEach
    void setUp() {
        store = new InMemoryLibraryCitationStore();
        library = new LibraryCitationService(store, Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), ZoneOffset.UTC));
    }

    static ReplyTemplate template(String id, int version, String card, List<String>... blockCitations) {
        List<TemplateBlock> blocks = new java.util.ArrayList<>();
        for (int i = 0; i < blockCitations.length; i++) {
            blocks.add(new TemplateBlock("BLK-" + i, 6, "<p>Synthetic block " + i + ".</p>", blockCitations[i], null));
        }
        return new ReplyTemplate(id, version, card, null, null, "active", blocks, List.of(), List.of(), null, List.of(), null, null, null);
    }

    private Map<String, LibraryCitation> byText() {
        return store.rows.values().stream().collect(Collectors.toMap(LibraryCitation::citationText, c -> c, (a, b) -> a));
    }

    @Test
    void theExtractorListsEveryBlockCitationOnceByKeyWithItsClass() {
        ReplyTemplate t = template("TPL-1", 1, "CARD-1", List.of(CASE_A, SECTION, CIRCULAR),
                List.of("Example Traders vs State of Gujarat", RULING, " ", "CIT-001"));
        List<TemplateCitation> cites = TemplateCitationExtractor.fromTemplate(t);
        assertEquals(List.of(CASE_A, SECTION, CIRCULAR, RULING, "CIT-001"),
                cites.stream().map(c -> c.reference().raw()).toList(), "the second spelling of case A is the same key");
        assertEquals(List.of(ReferenceClass.CASE_LAW, ReferenceClass.STATUTE, ReferenceClass.CIRCULAR, ReferenceClass.ADVANCE_RULING,
                ReferenceClass.OTHER), cites.stream().map(c -> c.reference().refClass()).toList());
        assertTrue(cites.get(2).reference().verifyMarker());
        assertEquals("BLK-1", cites.get(3).blockId());
    }

    @Test
    void syncInsertsUncheckedCaseLawAndNotSearchableOfficialReferences() {
        var r = library.sync(List.of(template("TPL-1", 1, "CARD-1", List.of(CASE_A, SECTION, CIRCULAR, RULING))));
        assertEquals(4, r.added());
        Map<String, LibraryCitation> rows = byText();
        assertEquals("unchecked", rows.get(CASE_A).status());
        assertEquals("case_law", rows.get(CASE_A).refClass());
        assertEquals("unchecked", rows.get(RULING).status());
        assertEquals("advance_ruling", rows.get(RULING).refClass());
        assertEquals("not_searchable", rows.get(SECTION).status());
        assertEquals("classifier", rows.get(SECTION).checkMethod());
        assertEquals("not_searchable", rows.get(CIRCULAR).status());
        assertTrue(rows.get(CIRCULAR).verifyMarker());
        assertEquals("CARD-1", rows.get(CASE_A).cardId());

        // a second sync of the same template changes nothing
        var again = library.sync(List.of(template("TPL-1", 1, "CARD-1", List.of(CASE_A, SECTION, CIRCULAR, RULING))));
        assertEquals(0, again.added());
        assertEquals(4, again.kept());
        assertEquals(4, store.rows.size());
    }

    @Test
    void aChangedTemplateRetiresTheCitationsNoLongerPresent_andANewVersionKeepsResultsByKey() {
        library.sync(List.of(template("TPL-1", 1, "CARD-1", List.of(CASE_A, CASE_B))));
        LibraryCitation a = byText().get(CASE_A);
        store.update(a.withSearchResult("verified", "Example Traders vs State Of Gujarat on 3 March, 2023", "Gujarat High Court",
                "2023-03-03", "https://indiankanoon.org/doc/3/", "3", "Matched", 1, library.now()));

        // the text of version 1 changes: case B is gone, a section is added
        var r = library.sync(List.of(template("TPL-1", 1, "CARD-1", List.of(CASE_A, SECTION))));
        assertEquals(1, r.added());
        assertEquals(1, r.retired());
        assertNotNull(byText().get(CASE_B).retiredAt());
        assertEquals("verified", byText().get(CASE_A).status(), "the result stays");

        // version 2 replaces version 1: v1's records are retired, v2's case A is added WITH the stored result, no search
        var v2 = library.sync(List.of(template("TPL-1", 2, "CARD-1", List.of("Example Traders vs. State of Gujarat", SECTION))));
        assertEquals(2, v2.added());
        assertEquals(1, v2.addedWithStoredResult());
        LibraryCitation v2a = store.forTemplate("TPL-1", 2).stream().filter(c -> c.refClass().equals("case_law")).findFirst().orElseThrow();
        assertEquals("verified", v2a.status());
        assertEquals("copied", v2a.checkMethod());
        assertEquals("https://indiankanoon.org/doc/3/", v2a.matchedUrl());
        assertTrue(store.forTemplate("TPL-1", 1).stream().allMatch(LibraryCitation::retired));

        // version 1 back with case B: both its records are restored (no new record), version 2's are retired
        var back = library.sync(List.of(template("TPL-1", 1, "CARD-1", List.of(CASE_A, CASE_B))));
        assertEquals(2, back.restored(), back.toString());
        assertEquals(0, back.added(), back.toString());
        assertTrue(store.forTemplate("TPL-1", 2).stream().allMatch(LibraryCitation::retired));
        assertEquals("verified", byText().get(CASE_A).status());
    }

    @Test
    void lookupUsesTheStoredRecord_elseAResultOfTheSameKey_elseUnchecked() {
        library.sync(List.of(template("TPL-1", 1, "CARD-1", List.of(CASE_A))));
        TemplateCitation inV1 = TemplateCitationExtractor.fromTemplate(template("TPL-1", 1, "CARD-1", List.of(CASE_A))).get(0);
        assertEquals("unchecked", library.lookup(inV1).status());

        LibraryCitation a = byText().get(CASE_A);
        store.update(a.withSearchResult("not_found", null, null, null, null, null, "No judgment", 2, library.now()));
        assertEquals("not_found", library.lookup(inV1).status());

        // a template version the library has not listed yet: the result stored for the same key
        TemplateCitation inV9 = TemplateCitationExtractor.fromTemplate(template("TPL-1", 9, "CARD-1", List.of(CASE_A))).get(0);
        assertEquals("not_found", library.lookup(inV9).status());
        // nothing known: unchecked; a statute: not_searchable; nothing written by a lookup
        int before = store.rows.size();
        TemplateCitation other = TemplateCitationExtractor.fromTemplate(template("TPL-2", 1, "CARD-2", List.of(CASE_B, SECTION))).get(0);
        assertEquals("unchecked", library.lookup(other).status());
        assertEquals("not_searchable", library.lookup(
                TemplateCitationExtractor.fromTemplate(template("TPL-2", 1, "CARD-2", List.of(SECTION))).get(0)).status());
        assertEquals(before, store.rows.size());
    }

    @Test
    void aManualVerificationNeedsASourceAndANote_andAppliesToEveryLiveRecordOfTheKey() {
        library.sync(List.of(template("TPL-1", 1, "CARD-1", List.of(RULING)), template("TPL-9", 1, "CARD-9", List.of(RULING))));
        LibraryCitation r = byText().get(RULING);
        assertThrows(AppValidationException.class, () -> library.recordManual(r.citationId(), "verified_manually", null, "checked", "u1"));
        assertThrows(AppValidationException.class, () -> library.recordManual(r.citationId(), "verified_manually", "AAR order copy", " ", "u1"));
        assertThrows(AppValidationException.class, () -> library.recordManual(r.citationId(), "verified", "x", "y", "u1"));

        List<LibraryCitation> changed = library.recordManual(r.citationId(), "verified_manually",
                "AAR Karnataka order, copy on file", "ruling text read by the partner", "u1");
        assertEquals(2, changed.size());
        assertTrue(store.rows.values().stream().allMatch(c -> "verified_manually".equals(c.status())
                && "u1".equals(c.manualBy()) && c.manualAt() != null && "manual".equals(c.checkMethod())));

        // not_found confirmed: note required, source optional
        assertThrows(AppValidationException.class, () -> library.recordManual(r.citationId(), "not_found", null, null, "u1"));
        library.recordManual(r.citationId(), "not_found", null, "no such ruling exists", "u2");
        assertTrue(store.rows.values().stream().allMatch(c -> "not_found".equals(c.status())));
    }
}
