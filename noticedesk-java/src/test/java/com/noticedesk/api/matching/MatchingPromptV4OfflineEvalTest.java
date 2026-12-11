package com.noticedesk.api.matching;

import com.noticedesk.api.agent.IssueMatchingAgent;
import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.service.matching.CatalogueService;
import com.noticedesk.api.service.matching.NoticeObjections;
import com.noticedesk.api.testsupport.SyntheticUnsureNotices;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase A4, offline (no model call, no cost): the full v3 and v4 matching prompts rendered for the two synthetic notices
 * of {@link SyntheticUnsureNotices} with a synthetic shortlist of sibling cards, exactly as the matching call would send
 * them (system prompt = the rules; user message = shortlist, objections block under v4, notice). Asserts: the three
 * passages of v3 that forced a pick between sibling cards are absent from v4; the unsure contract is present; v4 keeps
 * every other line of v3; the objections block is in the v4 user message (never the system prompt) and lists every
 * objection the code counts; v4 is at most 3% larger than v3. What a real model does with these instructions is NOT
 * tested here: that needs the paid run of docs/website-live-test.md.
 */
class MatchingPromptV4OfflineEvalTest {

    /** The three forcing passages of v3 (lines 43, 78 and 246 of issue_matching_v3.md). */
    static final String FORCING_43 = "Do not return a list of candidates as the answer. Being unsure between two sibling cards is NOT a reason"
            + " to leave `card_id` null or to call the match partial: pick the one whose DECISIVE facts match and put the other in"
            + " `alternates`.";
    static final String FORCING_78 = "If every DECISIVE fact is present, the status is `\"full\"` even when the notice's amounts, DIN,"
            + " dates of hearing or annexures are missing, and even when alternates exist. Doubt, a shortlist, a missing amount, a"
            + " missing annexure or an absent CLIENT fact is never a reason for `\"partial\"`.";
    static final String FORCING_246 = "every issue whose DECISIVE facts are all present is `\"full\"`.";

    private static String rules(String file) {
        return IssueMatchingAgent.renderPrompts(file, null, "scn_73", "")[0];
    }

    /** Synthetic sibling cards (fictional summaries) for the three ambiguous objections, rendered as the shortlist is. */
    private static String shortlist() {
        List<IssueCard> cards = new ArrayList<>();
        String[][] pairs = {
                {"NDK-901", "Supplier registration cancelled after the invoice dates", "NDK-902", "Supplier registration cancelled before the invoice dates"},
                {"NDK-911", "Credit on supplier credit notes reversed before the notice", "NDK-912", "Credit on supplier credit notes never reversed"},
                {"NDK-921", "GTA freight: agency did not opt for forward charge", "NDK-922", "GTA freight: agency opted for forward charge"}};
        for (String[] p : pairs) {
            cards.add(card(p[0], p[1], "Not this if the opposite fact holds (use " + p[2] + ")"));
            cards.add(card(p[2], p[3], "Not this if the opposite fact holds (use " + p[0] + ")"));
        }
        return new CatalogueService(null, null, null).renderShortlistText(cards, List.of());
    }

    private static IssueCard card(String id, String title, String notThisIf) {
        return new IssueCard(id, 1, title, "ALLEGES: synthetic. DECISIVE: Section 73 SCN. CLIENT: the deciding fact. DEFENCE: synthetic.",
                List.of("73"), null, null, List.of("scn_73"), List.of(), List.of(notThisIf), null, "active", null, null, null);
    }

    @Test
    void theForcingPassagesAreInV3_andAbsentFromV4() {
        String v3 = rules(IssueMatchingAgent.PROMPT_FILE);
        String v4 = rules(IssueMatchingAgent.PROMPT_FILE_V4);
        for (String forcing : List.of(FORCING_43, FORCING_78, FORCING_246)) {
            assertTrue(v3.contains(forcing), "v3 has: " + forcing);
            assertFalse(v4.contains(forcing), "v4 must not have: " + forcing);
        }
        assertFalse(v4.contains("pick the one whose DECISIVE facts match and put the other in `alternates`"));
        assertFalse(v4.contains("and even when alternates exist"));
    }

    @Test
    void theUnsureContractIsInV4() {
        String v4 = rules(IssueMatchingAgent.PROMPT_FILE_V4);
        assertTrue(v4.startsWith("# System Prompt: GST Issue Matching Agent (v4.0)"));
        assertTrue(v4.contains("When two or three shown cards plausibly fit and the notice does not state the fact that decides between"
                + " them, the status is `\"unsure\"`: `card_id` null, `alternates` `[]`, `candidates` = 2 or 3 `{\"card_id\", \"why\"}`,"
                + " most likely first"));
        assertTrue(v4.contains("`deciding_facts` = the fact(s) that would settle the choice, each a question a CA can answer from the"
                + " client's file"));
        assertTrue(v4.contains("Never prefer a card because it is listed first, more general or more specific."));
        assertTrue(v4.contains("`\"full\"`: a card exists whose DECISIVE facts are ALL stated in the notice"));
        assertTrue(v4.contains("- `\"unsure\"`: siblings fit and the deciding fact is not in the notice (rule 2). `card_id` is `null`."));
        assertTrue(v4.contains("An `\"unsure\"` issue has `\"card_id\": null`, `\"alternates\": []`, `\"candidates\": [{\"card_id\": \"...\","
                + " \"why\": \"...\"}, ...]`, `\"deciding_facts\": [\"...?\"]`"));
        assertTrue(v4.contains("every `\"unsure\"` has 2 or 3 shown `candidates` and at least one `deciding_facts` question"));
        // none and partial keep their v3 meaning, word for word
        String none = "   - `\"none\"`: no card in the catalogue covers the ground. `card_id` is `null`.";
        String partial = "   - `\"partial\"`: the ground is the card's ground, but at least one DECISIVE fact is absent from or contradicted"
                + " by the notice";
        assertTrue(v4.contains(none) && rules(IssueMatchingAgent.PROMPT_FILE).contains(none));
        assertTrue(v4.contains(partial) && rules(IssueMatchingAgent.PROMPT_FILE).contains(partial));
        // no requirement to quote evidence is added (a later phase): "evidence" appears exactly as often as in v3
        assertEquals(rules(IssueMatchingAgent.PROMPT_FILE).split("evidence", -1).length, v4.split("evidence", -1).length);
    }

    @Test
    void v4KeepsEveryOtherLineOfV3_theChangeIsLocal() {
        List<String> v3 = Arrays.asList(rules(IssueMatchingAgent.PROMPT_FILE).split("\n", -1));
        Set<String> v4 = new LinkedHashSet<>(Arrays.asList(rules(IssueMatchingAgent.PROMPT_FILE_V4).split("\n", -1)));
        List<String> changed = new ArrayList<>();
        for (String line : v3) if (!v4.contains(line)) changed.add(line);
        // the title, the rule 2 heading, the forcing passages and the lines that named "full" / untestable / date "cannot test"
        assertEquals(10, changed.size(), "v3 lines changed in v4:\n" + String.join("\n", changed));
        int added = rules(IssueMatchingAgent.PROMPT_FILE_V4).split("\n", -1).length - v3.size();
        assertEquals(2, added, "two lines added: the unsure status and the unsure output contract");
    }

    @Test
    void v4IsWithinThreePercentOfV3() {
        int v3 = rules(IssueMatchingAgent.PROMPT_FILE).length();
        int v4 = rules(IssueMatchingAgent.PROMPT_FILE_V4).length();
        double growth = (v4 - v3) * 100.0 / v3;
        System.out.printf("matching prompt size: v3 %d chars (~%d tokens), v4 %d chars (~%d tokens), +%.2f%%%n", v3, v3 / 4, v4, v4 / 4, growth);
        assertTrue(growth <= 3.0, "v4 grew by " + growth + "%");
    }

    @Test
    void theSection73Notice_userMessageListsEverySevenObjections_underV4Only() {
        String text = SyntheticUnsureNotices.godavari();
        String[] v4 = IssueMatchingAgent.renderPrompts(IssueMatchingAgent.PROMPT_FILE_V4, shortlist(), "scn_73", text);
        String[] v3 = IssueMatchingAgent.renderPrompts(IssueMatchingAgent.PROMPT_FILE, shortlist(), "scn_73", text);
        assertEquals(rules(IssueMatchingAgent.PROMPT_FILE_V4), v4[0], "the system prompt is the rules alone (cached across notices)");
        assertFalse(v4[0].contains("OBJECTIONS COUNTED BY CODE"));
        String user = v4[1];
        assertTrue(user.startsWith("=== GST ISSUE CARD CATALOGUE (Total Cards: 6) ==="), "the shortlist first");
        assertTrue(user.contains("OBJECTIONS COUNTED BY CODE IN THIS NOTICE (7):"), user);
        NoticeObjections.Reading reading = NoticeObjections.read(text);
        assertEquals(7, reading.objections().size());
        for (int n = 1; n <= 7; n++) {
            assertTrue(user.contains("- Objection " + n + " | paragraph " + (n + 1) + " | "), "Objection " + n + " listed:\n" + user);
        }
        assertTrue(user.contains("- Objection 7 | paragraph 8 | \"Penalty") && user.matches("(?s).*- Objection 7 \\| paragraph 8 \\|[^\\n]*penalty, Rs.*"),
                "the penalty objection with its amount by kind");
        assertTrue(user.contains("- Objection 6 | paragraph 7 | \"Interest on delayed payment of tax"));
        assertTrue(user.contains("interest, Rs 38,650"));
        assertTrue(user.contains(IssueMatchingAgent.OBJECTIONS_INSTRUCTION));
        assertTrue(user.indexOf("OBJECTIONS COUNTED BY CODE") < user.indexOf("FULL NOTICE OCR TEXT:"));
        assertTrue(user.endsWith(text));
        // v3: the user message as before (no block), the same shortlist and notice
        assertFalse(v3[1].contains("OBJECTIONS COUNTED BY CODE"));
        assertEquals(shortlist() + "\n\nNOTICE TYPE FROM TRIAGE: scn_73\n\nFULL NOTICE OCR TEXT:\n" + text, v3[1]);
    }

    @Test
    void theSection74Notice_userMessageListsTheFiveGrounds_notTheDefects() {
        String text = SyntheticUnsureNotices.tapti();
        String user = IssueMatchingAgent.renderPrompts(IssueMatchingAgent.PROMPT_FILE_V4, shortlist(), "scn_74", text)[1];
        assertTrue(user.contains("OBJECTIONS COUNTED BY CODE IN THIS NOTICE (5):"), user);
        for (int n = 1; n <= 5; n++) {
            assertTrue(user.contains("- Ground " + n + " | paragraph " + (n + 1) + " | "), "Ground " + n + " listed:\n" + user);
        }
        assertTrue(user.contains("- Ground 1 | paragraph 2 | \"ITC on invoices without receipt of goods"));
        assertFalse(user.contains("DIN"
                + " missing |"), "a procedural defect is not an objection for this count");
        // the two defects stay visible in the notice text for the defect checklist
        assertTrue(user.contains("DIN: [____]") && user.contains("Personal hearing: NA."));
    }

    @Test
    void withoutAShortlist_theBlockStillOpensTheUserMessage_neverTheSystemPrompt() {
        String text = SyntheticUnsureNotices.godavari();
        String[] p = IssueMatchingAgent.renderPrompts(IssueMatchingAgent.PROMPT_FILE_V4, null, "scn_73", text);
        assertFalse(p[0].contains("OBJECTIONS COUNTED BY CODE"));
        assertTrue(p[1].startsWith("OBJECTIONS COUNTED BY CODE IN THIS NOTICE (7):"));
    }
}
