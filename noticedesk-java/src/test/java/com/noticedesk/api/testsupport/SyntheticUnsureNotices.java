package com.noticedesk.api.testsupport;

import com.noticedesk.api.agent.DraftingAgent.DraftingInput;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedNoticeInfo;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchingResult;
import com.noticedesk.api.agent.IssueMatchingAgent.UnsureCandidate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * The two synthetic notices of phase A4 (fictional names, GSTINs from {@code .githooks/allowed_ids.txt}, made-up figures)
 * and matcher answers shaped as the v4 prompt asks for.
 * <ul>
 *   <li>{@code notice_s73_godavari.txt}: a Section 73 show cause notice with seven numbered objections, the seventh a
 *       penalty objection. Three objections sit between sibling cards and the notice does not state the deciding fact:
 *       Objection 1 (supplier's registration cancelled: before or after the invoice date?), Objection 2 (ITC on credit
 *       notes: reversed before the notice?) and Objection 3 (freight to a goods transport agency: did the agency opt to
 *       pay tax under forward charge?).</li>
 *   <li>{@code notice_s74_tapti.txt}: a Section 74 show cause notice with five grounds of demand and two defects visible
 *       in the document (a DIN placeholder on a central-tax notice, and no personal hearing offered).</li>
 * </ul>
 */
public final class SyntheticUnsureNotices {

    public static final String GODAVARI_PATH = "src/test/resources/synthetic/notice_s73_godavari.txt";
    public static final String TAPTI_PATH = "src/test/resources/synthetic/notice_s74_tapti.txt";
    public static final String GODAVARI_GSTIN = "27IIIJJ1234I1Z9";
    public static final String TAPTI_GSTIN = "24KKKLL5678K1Z3";
    /** Demand clause (a) of the Section 73 notice: tax / ITC of Objections 1 to 5. */
    public static final double GODAVARI_TAX = 990_600d;
    /** Demand clause (a) of the Section 74 notice. */
    public static final double TAPTI_TAX = 2_748_800d;

    /** The three sibling pairs of the Section 73 notice (Objections 1, 2 and 3), most likely first. */
    public static final List<List<String>> SIBLING_PAIRS = List.of(
            List.of("NDK-901", "NDK-902"), List.of("NDK-911", "NDK-912"), List.of("NDK-921", "NDK-922"));
    public static final List<String> DECIDING_FACTS = List.of(
            "Was the supplier's registration cancelled before or after the dates of the invoices?",
            "Was the credit on the credit notes reversed before the notice was issued?",
            "Did the goods transport agency opt to pay tax under forward charge for FY 2021-22?");

    private SyntheticUnsureNotices() {}

    public static String godavari() {
        return read(GODAVARI_PATH);
    }

    public static String tapti() {
        return read(TAPTI_PATH);
    }

    private static String read(String path) {
        try {
            return Files.readString(Path.of(path));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Map<String, Object> facts(String period, String section, String amount) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("period", period);
        if (section != null) f.put("legal_section", section);
        if (amount != null) f.put("amount", amount);
        return f;
    }

    /** An unsure issue between {@code ids} (reasons "fits if ..."), deciding {@code question}. */
    public static MatchedIssue unsure(int no, List<String> ids, String question, String section, String amount, List<String> paras) {
        List<UnsureCandidate> c = new ArrayList<>();
        for (String id : ids) c.add(new UnsureCandidate(id, "fits if the deciding fact goes the " + id + " way", null));
        return new MatchedIssue(no, "unsure", "demand", List.of(), List.of(), "siblings; the deciding fact is not in the notice",
                List.of(), facts("2021-22", section, amount), paras, List.of(), List.of(), null, c, List.of(question));
    }

    public static MatchedIssue partial(int no, String kind, String card, String section, String amount, List<String> paras) {
        return new MatchedIssue(no, "partial", kind, List.of(card), List.of(), "synthetic", List.of(), facts("2021-22", section, amount),
                paras, List.of(), List.of(), null);
    }

    /** The answer for the Section 73 notice: Objections 1 to 3 unsure between sibling pairs, 4 to 7 partial matches. */
    public static List<MatchedIssue> godavariIssues() {
        return List.of(
                unsure(1, SIBLING_PAIRS.get(0), DECIDING_FACTS.get(0), "Section 16(2)(c)", "236400", List.of("2")),
                unsure(2, SIBLING_PAIRS.get(1), DECIDING_FACTS.get(1), "Section 16(2)", "340200", List.of("3")),
                unsure(3, SIBLING_PAIRS.get(2), DECIDING_FACTS.get(2), "Section 9(3)", "137000", List.of("4")),
                partial(4, "demand", "NDK-931", "Section 16(4)", "112800", List.of("5")),
                partial(5, "demand", "NDK-941", "Section 16(2)(aa)", "164200", List.of("6")),
                partial(6, "demand", "NDK-951", "Section 50(1)", "38650", List.of("7")),
                partial(7, "demand", "NDK-961", "Section 73(9) and Section 125", "124060", List.of("8")));
    }

    public static MatchedNoticeInfo godavariNotice() {
        return new MatchedNoticeInfo("ADJ/NSK/GST/2025-26/0418", "20250912MH0000P4Q8R2", "12-09-2025", "30 days", "2021-22", "2021-22",
                GODAVARI_TAX, "Deputy Commissioner of State Tax", GODAVARI_GSTIN);
    }

    public static MatchingResult matching(List<MatchedIssue> issues) {
        return new MatchingResult(godavariNotice(), issues, new LinkedHashMap<>(), List.of(), List.of(), "hash", 1, 1, 0, 0);
    }

    public static DraftingInput godavariInput() {
        Map<String, Object> notice = new HashMap<>(Map.of("issue_date", "2025-09-12", "section", "Section 73(1)", "document_type", "scn_73"));
        return new DraftingInput(UUID.randomUUID(), "formal", null, "M/s Godavari Agro Implements Private Limited", null, null, "Regular",
                GODAVARI_GSTIN, "Maharashtra", "CGST Act", "2021-22", null, notice, Map.of(), godavari(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), null, null);
    }
}
