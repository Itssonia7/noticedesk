package com.noticedesk.api.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.model.matching.ReplyTemplate;
import com.noticedesk.api.model.matching.TemplateBlock;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.IssueChoiceService;
import com.noticedesk.api.service.MatchingLogStore;
import com.noticedesk.api.service.findings.DraftFindingsService;
import com.noticedesk.api.service.matching.CatalogueService;
import com.noticedesk.api.service.matching.TemplateFillService;
import com.noticedesk.api.testsupport.SyntheticUnsureNotices;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Phase A4, item 4: POST /v1/drafts/{id}/issues/{issue_no}/choose. Any signed-in member of the firm may choose (a staff
 * member here); the choice is recorded with who, when and the note; only a candidate or an entry shown for the draft is
 * accepted; a card whose ready draft is not valid for the notice is refused with the reason; a draft of another firm is
 * 404; nothing is regenerated and no model is called. The database is a mock holding one synthetic draft and its rows.
 */
class IssueChoiceRouteTest {

    private static final UUID FIRM = UUID.fromString("00000000-0000-4000-8000-00000000000a");
    private static final UUID OTHER_FIRM = UUID.fromString("00000000-0000-4000-8000-00000000000b");
    private static final String STAFF = "00000000-0000-4000-8000-0000000000c1";
    private static final UUID DRAFT = UUID.fromString("00000000-0000-4000-8000-0000000d4a01");
    private static final UUID NOTICE = UUID.fromString("00000000-0000-4000-8000-0000000a4a01");
    private static final String MATCH_ID = "00000000-0000-4000-8000-0000000a4a99";

    private final ObjectMapper om = new ObjectMapper();
    private final Map<Integer, Map<String, Object>> rows = new HashMap<>();
    private final List<Map<String, Object>> updates = new ArrayList<>();
    private TemplateFillService fill;
    private IssueChoiceController controller;
    private AuditService audit;

    @BeforeEach
    void setUp() throws Exception {
        rows.put(1, row("unsure", List.of(cand("NDK-901", "cancelled after the invoices", null),
                cand("NDK-902", "cancelled before the invoices", "period: the ready draft is valid from 01-04-2024"))));
        rows.put(4, row("partial", List.of()));
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForList(anyString(), anyMap())).thenAnswer(inv -> query(inv.getArgument(0), inv.getArgument(1)));
        when(jdbc.queryForList(eq(IssueChoiceService.CHOOSE_SQL), anyMap(), eq(Object.class))).thenAnswer(inv -> {
            updates.add(new HashMap<>(inv.getArgument(1)));
            return List.of("2026-12-11T10:00:00Z");
        });
        fill = new TemplateFillService(null, null, om);
        Map<String, IssueCard> cards = new LinkedHashMap<>();
        for (String id : List.of("NDK-901", "NDK-902", "NDK-905", "NDK-906")) {
            cards.put(id, new IssueCard(id, 1, "Title " + id, "s", List.of(), null, null, List.of(), List.of(), List.of(), null, "active",
                    null, null, null));
        }
        CatalogueService catalogue = mock(CatalogueService.class);
        when(catalogue.cardsById()).thenReturn(cards);
        DraftFindingsService findings = mock(DraftFindingsService.class);
        when(findings.noticeText(any(), any())).thenReturn(SyntheticUnsureNotices.godavari());
        IssueChoiceService service = new IssueChoiceService(jdbc, om);
        service.setTemplateFillService(fill);
        service.setCatalogueService(catalogue);
        service.setFindingsService(findings);
        audit = mock(AuditService.class);
        controller = new IssueChoiceController(jdbc, service, audit);
        TenantContextHolder.set(new AuthClaims(STAFF, FIRM.toString(), null, "staff"));
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private static Map<String, Object> cand(String id, String reason, String notValid) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("card_id", id);
        m.put("reason", reason);
        if (notValid != null) m.put("ready_draft_not_valid", notValid);
        return m;
    }

    private Map<String, Object> row(String status, List<Map<String, Object>> candidates) throws Exception {
        Map<String, Object> r = new HashMap<>();
        r.put("match_id", MATCH_ID);
        r.put("status", status);
        r.put("notice_paras", "[\"2\"]");
        r.put("facts", om.writeValueAsString(Map.of("period", "2021-22", "amount", "236400")));
        r.put("candidates", om.writeValueAsString(candidates));
        r.put("deciding_facts", om.writeValueAsString(List.of(SyntheticUnsureNotices.DECIDING_FACTS.get(0))));
        return r;
    }

    private List<Map<String, Object>> query(String sql, Map<String, Object> p) {
        boolean ours = FIRM.toString().equals(p.get("tid")) && DRAFT.equals(p.get("did"));
        if (sql.equals(IssueChoiceService.DRAFT_SQL)) return ours ? List.of(new HashMap<>(Map.of("notice_id", NOTICE))) : List.of();
        if (sql.equals(IssueChoiceService.ISSUE_SQL)) {
            Map<String, Object> r = rows.get((Integer) p.get("issueNo"));
            return ours && r != null ? List.of(r) : List.of();
        }
        if (sql.equals(IssueChoiceService.USER_SQL)) {
            return FIRM.toString().equals(p.get("tid")) && STAFF.equals(p.get("by")) ? List.of(new HashMap<>(Map.of("user_id", STAFF))) : List.of();
        }
        if (sql.equals(MatchingLogStore.SELECT_FOR_DRAFT_SQL)) {
            return ours ? List.of(new HashMap<>(Map.of("shortlist",
                    "{\"shown\": \"shortlist\", \"cards\": [{\"card_id\": \"NDK-901\"}, {\"card_id\": \"NDK-902\"}, {\"card_id\": \"NDK-905\"}]}")))
                    : List.of();
        }
        return List.of();
    }

    private Map<String, Object> choose(int issue, String card, Boolean newIssue, String note) {
        return controller.choose(DRAFT, issue, new IssueChoiceController.ChooseRequest(card, newIssue, note));
    }

    @Test
    void aMemberChoosesACandidate_recordedWithWhoAndNote_andNothingIsRegenerated() {
        Map<String, Object> out = choose(1, "NDK-901", null, "Cancellation order dated after the invoices; checked on the portal.");
        assertEquals(IssueChoiceService.STATUS_CHOSEN, out.get("status"));
        assertEquals("NDK-901", out.get("chosen_card_id"));
        assertEquals(STAFF, out.get("chosen_by"));
        assertEquals("2026-12-11T10:00:00Z", out.get("chosen_at"));
        assertEquals(1, updates.size());
        Map<String, Object> u = updates.get(0);
        assertEquals("chosen", u.get("status"));
        assertEquals("NDK-901", u.get("cardId"));
        assertEquals(STAFF, u.get("by"));
        assertEquals("Cancellation order dated after the invoices; checked on the portal.", u.get("note"));
        assertEquals(MATCH_ID, u.get("mid"));
        assertEquals(FIRM.toString(), u.get("tid"));
        @SuppressWarnings("unchecked")
        Map<String, Object> regen = (Map<String, Object>) out.get("regeneration");
        assertEquals(false, regen.get("available"));
        assertEquals("ai_partial", regen.get("writer"), "no ready draft for NDK-901: the partial writer would write it");
        assertEquals("2021-22", regen.get("period"));
        assertEquals(List.of(SyntheticUnsureNotices.DECIDING_FACTS.get(0)), regen.get("deciding_facts"));
        assertTrue(regen.get("finding").toString().startsWith("CHECK_UNSURE_RESOLVED#issue-1 stays open until the reply text"));
        verify(audit).emit(eq(FIRM.toString()), eq(STAFF), eq("draft.issue_chosen"), eq("drafts"), eq(DRAFT.toString()), anyMap());
    }

    @Test
    void aCardWithAValidReadyDraft_wouldBeFilledFromIt() {
        fill.registerInMemoryTemplate(new ReplyTemplate("TPL-NDK-905", 1, "NDK-905", LocalDate.of(2017, 7, 1), null, "active",
                List.of(new TemplateBlock("B", 4, "<p>x</p>", List.of(), null)), List.of(), List.of(), "S.", List.of(), null, null, null));
        Map<String, Object> out = choose(1, "NDK-905", null, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> regen = (Map<String, Object>) out.get("regeneration");
        assertEquals("template_code", regen.get("writer"));
        assertEquals(Map.of("template_id", "TPL-NDK-905", "version", 1), regen.get("ready_draft"));
        assertNull(out.get("note"));
    }

    @Test
    void aNewIssue_isChosenNew() {
        Map<String, Object> out = choose(1, null, true, "Neither entry fits: a fresh reply is needed.");
        assertEquals(IssueChoiceService.STATUS_CHOSEN_NEW, out.get("status"));
        assertNull(out.get("chosen_card_id"));
        assertEquals("chosen_new", updates.get(0).get("status"));
        assertNull(updates.get(0).get("cardId"));
        @SuppressWarnings("unchecked")
        Map<String, Object> regen = (Map<String, Object>) out.get("regeneration");
        assertEquals("ai_new_issue", regen.get("writer"));
    }

    @Test
    void aDraftOfAnotherFirm_is404() {
        TenantContextHolder.set(new AuthClaims(STAFF, OTHER_FIRM.toString(), null, "partner"));
        assertThrows(NotFoundException.class, () -> choose(1, "NDK-901", null, "x"));
        assertTrue(updates.isEmpty());
    }

    @Test
    void anIssueThatIsNotOnTheDraft_is404() {
        assertThrows(NotFoundException.class, () -> choose(9, "NDK-901", null, "x"));
    }

    @Test
    void aCardNeitherACandidateNorShown_isRefused() {
        AppException e = assertThrows(AppException.class, () -> choose(1, "NDK-906", null, "x"));
        assertEquals(422, e.getHttpStatus());
        assertEquals("entry NDK-906 was not among the candidates of issue 1 or the entries shown for this draft", e.getMessage());
        assertTrue(updates.isEmpty());
    }

    @Test
    void aShownEntryThatIsNotACandidate_isAccepted() {
        assertEquals("chosen", choose(1, "NDK-905", null, "x").get("status"));
    }

    @Test
    void aCandidateWhoseReadyDraftIsNotValid_isRefusedWithTheReason() {
        AppException e = assertThrows(AppException.class, () -> choose(1, "NDK-902", null, "x"));
        assertEquals(422, e.getHttpStatus());
        assertEquals("the ready draft of entry NDK-902 is not valid for this notice: period: the ready draft is valid from 01-04-2024",
                e.getMessage());
        assertTrue(updates.isEmpty());
    }

    @Test
    void aShownEntryWhoseReadyDraftIsNotValidForTheNotice_isRefusedWithTheReason() {
        fill.registerInMemoryTemplate(new ReplyTemplate("TPL-NDK-905", 1, "NDK-905", LocalDate.of(2024, 4, 1), null, "active",
                List.of(new TemplateBlock("B", 4, "<p>x</p>", List.of(), null)), List.of(), List.of(), "S.", List.of(), null, null, null));
        AppException e = assertThrows(AppException.class, () -> choose(1, "NDK-905", null, "x"));
        assertEquals(422, e.getHttpStatus());
        assertTrue(e.getMessage().startsWith("the ready draft of entry NDK-905 is not valid for this notice: period"), e.getMessage());
    }

    @Test
    void anIssueThatIsNotUnsure_is409() {
        AppException e = assertThrows(AppException.class, () -> choose(4, "NDK-901", null, "x"));
        assertEquals(409, e.getHttpStatus());
    }

    @Test
    void neitherOrBothOfACardAndANewIssue_is422() {
        assertEquals(422, assertThrows(AppException.class, () -> choose(1, null, null, "x")).getHttpStatus());
        assertEquals(422, assertThrows(AppException.class, () -> choose(1, "NDK-901", true, "x")).getHttpStatus());
        assertEquals(422, assertThrows(AppException.class, () -> controller.choose(DRAFT, 1, null)).getHttpStatus());
    }

    @Test
    void aChoiceMayBeRemade() throws Exception {
        rows.put(1, row("chosen", List.of(cand("NDK-901", "a", null), cand("NDK-905", "b", null))));
        assertEquals("chosen", choose(1, "NDK-905", null, "changed my mind").get("status"));
    }

    @Test
    void notSignedIn_is401() {
        TenantContextHolder.clear();
        assertEquals(401, assertThrows(AppException.class, () -> choose(1, "NDK-901", null, "x")).getHttpStatus());
    }
}
