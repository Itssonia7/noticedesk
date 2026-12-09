package com.noticedesk.api.workflow;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.matching.CatalogueService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * With no active issue cards the draft stops before any model call with a message that says so, gives the cards on
 * file by status and the setting / steps that load the catalogue (it used to fail later about the shortlist title pass).
 */
class EmptyCataloguePreflightTest {

    private static DraftPreflightChecks checks(CatalogueService catalogue, NamedParameterJdbcTemplate jdbc) {
        AppProperties p = new AppProperties();
        DraftPreflightChecks c = new DraftPreflightChecks(mock(V7DraftRunner.class), p, new ApiUsageLogService(null, p), null, jdbc, null);
        c.setCatalogue(catalogue);
        return c;
    }

    @Test
    void noActiveCardsGivesTheCountsByStatusAndHowToLoadThem() {
        CatalogueService catalogue = mock(CatalogueService.class);
        when(catalogue.getActiveCards()).thenReturn(List.of());
        when(catalogue.learnedCardsForMatching()).thenReturn(List.of());
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForList(contains("FROM issue_cards GROUP BY status"), anyMap()))
                .thenReturn(List.of(Map.of("status", "draft", "n", 20), Map.of("status", "retired", "n", 2)));

        String m = checks(catalogue, jdbc).emptyCatalogueProblem();
        assertNotNull(m);
        assertTrue(m.contains("no active issue cards are loaded"), m);
        assertTrue(m.contains("draft 20, retired 2"), m);
        assertTrue(m.contains("PRIVATE_SEED_DIR") && m.contains("SPRING_PROFILES_ACTIVE=private-seed"), m);
        assertTrue(m.contains("ALLOW_DRAFT_CARDS=true"), "only draft cards on file: says why they are not used: " + m);
        assertTrue(m.contains("No model call was made (cost INR 0)"), m);
        assertFalse(m.toLowerCase().contains("shortlist"), m);
    }

    @Test
    void anEmptyTableSaysNoneOnFile() {
        CatalogueService catalogue = mock(CatalogueService.class);
        when(catalogue.getActiveCards()).thenReturn(List.of());
        when(catalogue.learnedCardsForMatching()).thenReturn(List.of());
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForList(anyString(), anyMap())).thenReturn(List.of());
        assertTrue(checks(catalogue, jdbc).emptyCatalogueProblem().contains("none on file"));
    }

    @Test
    void cardsAvailableMeansNoProblem() {
        CatalogueService catalogue = mock(CatalogueService.class);
        when(catalogue.getActiveCards()).thenReturn(List.of(mock(IssueCard.class)));
        assertNull(checks(catalogue, mock(NamedParameterJdbcTemplate.class)).emptyCatalogueProblem());
    }
}
