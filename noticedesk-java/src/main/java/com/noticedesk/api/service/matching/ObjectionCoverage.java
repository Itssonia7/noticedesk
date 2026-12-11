package com.noticedesk.api.service.matching;

import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.service.matching.DemandTotals.AmountKind;
import com.noticedesk.api.service.matching.NoticeObjections.Objection;

import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Guardrail 1 (phase A3): every objection the code counted in the notice ({@link NoticeObjections}) must be covered by an
 * issue the matcher returned. An issue covers an objection when (in this order, each pass only for the objections still
 * uncovered):
 * <ol>
 *   <li><b>paragraphs</b>: it cites one of the objection's own paragraphs (a paragraph shared by several objections, such
 *       as the one paragraph that holds all the demand clauses, does not count), or names its label ("Objection 6"); one
 *       issue may cover several objections this way (it lists their paragraphs);</li>
 *   <li><b>amount</b>: its amount equals one the objection states (or the sum of the objection's late fee / interest /
 *       penalty);</li>
 *   <li><b>heading</b>: its label / title equals the objection's heading after normalisation (or one contains the other,
 *       the shorter having at least four words);</li>
 *   <li>for a demand clause / table row only: its legal section names the clause's section; the tax clause is covered by
 *       the tax issues together when their amounts add up to it; an interest clause with no amount of its own is
 *       consequential and covered once a tax objection is.</li>
 * </ol>
 * An issue that covered one objection by paragraphs cannot cover another by amount or heading, and an amount / heading
 * match covers one objection only. Defect issues (procedural objections) never cover a demand objection.
 */
public final class ObjectionCoverage {

    private ObjectionCoverage() {}

    /** The result: per covered objection key the issue numbers that cover it, the objections left, and the issues that map to none. */
    public record Result(NoticeObjections.Reading reading, Map<String, List<Integer>> coveredBy, List<Objection> uncovered,
                         List<MatchedIssue> issuesWithoutObjection) {
        public int count() {
            return reading.objections().size();
        }
    }

    private static final Pattern LABEL_REF = Pattern.compile("(?iu)(objection|issue|ground|allegation|observation|discrepancy|point"
            + "|paragraph|para|आपत्ति|मुद्दा|आधार|आरोप|विसंगति|बिंदु|बिन्दु|अनुच्छेद|पैरा)s?\\s*(?:no\\.?|number|#|संख्या)?\\s*([0-9०-९]{1,3})");
    private static final Pattern FIRST_NUMBER = Pattern.compile("^\\D*?(\\d{1,3})(?:\\.\\d{1,3})?");

    private record Refs(Set<String> paras, Set<String> labels) {}

    /** The issue's paragraph references: top-level paragraph numbers ("7", "2.1" -> "2") and labels ("objection:6"). */
    static Refs refs(MatchedIssue issue) {
        Set<String> paras = new LinkedHashSet<>();
        Set<String> labels = new LinkedHashSet<>();
        for (String r : issue.noticeParas() != null ? issue.noticeParas() : List.<String>of()) {
            if (r == null) continue;
            Matcher l = LABEL_REF.matcher(r);
            if (l.find()) {
                String word = l.group(1).toLowerCase(Locale.ROOT);
                String kind = kindOf(word);
                labels.add(kind + ":" + NoticeObjections.digits(l.group(2)));
                if ("para".equals(kind)) paras.add(NoticeObjections.digits(l.group(2)));
                continue;
            }
            Matcher n = FIRST_NUMBER.matcher(r);
            if (n.find()) paras.add(n.group(1));
        }
        return new Refs(paras, labels);
    }

    private static String kindOf(String word) {
        return switch (word) {
            case "आपत्ति" -> "objection";
            case "मुद्दा" -> "issue";
            case "आधार" -> "ground";
            case "आरोप" -> "allegation";
            case "विसंगति" -> "discrepancy";
            case "बिंदु", "बिन्दु" -> "point";
            case "paragraph", "अनुच्छेद", "पैरा" -> "para";
            default -> word;
        };
    }

    private static String top(String para) {
        int dot = para.indexOf('.');
        return dot > 0 ? para.substring(0, dot) : para;
    }

    public static Result check(NoticeObjections.Reading reading, List<MatchedIssue> allIssues, String noticeText) {
        List<Objection> objections = reading.objections();
        List<MatchedIssue> issues = new ArrayList<>();
        for (MatchedIssue i : allIssues != null ? allIssues : List.<MatchedIssue>of()) if (i != null && !i.isDefect()) issues.add(i);

        // paragraphs held by more than one objection do not tell them apart
        Map<String, Integer> paraUse = new HashMap<>();
        for (Objection o : objections) for (String p : new LinkedHashSet<>(o.paras().stream().map(ObjectionCoverage::top).toList())) {
            paraUse.merge(p, 1, Integer::sum);
        }
        Map<String, List<Integer>> coveredBy = new LinkedHashMap<>();
        Set<Integer> usedByParas = new HashSet<>();
        Set<Integer> usedOnce = new HashSet<>();
        Set<Integer> mapsToSome = new HashSet<>();

        // pass 1: paragraphs / labels (one issue may cover several)
        for (Objection o : objections) {
            for (MatchedIssue i : issues) {
                if (paraCover(i, o, paraUse)) {
                    coveredBy.computeIfAbsent(o.key(), k -> new ArrayList<>()).add(i.issueNo());
                    usedByParas.add(i.issueNo());
                    mapsToSome.add(i.issueNo());
                }
            }
        }
        // pass 2 / 3: amount, then heading; one objection per issue, never an issue already used by paragraphs
        for (int pass = 2; pass <= 3; pass++) {
            for (Objection o : objections) {
                if (coveredBy.containsKey(o.key())) continue;
                for (MatchedIssue i : issues) {
                    boolean hit = pass == 2 ? amountCover(i, o) : headingCover(i, o);
                    if (!hit) continue;
                    mapsToSome.add(i.issueNo());
                    if (usedByParas.contains(i.issueNo()) || usedOnce.contains(i.issueNo())) continue;
                    coveredBy.computeIfAbsent(o.key(), k -> new ArrayList<>()).add(i.issueNo());
                    usedOnce.add(i.issueNo());
                    break;
                }
            }
        }
        // pass 4: demand clause / table rows (section, tax total, consequential interest)
        boolean clauses = NoticeObjections.SOURCE_DEMAND_CLAUSE.equals(reading.layout())
                || NoticeObjections.SOURCE_DEMAND_TABLE.equals(reading.layout());
        if (clauses) {
            BigDecimal taxSum = DemandTotals.sumOfIssueAmounts(issues, noticeText);
            for (Objection o : objections) {
                if (coveredBy.containsKey(o.key())) continue;
                BigDecimal tax = o.byKind().get(AmountKind.TAX);
                if (tax != null && taxSum != null && !DemandTotals.differ(tax, taxSum)) {
                    List<Integer> taxIssues = new ArrayList<>();
                    for (MatchedIssue i : issues) {
                        if (DemandTotals.components(i, noticeText).containsKey(AmountKind.TAX)) taxIssues.add(i.issueNo());
                    }
                    coveredBy.put(o.key(), taxIssues);
                    mapsToSome.addAll(taxIssues);
                    continue;
                }
                for (MatchedIssue i : issues) {
                    if (o.section() != null && namesSection(i, o.section())) {
                        coveredBy.computeIfAbsent(o.key(), k -> new ArrayList<>()).add(i.issueNo());
                        mapsToSome.add(i.issueNo());
                        break;
                    }
                }
            }
            boolean taxCovered = objections.stream().anyMatch(o -> o.byKind().containsKey(AmountKind.TAX) && coveredBy.containsKey(o.key()));
            for (Objection o : objections) {
                if (coveredBy.containsKey(o.key()) || !taxCovered) continue;
                if (o.byKind().isEmpty() && o.text().toLowerCase(Locale.ROOT).contains("interest")) {
                    coveredBy.put(o.key(), List.of());   // consequential interest: answered with the tax it rides on
                }
            }
        }

        List<Objection> uncovered = objections.stream().filter(o -> !coveredBy.containsKey(o.key())).toList();
        List<MatchedIssue> without = issues.stream().filter(i -> !mapsToSome.contains(i.issueNo())).toList();
        return new Result(reading, coveredBy, uncovered, without);
    }

    static boolean paraCover(MatchedIssue i, Objection o, Map<String, Integer> paraUse) {
        Refs r = refs(i);
        if (r.labels().contains(o.kindWord() + ":" + o.number())) return true;
        if (o.paras().isEmpty()) {
            return NoticeObjections.SOURCE_HEADING.equals(o.source()) && r.paras().contains(o.number());
        }
        for (String p : o.paras()) {
            String t = top(p);
            if (paraUse.getOrDefault(t, 0) > 1) continue;
            if (r.paras().contains(t)) return true;
        }
        return false;
    }

    static boolean amountCover(MatchedIssue i, Objection o) {
        BigDecimal a = NoticeHeaderFacts.parseAmount(i.facts() != null ? i.facts().get("amount") : null);
        if (a == null || a.signum() <= 0) return false;
        for (BigDecimal v : o.amounts()) if (v.compareTo(a) == 0) return true;
        BigDecimal nonTax = null;
        for (Map.Entry<AmountKind, BigDecimal> e : o.byKind().entrySet()) {
            if (e.getKey() != AmountKind.TAX) nonTax = nonTax == null ? e.getValue() : nonTax.add(e.getValue());
        }
        return nonTax != null && nonTax.compareTo(a) == 0;
    }

    private static final List<String> TITLE_KEYS = List.of("label", "issue_label", "title", "ground_label", "ground", "allegation");

    static boolean headingCover(MatchedIssue i, Objection o) {
        String ot = normalise(o.title());
        if (ot.isEmpty()) return false;
        Map<String, Object> f = i.facts() != null ? i.facts() : Map.of();
        for (String k : TITLE_KEYS) {
            Object v = f.get(k);
            String it = v != null ? normalise(v.toString().replaceFirst("(?i)^\\s*(?:objection|issue|ground|para)\\s*(?:no\\.?)?\\s*\\d+\\s*[:.\\-–)]\\s*", "")) : "";
            if (it.isEmpty()) continue;
            if (it.equals(ot)) return true;
            String shorter = it.length() <= ot.length() ? it : ot;
            String longer = shorter == it ? ot : it;
            if (shorter.split(" ").length >= 4 && longer.contains(shorter)) return true;
        }
        return false;
    }

    /** Lower case, letters and digits only, single spaces. */
    static String normalise(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    private static boolean namesSection(MatchedIssue i, String section) {
        Object legal = i.facts() != null ? i.facts().get("legal_section") : null;
        if (legal == null) return false;
        String l = legal.toString().replaceAll("\\s+", "");
        String sec = section.replaceAll("\\s+", "");
        if (sec.contains("(")) return l.contains(sec);
        return Pattern.compile("(?<![0-9])" + Pattern.quote(sec) + "(?![0-9A-Z])").matcher(l).find();
    }

    // ------------------------------------------------------------------ the demand lines an uncovered objection stands for

    /**
     * The demand lines ({@link DemandTotals#demandLines}) that belong to the objection: the same amount, or a late fee /
     * interest / penalty line of a kind the objection states whose section the objection's text names. Such a line is
     * reported once, with the objection, not again by the demand-lines check.
     */
    public static List<DemandTotals.DemandLine> linkedDemandLines(Objection o, List<DemandTotals.DemandLine> lines) {
        List<DemandTotals.DemandLine> out = new ArrayList<>();
        String text = o.text() != null ? o.text().replaceAll("\\s+", "") : "";
        for (DemandTotals.DemandLine l : lines != null ? lines : List.<DemandTotals.DemandLine>of()) {
            boolean same = o.amounts().stream().anyMatch(v -> v.compareTo(l.amount()) == 0);
            boolean kindAndSection = l.kind() != AmountKind.TAX && o.byKind().containsKey(l.kind()) && l.section() != null
                    && text.toLowerCase(Locale.ROOT).contains(("section" + l.section()).toLowerCase(Locale.ROOT));
            if (same || kindAndSection) out.add(l);
        }
        return out;
    }
}
