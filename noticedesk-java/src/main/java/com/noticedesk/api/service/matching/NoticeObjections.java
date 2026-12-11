package com.noticedesk.api.service.matching;

import com.noticedesk.api.service.matching.DemandTotals.AmountKind;

import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The notice's own objections, counted by code from the (anonymised) notice text with no model call. Before phase A3
 * the "every issue answered" check compared the reply only with the issues the matcher itself listed, so on a 7-issue
 * notice a dropped penalty objection went unnoticed. Layouts read, in this order of preference:
 * <ol>
 *   <li><b>headings</b>: numbered objections / issues / grounds / allegations / observations / discrepancies / points /
 *       paras at the start of a line ("Issue No. 3:", "Objection 4 -", "Para 5.", "7. Objection 6: ...", Hindi
 *       "आपत्ति संख्या 2 / Objection No. 2:"), the kind with the most distinct numbers only;</li>
 *   <li><b>demand clauses</b>: when the notice has no such headings, each lettered / roman clause after
 *       "show cause ... why" ({@link DemandTotals#demandClauses});</li>
 *   <li><b>demand table</b>: when it has neither, each row of its demand table ({@link DemandTotals#demandLines}).</li>
 * </ol>
 * Each objection carries its label as the notice writes it, its paragraph numbers, a short title from its heading and
 * its amounts split into tax, interest, penalty and late fee where the notice gives them. Procedural defects the code
 * finds ({@link DefectChecker}) are not objections for this count.
 */
public final class NoticeObjections {

    private NoticeObjections() {}

    public static final String SOURCE_HEADING = "heading";
    public static final String SOURCE_DEMAND_CLAUSE = "demand_clause";
    public static final String SOURCE_DEMAND_TABLE = "demand_table";
    public static final String LAYOUT_NONE = "none";

    /** One objection of the notice. {@code number} is the label's number ("6", "d" for a demand clause). */
    public record Objection(String key, String label, String kindWord, String number, List<String> paras, String title,
                            Map<AmountKind, BigDecimal> byKind, List<BigDecimal> amounts, String section, String source, String text) {
        public Objection {
            paras = paras != null ? List.copyOf(paras) : List.of();
            byKind = byKind != null ? Collections.unmodifiableMap(new EnumMap<>(byKind.isEmpty() ? new EnumMap<>(AmountKind.class) : byKind))
                    : Map.of();
            amounts = amounts != null ? List.copyOf(amounts) : List.of();
        }

        /** "penalty, Rs 25,000" / "late fee, Rs 17,800; interest, Rs 41,260" / "no amount stated". */
        public String amountsText() {
            List<String> parts = new ArrayList<>();
            for (AmountKind k : List.of(AmountKind.TAX, AmountKind.LATE_FEE, AmountKind.INTEREST, AmountKind.PENALTY, AmountKind.MIXED)) {
                BigDecimal v = byKind.get(k);
                if (v != null) parts.add(k.label().toLowerCase(Locale.ROOT) + ", " + TemplateFillService.formatIndianCurrency(v));
            }
            return parts.isEmpty() ? "no amount stated" : String.join("; ", parts);
        }

        /** "paragraph 8" / "paragraphs 2 and 2.1" / "" when none. */
        public String parasText() {
            if (paras.isEmpty()) return "";
            if (paras.size() == 1) return "paragraph " + paras.get(0);
            return "paragraphs " + String.join(", ", paras.subList(0, paras.size() - 1)) + " and " + paras.get(paras.size() - 1);
        }
    }

    /** The objections found and the layout they were read from ({@link #LAYOUT_NONE} when none). */
    public record Reading(List<Objection> objections, String layout) {
        public Reading {
            objections = objections != null ? List.copyOf(objections) : List.of();
        }

        public boolean found() {
            return !objections.isEmpty();
        }
    }

    // ------------------------------------------------------------------ heading layout

    /** Label words (English and Hindi) and the canonical kind each stands for. */
    private static final Map<String, String> LABEL_KINDS = Map.ofEntries(
            Map.entry("objection", "objection"), Map.entry("आपत्ति", "objection"),
            Map.entry("issue", "issue"), Map.entry("मुद्दा", "issue"),
            Map.entry("ground", "ground"), Map.entry("आधार", "ground"),
            Map.entry("allegation", "allegation"), Map.entry("आरोप", "allegation"),
            Map.entry("observation", "observation"),
            Map.entry("discrepancy", "discrepancy"), Map.entry("विसंगति", "discrepancy"),
            Map.entry("point", "point"), Map.entry("बिंदु", "point"), Map.entry("बिन्दु", "point"),
            Map.entry("para", "para"), Map.entry("paragraph", "para"), Map.entry("अनुच्छेद", "para"), Map.entry("पैरा", "para"));

    private static final String LABEL = "(?:audit\\s+)?(objection|issue|ground|allegation|observation|discrepancy|point|paragraph|para"
            + "|आपत्ति|मुद्दा|आधार|आरोप|विसंगति|बिंदु|बिन्दु|अनुच्छेद|पैरा)";
    private static final String NUMWORD = "(?:\\s*(?:no\\.?|nos?\\.|number|#|संख्या|सं\\.|क्रमांक))?";
    private static final String NUM = "([0-9०-९]{1,3}(?:\\.[0-9]{1,2})?|[ivx]{1,5})";
    /** "/ Objection No. 2" after a Hindi label (or the reverse) on a bilingual heading. */
    private static final String ECHO = "(?:\\s*/\\s*" + LABEL.replace("(objection", "(?:objection") + NUMWORD + "\\s*[0-9०-९]{1,3})?";
    static final Pattern HEADING = Pattern.compile("(?imu)^[ \\t]*(?:\\(?(\\d{1,3})[.)]\\s*)?" + LABEL + NUMWORD + "\\s*" + NUM
            + ECHO + "\\s*[:.\\-–—)]\\s*(.*)$");
    /** A label prefix left at the start of a heading's text ("Objection No. 2: ..." after a Hindi label). */
    private static final Pattern LABEL_PREFIX = Pattern.compile("(?iu)^\\s*" + LABEL.replace("(objection", "(?:objection") + NUMWORD
            + "\\s*[0-9०-९]{1,3}\\s*[:.\\-–—)]\\s*");
    /** A top-level numbered paragraph line ("9. NOW THEREFORE"), not a sub-paragraph ("2.1"). */
    private static final Pattern TOP_PARA = Pattern.compile("(?m)^[ \\t]*\\(?(\\d{1,3})[.)]\\s+\\S");
    private static final int MAX_BLOCK_CHARS = 4000;

    private record Head(int start, int lineEnd, String para, String word, String kind, String number, String rest) {}

    /** The notice's objections (see the class comment). */
    public static Reading read(String text) {
        if (text == null || text.isBlank()) return new Reading(List.of(), LAYOUT_NONE);
        List<Objection> headings = fromHeadings(text);
        if (!headings.isEmpty()) return new Reading(headings, SOURCE_HEADING);
        List<Objection> clauses = fromDemandClauses(text);
        if (!clauses.isEmpty()) return new Reading(clauses, SOURCE_DEMAND_CLAUSE);
        List<Objection> table = fromDemandTable(text);
        if (!table.isEmpty()) return new Reading(table, SOURCE_DEMAND_TABLE);
        return new Reading(List.of(), LAYOUT_NONE);
    }

    static List<Objection> fromHeadings(String text) {
        List<Head> heads = new ArrayList<>();
        Matcher m = HEADING.matcher(text);
        while (m.find()) {
            String word = m.group(2).toLowerCase(Locale.ROOT);
            heads.add(new Head(m.start(), m.end(), m.group(1), word, LABEL_KINDS.getOrDefault(word, word), digits(m.group(3)),
                    m.group(4) != null ? m.group(4).trim() : ""));
        }
        if (heads.isEmpty()) return List.of();
        // the kind with the most distinct numbers (ties: the one found first)
        Map<String, Set<String>> numbersByKind = new LinkedHashMap<>();
        for (Head h : heads) numbersByKind.computeIfAbsent(h.kind(), k -> new LinkedHashSet<>()).add(h.number());
        String kind = null;
        for (Map.Entry<String, Set<String>> e : numbersByKind.entrySet()) {
            if (kind == null || e.getValue().size() > numbersByKind.get(kind).size()) kind = e.getKey();
        }
        final String chosen = kind;
        List<Head> ofKind = heads.stream().filter(h -> h.kind().equals(chosen)).toList();
        int anchor = DemandTotals.demandAnchor(text);

        List<Objection> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < ofKind.size(); i++) {
            Head h = ofKind.get(i);
            if (!seen.add(h.number())) continue;   // a later mention of the same number (a recap) is not a new objection
            int end = Math.min(text.length(), h.start() + MAX_BLOCK_CHARS);
            if (i + 1 < ofKind.size()) end = Math.min(end, ofKind.get(i + 1).start());
            if (anchor > h.lineEnd()) end = Math.min(end, anchor);
            if (h.para() != null) {
                // the next top-level paragraph that is not this one ends the block ("9. NOW THEREFORE ...")
                Matcher t = TOP_PARA.matcher(text);
                t.region(h.lineEnd(), end);
                while (t.find()) {
                    if (!t.group(1).equals(h.para())) {
                        end = t.start();
                        break;
                    }
                }
            }
            String block = text.substring(h.start(), Math.max(h.lineEnd(), end));
            List<String> paras = new ArrayList<>();
            if (h.para() != null) {
                paras.add(h.para());
                Matcher sub = Pattern.compile("(?m)^[ \\t]*(" + Pattern.quote(h.para()) + "\\.\\d{1,3})\\s").matcher(block);
                while (sub.find()) if (!paras.contains(sub.group(1))) paras.add(sub.group(1));
            }
            if ("para".equals(chosen) && !paras.contains(h.number())) paras.add(0, h.number());
            String rest = h.rest();
            Matcher pre = LABEL_PREFIX.matcher(rest);
            if (pre.find()) rest = rest.substring(pre.end());
            if (rest.isBlank()) rest = firstLineAfter(block);
            String title = IssueTitles.cap(IssueTitles.firstSentence(rest));
            String label = labelAsWritten(text.substring(h.start(), h.lineEnd()), h);
            Split split = split(block.replaceAll("\\s+", " "));
            out.add(new Objection(chosen + "-" + h.number(), label, chosen, h.number(), paras, title, split.byKind(), split.all(),
                    null, SOURCE_HEADING, block.replaceAll("\\s+", " ").trim()));
        }
        return out;
    }

    /** The label exactly as the heading line writes it, up to its number ("Objection 6", "Issue No. 3", "आपत्ति संख्या 2"). */
    private static String labelAsWritten(String line, Head h) {
        Matcher m = Pattern.compile("(?iu)" + LABEL + NUMWORD + "\\s*[0-9०-९ivxIVX.]{1,6}").matcher(line);
        if (m.find()) return m.group().replaceAll("[.\\s]+$", "").replaceAll("\\s+", " ").trim();
        return h.word() + " " + h.number();
    }

    private static String firstLineAfter(String block) {
        String[] lines = block.split("\\R");
        for (int i = 1; i < lines.length; i++) {
            String l = lines[i].replaceFirst("^[ \\t]*\\d{1,3}(?:\\.\\d{1,3})?[.)]?\\s+", "").trim();
            if (!l.isEmpty()) return l;
        }
        return "";
    }

    /** Devanagari digits as ASCII; roman numerals as written (lower case). */
    static String digits(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) sb.append(c >= '०' && c <= '९' ? (char) ('0' + (c - '०')) : Character.toLowerCase(c));
        return sb.toString();
    }

    // ------------------------------------------------------------------ amounts

    private record Split(Map<AmountKind, BigDecimal> byKind, List<BigDecimal> all) {}

    /** A figure the notice arrives at for the objection ("an excess of Rs ...", "works out to Rs ..."). */
    private static final Pattern CUE_BEFORE = Pattern.compile("(?i)(?:excess\\s+of|shortfall\\s+of|amounting\\s+to|works?\\s+out\\s+to"
            + "|worked\\s+out\\s+to|totall?ing|aggregating\\s+to|differential\\s+(?:tax\\s+)?of|short\\s+(?:paid|payment)\\s+of"
            + "|reversal\\s+of|demand\\s+of)\\s*(?:rs\\.?|inr|₹)?\\s*$");
    /** "... Rs X/- (CGST ...) is therefore payable", "... not discharged". */
    private static final Pattern CUE_AFTER = Pattern.compile("(?i)^\\s*(?:/-)?\\s*(?:\\([^)]{0,60}\\)\\s*)?(?:is\\s+|are\\s+|has\\s+|have\\s+)?"
            + "(?:therefore\\s+|thus\\s+|accordingly\\s+)?(?:been\\s+)?(?:payable|recoverable|liable|held\\s+inadmissible|inadmissible"
            + "|not\\s+(?:been\\s+)?(?:paid|discharged|reversed))");
    private static final Pattern COMPONENTS_AFTER = Pattern.compile("(?i)^\\s*(?:/-)?\\s*\\(\\s*(?:CGST|SGST|IGST|UTGST)\\b");

    /**
     * The block's amounts by kind: late fee, interest and penalty are the sum of the distinct figures the notice labels
     * so; tax is the one figure the notice arrives at (an amount after "excess of" / "works out to" ..., else one followed
     * by "payable" / "not paid" ..., else one followed by its CGST / SGST / IGST split, else the only tax amount).
     */
    private static Split split(String block) {
        List<DemandTotals.Positioned> all = DemandTotals.positionedAmounts(block);
        Map<AmountKind, BigDecimal> byKind = new EnumMap<>(AmountKind.class);
        Map<AmountKind, Set<BigDecimal>> seen = new EnumMap<>(AmountKind.class);
        List<BigDecimal> distinct = new ArrayList<>();
        List<DemandTotals.Positioned> tax = new ArrayList<>();
        for (DemandTotals.Positioned p : all) {
            BigDecimal v = p.amount().stripTrailingZeros();
            if (distinct.stream().noneMatch(d -> d.compareTo(v) == 0)) distinct.add(v);
            if (p.kind() == AmountKind.TAX) {
                tax.add(p);
                continue;
            }
            if (seen.computeIfAbsent(p.kind(), k -> new TreeSet<>()).add(v)) byKind.merge(p.kind(), v, BigDecimal::add);
        }
        BigDecimal t = taxFigure(block, tax);
        if (t != null) byKind.put(AmountKind.TAX, t);
        return new Split(byKind, distinct);
    }

    private static BigDecimal taxFigure(String block, List<DemandTotals.Positioned> tax) {
        if (tax.isEmpty()) return null;
        BigDecimal cued = null;
        for (DemandTotals.Positioned p : tax) {
            String before = block.substring(Math.max(0, p.start() - 45), p.start());
            if (CUE_BEFORE.matcher(before).find()) cued = p.amount();
        }
        if (cued != null) return cued;
        for (DemandTotals.Positioned p : tax) {
            if (CUE_AFTER.matcher(block.substring(p.end(), Math.min(block.length(), p.end() + 80))).find()) return p.amount();
        }
        for (DemandTotals.Positioned p : tax) {
            if (COMPONENTS_AFTER.matcher(block.substring(p.end(), Math.min(block.length(), p.end() + 20))).find()) return p.amount();
        }
        Set<BigDecimal> distinct = new TreeSet<>();
        for (DemandTotals.Positioned p : tax) distinct.add(p.amount().stripTrailingZeros());
        return distinct.size() == 1 ? distinct.iterator().next() : null;
    }

    // ------------------------------------------------------------------ demand clauses and demand table

    private static final Pattern SECTION_IN = Pattern.compile("(?i)\\b(?:under|u/s\\.?)\\s+(?:section\\s+)?(\\d{1,3}[A-Z]?(?:\\s*\\(\\s*\\d+\\s*\\))?)");
    private static final Pattern DEMAND_VERB = Pattern.compile("(?i)demand|recover|\\bpaid\\b|\\bpay\\b|payable|revers|disallow|impos|levied|levy");

    static List<Objection> fromDemandClauses(String text) {
        List<DemandTotals.DemandClause> clauses = DemandTotals.demandClauses(text);
        if (clauses.isEmpty()) return List.of();
        String para = paragraphOf(text, DemandTotals.demandAnchor(text));
        List<Objection> out = new ArrayList<>();
        for (DemandTotals.DemandClause c : clauses) {
            List<DemandTotals.Positioned> amounts = DemandTotals.positionedAmounts(c.text());
            if (amounts.isEmpty() && !DEMAND_VERB.matcher(c.text()).find()) continue;
            String mark = c.mark() != null ? c.mark() : "";
            String number = mark.replaceAll("[()\\s]", "").toLowerCase(Locale.ROOT);
            Map<AmountKind, BigDecimal> byKind = new EnumMap<>(AmountKind.class);
            List<BigDecimal> all = new ArrayList<>();
            AmountKind clauseKind = clauseKind(c.text(), amounts);
            for (DemandTotals.Positioned p : amounts) {
                AmountKind k = clauseKind == AmountKind.TAX ? AmountKind.TAX : p.kind() == AmountKind.TAX ? clauseKind : p.kind();
                all.add(p.amount());
                if (k == AmountKind.TAX && byKind.containsKey(AmountKind.TAX)) continue;   // a tax clause: its first amount
                byKind.merge(k, p.amount(), BigDecimal::add);
            }
            Matcher s = SECTION_IN.matcher(c.text());
            String section = s.find() ? s.group(1).replaceAll("\\s+", "") : null;
            out.add(new Objection("clause-" + number, "Demand clause " + mark, "clause", number, para != null ? List.of(para) : List.of(),
                    IssueTitles.cap(IssueTitles.firstSentence(c.text())), byKind, all, section, SOURCE_DEMAND_CLAUSE, c.text()));
        }
        return out;
    }

    /** The kind of a demand clause: the label before its first amount, else the kind its words name, else tax. */
    private static AmountKind clauseKind(String text, List<DemandTotals.Positioned> amounts) {
        if (!amounts.isEmpty()) return amounts.get(0).kind();
        String t = text.toLowerCase(Locale.ROOT);
        if (t.matches("(?s).*\\blate\\s*fees?\\b.*")) return AmountKind.LATE_FEE;
        if (t.contains("interest")) return AmountKind.INTEREST;
        if (t.matches("(?s).*\\bpenalt.*")) return AmountKind.PENALTY;
        return AmountKind.TAX;
    }

    static List<Objection> fromDemandTable(String text) {
        List<Objection> out = new ArrayList<>();
        for (DemandTotals.DemandLine l : DemandTotals.demandLines(text)) {
            Map<AmountKind, BigDecimal> byKind = new EnumMap<>(AmountKind.class);
            byKind.put(l.kind(), l.amount());
            out.add(new Objection("table-" + l.key().replace(':', '-'), "Demand table row \"" + l.kind().label() + "\"", "table",
                    l.key(), List.of(), l.kind().label() + (l.section() != null ? " under Section " + l.section() : ""), byKind,
                    List.of(l.amount()), l.section(), SOURCE_DEMAND_TABLE, l.text()));
        }
        return out;
    }

    /** The number of the top-level paragraph that holds position {@code at} ("9" for "9. NOW THEREFORE ..."), or null. */
    static String paragraphOf(String text, int at) {
        if (at < 0) return null;
        Matcher t = TOP_PARA.matcher(text);
        String last = null;
        while (t.find() && t.start() <= at) last = t.group(1);
        return last;
    }
}
