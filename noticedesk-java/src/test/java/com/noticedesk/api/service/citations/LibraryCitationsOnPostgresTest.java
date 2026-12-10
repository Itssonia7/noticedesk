package com.noticedesk.api.service.citations;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.testsupport.PostgresRig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The citation library on real Postgres with V38 applied, as the app role (no tenant set: the catalogue is global like
 * reply_templates). Skipped unless {@code NOTICEDESK_TEST_PG_URL} is set ({@link PostgresRig}). Synthetic template.
 */
class LibraryCitationsOnPostgresTest {

    PostgresRig pg;
    JdbcLibraryCitationStore store;
    LibraryCitationService library;

    @BeforeEach
    void setUp() {
        pg = PostgresRig.start();
        store = new JdbcLibraryCitationStore(pg.jdbc, new ObjectMapper());
        library = new LibraryCitationService(store);
        pg.jdbc.update("""
                INSERT INTO reply_templates (template_id, version, card_id, status, blocks)
                VALUES ('TPL-SYN', 1, 'CARD-SYN', 'active', CAST(:blocks AS JSONB))""",
                Map.of("blocks", "[{\"id\":\"B1\",\"section\":6,\"html\":\"<p>Synthetic.</p>\",\"citations\":"
                        + "[\"Example Traders v. State of Gujarat, 2023 (70) GSTL 123 (Guj HC)\",\"Section 16(4)\","
                        + "\"In re Example Foods (AAR Karnataka)\"]}]"));
    }

    @AfterEach
    void tearDown() {
        if (pg != null) pg.close();
    }

    @Test
    void syncListUpdateAndManualWorkOnTheMigratedTable() {
        var r = library.sync();
        assertEquals(1, r.templates());
        assertEquals(3, r.added());
        assertEquals(3, store.list(null, null, null, false).size());
        assertEquals(1, store.list("not_searchable", null, null, false).size());
        assertEquals(1, store.list(null, "case_law", "CARD-SYN", false).size());

        LibraryCitation c = store.list(null, "case_law", null, false).get(0);
        store.update(c.withSearchResult("verified", "Example Traders vs State Of Gujarat on 3 March, 2023", "Gujarat High Court",
                "2023-03-03", "https://indiankanoon.org/doc/3/", "3", "Matched", 1, library.now()));
        LibraryCitation back = store.byId(c.citationId()).orElseThrow();
        assertEquals("verified", back.status());
        assertEquals(1, back.searchAttempts());
        assertEquals("indiankanoon", back.checkMethod());
        assertEquals(List.of(back.citationId()), store.byKey(c.normalisedKey()).stream().map(LibraryCitation::citationId).toList());

        LibraryCitation ruling = store.list(null, "advance_ruling", null, false).get(0);
        library.recordManual(ruling.citationId(), "verified_manually", "AAR order copy on file", "read by the partner", "user-1");
        assertEquals("verified_manually", store.byId(ruling.citationId()).orElseThrow().status());

        // the database refuses a manual verification without a source (V38 check constraint)
        assertThrows(Exception.class, () -> store.update(ruling.withManual("verified_manually", "u", null, "note", library.now())));

        // a second sync keeps everything; the template retired retires its records
        assertEquals(3, library.sync().kept());
        pg.jdbc.update("UPDATE reply_templates SET status = 'retired' WHERE template_id = 'TPL-SYN'", Map.of());
        assertEquals(3, library.sync().retired());
        assertEquals(0, store.list(null, null, null, false).size());
        assertEquals(3, store.list(null, null, null, true).size());
    }
}
