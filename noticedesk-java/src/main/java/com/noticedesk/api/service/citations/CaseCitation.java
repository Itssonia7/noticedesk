package com.noticedesk.api.service.citations;

import com.noticedesk.api.agent.CitationVerificationAgent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A case-law citation read apart by code: the parties (petitioner and respondent, or the one party of "In re X"), the
 * year and the court it names. The docket numbers, law-report citations and dates are NOT part of the party names, so a
 * title search can match them ("Pradeep Goyal v. Union of India, W.P.(C) No. 320 of 2022, decided 18.07.2022 / 2022
 * LiveLaw (SC) 654" has the parties "Pradeep Goyal" and "Union of India", year 2022, the Supreme Court).
 *
 * @param text       the citation as read (marker-free, spaces collapsed)
 * @param petitioner the first party (the only party of an "In re" citation); null when none could be read
 * @param respondent the second party; null for a single-party citation
 * @param year       the decision year ("decided 18.07.2022", "dated ...") else the report year ("(2022) 10 SCC 700",
 *                   "[2023] 152 taxmann.com 273", "2023 (70) GSTL 123") else a docket year ("No. 320 of 2022"); null when none
 * @param yearExact  true when the year is the decision date's (a report or docket year may be a year off the judgment's)
 * @param court      the court the citation names, in words a docsource comparison understands ("Supreme Court",
 *                   "Bombay High Court", "CESTAT", "AAR Telangana"); null when none
 * @param versus     the separator as written between the parties ("v.", "vs", "versus"); null for a single party
 */
public record CaseCitation(String text, String petitioner, String respondent, Integer year, boolean yearExact, String court,
                           String versus) {

    public boolean singleParty() {
        return respondent == null;
    }

    /** "<petitioner> v. <respondent>" (or the single party) without reporters, dockets and dates. */
    public String partyName() {
        if (petitioner == null) return text;
        return respondent == null ? petitioner : petitioner + " v. " + respondent;
    }

    /** {@link #partyName} with the parties' separator as the citation wrote it ("X vs Y" stays "X vs Y"). */
    public String partyNameAsCited() {
        if (petitioner == null || respondent == null || versus == null) return partyName();
        return petitioner + " " + versus + " " + respondent;
    }

    /**
     * The identity of the case for de-duplication and the library key: the significant party words in order
     * ({@link CitationVerificationAgent#partyWords}: suffixes, "M/s", "and others" dropped, abbreviations expanded),
     * "pradeep goyal v union india"; empty when no party could be read.
     */
    public String identity() {
        List<List<String>> parties = CitationVerificationAgent.partyWords(partyName());
        List<String> sides = new ArrayList<>();
        for (List<String> p : parties) sides.add(String.join(" ", p));
        return String.join(" v ", sides).trim();
    }

    // ------------------------------------------------------------------ parsing

    private static final Pattern IN_RE_FIRST = Pattern.compile("(?i)^(?:in\\s+re|re)\\s*[:,.]?\\s+(.+)$");
    private static final Pattern IN_RE_AFTER = Pattern.compile("(?i)^(.+?)\\s*[,(]\\s*in\\s+re\\b\\s*\\)?\\s*[,.:]?\\s*(.*)$");
    private static final Pattern LEAD = Pattern.compile("(?i)^(?:see\\s+also|see|cf\\.?|relying\\s+on|in|the\\s+judgment\\s+in|judgment\\s+in)\\s+");
    private static final Pattern MS = Pattern.compile("(?i)^m\\s*/\\s*s\\.?\\s*");
    /**
     * Where the party name ends and the rest of the citation begins: a year in brackets, a reporter citation, a docket
     * number, "decided", "dated", a court in brackets, " / " (alternative citations), ";" or a second comma clause that
     * starts with a digit.
     */
    private static final Pattern TAIL = Pattern.compile(
            "(?i)\\s*(?:,\\s*)?(?:[\\[(]\\s*(?:19|20)\\d{2}\\s*[\\])]|(?:19|20)\\d{2}\\s*(?:\\(\\s*\\d+\\s*\\)\\s*)?(?:scc|gstl|elt|str|tmi|taxmann|"
            + "itr|air|livelaw|stc|vst|ctr|gstr|centax|scr|scale|insc|tiol|tax\\s*tmi|online)|\\(\\s*\\d+\\s*\\)\\s*[a-z]|\\d+\\s+(?:scc|gstl|"
            + "elt|str|tmi|taxmann|itr|air|stc|vst|ctr|gstr|centax|scr)\\b|w\\.?\\s*p\\.?\\s*(?:a\\.?|c\\.?)?\\s*(?:\\(|no|\\d)|writ\\s+petition|civil\\s+appeal|"
            + "c\\.?\\s*a\\.?\\s*no|slp|s\\.\\s*l\\.\\s*p|special\\s+leave|tax\\s+(?:appeal|case|revision)|criminal\\s+appeal|"
            + "(?:excise|customs|service\\s+tax|gst)\\s+appeal|final\\s+order|decided|dated|judgment|judgement|order\\s+(?:no|dated|in)|"
            + "manu\\s*/|\\bmanu\\b|livelaw|\\bscc\\b|\\bair\\s+(?:19|20)|\\bno\\.\\s*\\d|\\b(?:cwp|wpa|wpc|lpa|r/scam?|scam?|strp?|ita)\\b|"
            + "\\(\\s*(?:sc|s\\.c\\.|bom|bombay|del|delhi|mad|madras|cal|calcutta|guj|gujarat|ker|kerala|kar|karn|karnataka|all|allahabad|"
            + "p\\s*&\\s*h|raj|rajasthan|ori|orissa|odisha|pat|patna|jhar|jharkhand|mp|m\\.p\\.|ap|a\\.p\\.|ts|telangana|tel|gau|gauhati|"
            + "uttarakhand|utt|hp|h\\.p\\.|j\\s*&\\s*k|chh|chhattisgarh|tri|cestat|itat|aar|aaar)\\b[^)]*\\)|\\s/\\s|;|,\\s*\\d|"
            + ",\\s*(?:aar|aaar|tsaar|advance\\s+ruling|cestat|itat|nclat?|gstat|supreme\\s+court|high\\s+court|[a-z]+\\s+high\\s+court)\\b|"
            + "\\s+-\\s+)");
    private static final Pattern VERSUS = Pattern.compile("(?i)\\s(?:v\\.?|vs\\.?|v/s\\.?|versus)\\s");

    /** Reads the parties, year and court of a case-law citation. Never fails: an unreadable text has null parties. */
    public static CaseCitation parse(String raw) {
        String s = ReferenceClassifier.normalise(raw == null ? "" : raw);
        s = ReferenceClassifier.VERIFY_MARKER.matcher(s).replaceAll(" ").replaceAll("\\s+", " ").trim();
        String text = s;
        Integer[] year = year(s);
        String court = court(s);
        s = LEAD.matcher(s).replaceFirst("");

        String petitioner = null;
        String respondent = null;
        String versus = null;
        Matcher v = VERSUS.matcher(" " + s + " ");
        Matcher reFirst = IN_RE_FIRST.matcher(s);
        Matcher reAfter = IN_RE_AFTER.matcher(s);
        if (v.find()) {
            int at = v.start() - 1 < 0 ? 0 : v.start() - 1;
            petitioner = cleanParty(s.substring(0, Math.max(0, at)));
            respondent = cleanParty(s.substring(Math.min(s.length(), v.end() - 1)));
            versus = v.group().trim();
        } else if (reFirst.find()) {
            petitioner = cleanParty(reFirst.group(1));
        } else if (reAfter.find()) {
            petitioner = cleanParty(reAfter.group(1));
        } else {
            petitioner = cleanParty(s);
        }
        if (petitioner != null && petitioner.isBlank()) petitioner = null;
        if (respondent != null && respondent.isBlank()) respondent = null;
        return new CaseCitation(text, petitioner, respondent, year[0], year[1] != null && year[1] == 1, court,
                respondent != null ? versus : null);
    }

    /** A party name: cut at the citation tail, "M/s" and lead-ins dropped, trailing punctuation removed. */
    static String cleanParty(String side) {
        if (side == null) return null;
        String p = side.trim();
        Matcher t = TAIL.matcher(p);
        if (t.find()) p = p.substring(0, t.start());
        // a bracketed part left at the end ("(Data Cell)", "(Appellant)") stays; an unclosed bracket is cut
        int open = p.lastIndexOf('(');
        if (open >= 0 && p.indexOf(')', open) < 0) p = p.substring(0, open);
        p = LEAD.matcher(p).replaceFirst("");
        p = MS.matcher(p).replaceFirst("");
        p = p.replaceAll("[\\s,;:/\\-]+$", "").replaceAll("^[\\s,;:]+", "").trim();
        return p;
    }

    private static final Pattern DECIDED = Pattern.compile(
            "(?i)\\b(?:decided|dated|judgment\\s+dated|order\\s+dated|pronounced)\\s*(?:on)?\\s*:?\\s*\\d{1,2}\\s*[./\\-]\\s*\\d{1,2}\\s*[./\\-]\\s*((?:19|20)\\d{2})");
    private static final Pattern DECIDED_WORDS = Pattern.compile(
            "(?i)\\b(?:decided|dated|on)\\s+(?:on\\s+)?\\d{1,2}(?:st|nd|rd|th)?\\s+[A-Za-z]+,?\\s+((?:19|20)\\d{2})");
    private static final Pattern REPORT_YEAR = Pattern.compile(
            "(?i)(?:[\\[(]\\s*((?:19|20)\\d{2})\\s*[\\])]|\\b((?:19|20)\\d{2})\\s*(?:\\(\\s*\\d+\\s*\\)\\s*)?(?:scc|gstl|elt|str|tmi|taxmann|itr|"
            + "air|livelaw|stc|vst|ctr|gstr|centax|scr|scale|insc|tiol|tax\\s*tmi)|\\bair\\s+((?:19|20)\\d{2})|manu/[a-z]+/\\d+/((?:19|20)\\d{2}))");
    private static final Pattern DOCKET_YEAR = Pattern.compile("(?i)\\bof\\s+((?:19|20)\\d{2})\\b");

    /** [year, 1 when exact (decision date) else 0]. */
    private static Integer[] year(String s) {
        Matcher d = DECIDED.matcher(s);
        if (d.find()) return new Integer[]{Integer.parseInt(d.group(1)), 1};
        Matcher dw = DECIDED_WORDS.matcher(s);
        if (dw.find()) return new Integer[]{Integer.parseInt(dw.group(1)), 1};
        Matcher r = REPORT_YEAR.matcher(s);
        if (r.find()) {
            for (int g = 1; g <= r.groupCount(); g++) {
                if (r.group(g) != null) return new Integer[]{Integer.parseInt(r.group(g)), 0};
            }
        }
        Matcher k = DOCKET_YEAR.matcher(s);
        if (k.find()) return new Integer[]{Integer.parseInt(k.group(1)), 0};
        return new Integer[]{null, null};
    }

    /** High-court abbreviations used in brackets and SCC OnLine citations -> the court's place word. */
    private static final Map<String, String> HC = Map.ofEntries(
            Map.entry("bom", "Bombay"), Map.entry("bombay", "Bombay"), Map.entry("del", "Delhi"), Map.entry("delhi", "Delhi"),
            Map.entry("mad", "Madras"), Map.entry("madras", "Madras"), Map.entry("cal", "Calcutta"), Map.entry("calcutta", "Calcutta"),
            Map.entry("guj", "Gujarat"), Map.entry("gujarat", "Gujarat"), Map.entry("ker", "Kerala"), Map.entry("kerala", "Kerala"),
            Map.entry("kar", "Karnataka"), Map.entry("karn", "Karnataka"), Map.entry("karnataka", "Karnataka"),
            Map.entry("all", "Allahabad"), Map.entry("allahabad", "Allahabad"), Map.entry("p&h", "Punjab and Haryana"),
            Map.entry("raj", "Rajasthan"), Map.entry("rajasthan", "Rajasthan"), Map.entry("ori", "Orissa"), Map.entry("orissa", "Orissa"),
            Map.entry("odisha", "Orissa"), Map.entry("pat", "Patna"), Map.entry("patna", "Patna"), Map.entry("jhar", "Jharkhand"),
            Map.entry("jharkhand", "Jharkhand"), Map.entry("mp", "Madhya Pradesh"), Map.entry("m.p.", "Madhya Pradesh"),
            Map.entry("ap", "Andhra Pradesh"), Map.entry("a.p.", "Andhra Pradesh"), Map.entry("ts", "Telangana"),
            Map.entry("tel", "Telangana"), Map.entry("telangana", "Telangana"), Map.entry("gau", "Gauhati"), Map.entry("gauhati", "Gauhati"),
            Map.entry("utt", "Uttarakhand"), Map.entry("uttarakhand", "Uttarakhand"), Map.entry("hp", "Himachal Pradesh"),
            Map.entry("h.p.", "Himachal Pradesh"), Map.entry("j&k", "Jammu and Kashmir"), Map.entry("chh", "Chhattisgarh"),
            Map.entry("chhattisgarh", "Chhattisgarh"));
    private static final Pattern HC_BRACKET = Pattern.compile(
            "(?i)\\(\\s*(bom|bombay|del|delhi|mad|madras|cal|calcutta|guj|gujarat|ker|kerala|kar|karn|karnataka|all|allahabad|p\\s*&\\s*h|"
            + "raj|rajasthan|ori|orissa|odisha|pat|patna|jhar|jharkhand|mp|m\\.p\\.|ap|a\\.p\\.|ts|tel|telangana|gau|gauhati|utt|uttarakhand|"
            + "hp|h\\.p\\.|j\\s*&\\s*k|chh|chhattisgarh)\\.?\\s*(?:hc|h\\.c\\.|high\\s+court)?\\s*\\)");
    private static final Pattern HC_ONLINE = Pattern.compile(
            "(?i)scc\\s*online\\s+(bom|del|mad|cal|guj|ker|kar|all|p&h|raj|ori|pat|jhar|mp|ap|ts|tel|gau|utt|hp|chh)\\b");
    private static final Pattern HC_WORDS = Pattern.compile("(?i)\\b([a-z]+(?:\\s+(?:pradesh|and\\s+haryana|and\\s+kashmir))?)\\s+high\\s+court\\b");
    private static final Pattern AAR = Pattern.compile("(?i)\\b(?:aaar|aar|tsaar)\\b(?:\\s*[-,]?\\s*([a-z]+))?");

    private static String court(String s) {
        String l = s.toLowerCase(Locale.ROOT);
        Matcher on = HC_ONLINE.matcher(s);
        if (l.matches(".*scc\\s*online\\s+sc\\b.*") || l.matches(".*\\(\\s*s\\.?c\\.?\\s*\\).*") || l.contains("supreme court")
                || l.matches(".*\\b\\d+\\s+scc\\s+\\d+.*") || l.matches(".*\\b(?:civil\\s+appeal|slp|s\\.\\s*l\\.\\s*p|special\\s+leave)\\b.*")
                || l.matches(".*\\binsc\\b.*") || l.matches(".*livelaw\\s*\\(\\s*sc\\s*\\).*")) {
            return "Supreme Court";
        }
        if (on.find()) return HC.getOrDefault(on.group(1).toLowerCase(Locale.ROOT).replace(" ", ""), on.group(1)) + " High Court";
        Matcher b = HC_BRACKET.matcher(s);
        if (b.find()) {
            String k = b.group(1).toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
            return HC.getOrDefault(k, b.group(1)) + " High Court";
        }
        Matcher w = HC_WORDS.matcher(s);
        if (w.find() && !w.group(1).matches("(?i)the|hon'?ble|honourable|jurisdictional|said|a|an")) {
            return capitalise(w.group(1)) + " High Court";
        }
        if (l.contains("cestat")) return "CESTAT";
        if (l.contains("itat")) return "ITAT";
        if (l.matches(".*\\bgstat\\b.*")) return "GSTAT";
        if (l.matches(".*\\bnclat\\b.*")) return "NCLAT";
        Matcher a = AAR.matcher(s);
        if (a.find()) return "AAR" + (a.group(1) != null ? " " + capitalise(a.group(1)) : "");
        return null;
    }

    private static String capitalise(String w) {
        StringBuilder sb = new StringBuilder();
        for (String p : w.trim().split("\\s+")) {
            if (p.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1).toLowerCase(Locale.ROOT));
        }
        return sb.toString();
    }
}
