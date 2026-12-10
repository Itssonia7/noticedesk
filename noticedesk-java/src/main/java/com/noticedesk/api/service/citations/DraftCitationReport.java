package com.noticedesk.api.service.citations;

import com.noticedesk.api.agent.CitationVerificationAgent;
import com.noticedesk.api.agent.CitationVerificationAgent.VerifiedCitation;
import com.noticedesk.api.model.matching.DraftCheckResult;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What one draft says about its non-AI-searched references, from the stored library results and the classifier — no
 * search is made here:
 * <ul>
 *   <li>{@value #CHECK_TEMPLATE_CITATIONS_VERIFIED} (blocking): template case law (or an advance ruling) whose stored
 *       library status is {@code not_found} or {@code partial} — a library problem;</li>
 *   <li>{@value #CHECK_LIBRARY_CITATIONS_PENDING} (one grouped warning): template case law not yet checked in the library,
 *       advance rulings (template or AI) not verified by a partner;</li>
 *   <li>{@value #CHECK_OFFICIAL_REFERENCES} (one grouped warning): statutes, notifications, circulars, instructions /
 *       orders, FAQs / press and other references from the templates and the AI text, by class, "[VERIFY]" ones first.</li>
 * </ul>
 * Template case law with stored status {@code verified} or {@code verified_manually} gives no finding.
 */
public final class DraftCitationReport {

    public static final String CHECK_TEMPLATE_CITATIONS_VERIFIED = "CHECK_TEMPLATE_CITATIONS_VERIFIED";
    public static final String CHECK_LIBRARY_CITATIONS_PENDING = "CHECK_LIBRARY_CITATIONS_PENDING";
    public static final String CHECK_OFFICIAL_REFERENCES = "CHECK_OFFICIAL_REFERENCES";

    /** A reference written by an AI writer, with where it comes from ("AI-written, issue #2"). */
    public record AiReference(ReferenceClassifier.Reference reference, String source) {}

    private final List<LibraryCitation> templateRecords;
    private final List<AiReference> aiRulings;
    private final List<AiReference> aiOfficial;

    private DraftCitationReport(List<LibraryCitation> templateRecords, List<AiReference> aiRulings, List<AiReference> aiOfficial) {
        this.templateRecords = templateRecords;
        this.aiRulings = aiRulings;
        this.aiOfficial = aiOfficial;
    }

    /**
     * @param templateRecords the library record of every template citation of the reply (one per key)
     * @param aiNonCase       the AI writers' references that are not case law (advance rulings and official references)
     */
    public static DraftCitationReport of(List<LibraryCitation> templateRecords, List<AiReference> aiNonCase) {
        Map<String, LibraryCitation> byKey = new LinkedHashMap<>();
        for (LibraryCitation c : templateRecords != null ? templateRecords : List.<LibraryCitation>of()) {
            if (c != null) byKey.putIfAbsent(c.normalisedKey(), c);
        }
        Map<String, AiReference> rulings = new LinkedHashMap<>();
        Map<String, AiReference> official = new LinkedHashMap<>();
        for (AiReference a : aiNonCase != null ? aiNonCase : List.<AiReference>of()) {
            if (a == null || a.reference() == null || byKey.containsKey(a.reference().key())) continue;
            if (a.reference().refClass() == ReferenceClass.ADVANCE_RULING) rulings.putIfAbsent(a.reference().key(), a);
            else if (!a.reference().caseLaw()) official.putIfAbsent(a.reference().key(), a);
        }
        return new DraftCitationReport(new ArrayList<>(byKey.values()), new ArrayList<>(rulings.values()), new ArrayList<>(official.values()));
    }

    public List<LibraryCitation> templateRecords() {
        return templateRecords;
    }

    private static boolean caseOrRuling(LibraryCitation c) {
        ReferenceClass k = c.referenceClass();
        return k == ReferenceClass.CASE_LAW || k == ReferenceClass.ADVANCE_RULING;
    }

    private static boolean failed(LibraryCitation c) {
        return caseOrRuling(c) && (LibraryCitation.NOT_FOUND.equals(c.status()) || LibraryCitation.PARTIAL.equals(c.status()));
    }

    private static boolean pending(LibraryCitation c) {
        return caseOrRuling(c) && LibraryCitation.UNCHECKED.equals(c.status());
    }

    /** True when the reply has template case law or advance rulings (the blocking template check applies). */
    public boolean hasTemplateCaseLaw() {
        return templateRecords.stream().anyMatch(DraftCitationReport::caseOrRuling);
    }

    /** Blocking: template case law / rulings the one-time library check found missing or only partly matching. */
    public DraftCheckResult templateCheck() {
        List<Map<String, Object>> failed = new ArrayList<>();
        int total = 0;
        for (LibraryCitation c : templateRecords) {
            if (!caseOrRuling(c)) continue;
            total++;
            if (!failed(c)) continue;
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("case", ReferenceClassifier.withoutVerifyMarker(c.citationText()).trim());
            d.put("status", c.status());
            d.put("class", c.refClass());
            d.put("card_id", c.cardId());
            d.put("template_id", c.templateId());
            d.put("template_version", c.templateVersion());
            if (c.checkDetail() != null) d.put("reason", c.checkDetail());
            if (c.checkMethod() != null) d.put("check_method", c.checkMethod());
            Map<String, Object> found = new LinkedHashMap<>();
            if (c.matchedTitle() != null) found.put("title", c.matchedTitle());
            if (c.matchedCourt() != null) found.put("court", c.matchedCourt());
            if (c.matchedDate() != null) found.put("date", c.matchedDate());
            if (c.matchedUrl() != null) found.put("url", c.matchedUrl());
            if (!found.isEmpty()) d.put("found", found);
            failed.add(d);
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("total", total);
        details.put("unverified", failed);
        return new DraftCheckResult(CHECK_TEMPLATE_CITATIONS_VERIFIED, "block", failed.isEmpty(), details);
    }

    /**
     * The blocking template check re-run on an edited draft from the check context entries ({@link #contextEntries}):
     * a library case / ruling stored as not_found or partial fails while its text is still in the client-facing sections.
     */
    public static DraftCheckResult templateCheckFromContext(List<Map<String, Object>> entries, java.util.function.Predicate<String> present) {
        List<Map<String, Object>> failed = new ArrayList<>();
        int total = 0;
        for (Map<String, Object> e : entries != null ? entries : List.<Map<String, Object>>of()) {
            ReferenceClass k = ReferenceClass.ofCode(String.valueOf(e.get("class")));
            if (k != ReferenceClass.CASE_LAW && k != ReferenceClass.ADVANCE_RULING) continue;
            total++;
            String status = String.valueOf(e.get("status"));
            String text = String.valueOf(e.get("text"));
            if (!LibraryCitation.NOT_FOUND.equals(status) && !LibraryCitation.PARTIAL.equals(status)) continue;
            if (!present.test(text)) continue;
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("case", text);
            d.put("status", status);
            d.put("class", k.code());
            d.put("card_id", e.get("card_id"));
            d.put("template_id", e.get("template_id"));
            d.put("template_version", e.get("template_version"));
            if (e.get("reason") != null) d.put("reason", e.get("reason"));
            if (e.get("found_title") != null) d.put("found", Map.of("title", e.get("found_title")));
            failed.add(d);
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("total", total);
        details.put("unverified", failed);
        return new DraftCheckResult(CHECK_TEMPLATE_CITATIONS_VERIFIED, "block", failed.isEmpty(), details);
    }

    /** One grouped warning: template case law not yet checked in the library and advance rulings for a partner. */
    public DraftCheckResult pendingCheck() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (LibraryCitation c : templateRecords) {
            if (!pending(c)) continue;
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("citation", ReferenceClassifier.withoutVerifyMarker(c.citationText()).trim());
            d.put("class", c.refClass());
            d.put("source", "library: card " + c.cardId() + ", template " + c.templateId() + " v" + c.templateVersion());
            d.put("note", c.referenceClass() == ReferenceClass.ADVANCE_RULING ? "advance ruling, to be verified by a partner"
                    : "not yet verified in the library");
            items.add(d);
        }
        for (AiReference a : aiRulings) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("citation", a.reference().text());
            d.put("class", ReferenceClass.ADVANCE_RULING.code());
            d.put("source", a.source());
            d.put("note", "advance ruling, to be verified by a partner (not searched)");
            items.add(d);
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("count", items.size());
        details.put("citations", items);
        return new DraftCheckResult(CHECK_LIBRARY_CITATIONS_PENDING, "warn", items.isEmpty(), details);
    }

    /** One grouped warning listing the official references by class, "[VERIFY]" ones first and marked. */
    public DraftCheckResult officialCheck() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (LibraryCitation c : templateRecords) {
            if (caseOrRuling(c)) continue;
            items.add(officialItem(ReferenceClassifier.withoutVerifyMarker(c.citationText()).trim(), c.referenceClass(), c.verifyMarker(),
                    "library: card " + c.cardId() + ", template " + c.templateId() + " v" + c.templateVersion()));
        }
        for (AiReference a : aiOfficial) {
            items.add(officialItem(a.reference().text(), a.reference().refClass(), a.reference().verifyMarker(), a.source()));
        }
        items.sort(Comparator.comparing((Map<String, Object> m) -> Boolean.TRUE.equals(m.get("verify")) ? 0 : 1)
                .thenComparing(m -> ReferenceClass.ofCode((String) m.get("class")).ordinal()));
        Map<String, List<String>> byClass = new LinkedHashMap<>();
        for (Map<String, Object> m : items) {
            byClass.computeIfAbsent((String) m.get("class"), k -> new ArrayList<>())
                    .add((Boolean.TRUE.equals(m.get("verify")) ? "[VERIFY] " : "") + m.get("reference"));
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("count", items.size());
        details.put("verify_marked", items.stream().filter(m -> Boolean.TRUE.equals(m.get("verify"))).count());
        details.put("by_class", byClass);
        details.put("references", items);
        return new DraftCheckResult(CHECK_OFFICIAL_REFERENCES, "warn", items.isEmpty(), details);
    }

    private static Map<String, Object> officialItem(String text, ReferenceClass cls, boolean verify, String source) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("reference", text);
        d.put("class", cls.code());
        d.put("verify", verify);
        d.put("source", source);
        return d;
    }

    /**
     * The template case law and advance rulings as citation records of the draft (citations table): verified /
     * verified_manually -> VERIFIED, partial -> VERIFIED_PARTIAL, not_found -> NOT_FOUND, unchecked -> NOT_CHECKED.
     * Official references are not stored as citations; they are listed in the official-references finding.
     */
    public List<VerifiedCitation> templateCitationRecords() {
        List<VerifiedCitation> out = new ArrayList<>();
        for (LibraryCitation c : templateRecords) {
            if (!caseOrRuling(c)) continue;
            String status = switch (c.status()) {
                case LibraryCitation.VERIFIED, LibraryCitation.VERIFIED_MANUALLY -> CitationVerificationAgent.VERIFIED;
                case LibraryCitation.PARTIAL -> CitationVerificationAgent.VERIFIED_PARTIAL;
                case LibraryCitation.NOT_FOUND -> CitationVerificationAgent.NOT_FOUND;
                default -> CitationVerificationAgent.NOT_CHECKED;
            };
            String text = ReferenceClassifier.withoutVerifyMarker(c.citationText()).trim();
            out.add(new VerifiedCitation(text, text, "template " + c.templateId() + " v" + c.templateVersion(), status, c.matchedUrl(),
                    null, CitationVerificationAgent.VERIFIED.equals(status) ? 1.0 : 0.0,
                    CitationVerificationAgent.VERIFIED.equals(status) ? "passed" : "flagged",
                    "library: " + c.status() + (c.checkDetail() != null ? " - " + c.checkDetail() : ""), null, null, null));
        }
        return out;
    }

    /** The template citations as the check context keeps them (re-check of an edited draft). */
    public List<Map<String, Object>> contextEntries() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (LibraryCitation c : templateRecords) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("text", ReferenceClassifier.withoutVerifyMarker(c.citationText()).trim());
            m.put("class", c.refClass());
            m.put("status", c.status());
            m.put("card_id", c.cardId());
            m.put("template_id", c.templateId());
            m.put("template_version", c.templateVersion());
            if (c.checkDetail() != null) m.put("reason", c.checkDetail());
            if (c.matchedTitle() != null) m.put("found_title", c.matchedTitle());
            out.add(m);
        }
        return out;
    }

    /** Counts by class (template and AI references; AI case law counted from {@code aiCaseLaw}). */
    public Map<String, Integer> countsByClass(int aiCaseLaw) {
        Map<ReferenceClass, Integer> n = new EnumMap<>(ReferenceClass.class);
        for (LibraryCitation c : templateRecords) n.merge(c.referenceClass(), 1, Integer::sum);
        for (AiReference a : aiRulings) n.merge(ReferenceClass.ADVANCE_RULING, 1, Integer::sum);
        for (AiReference a : aiOfficial) n.merge(a.reference().refClass(), 1, Integer::sum);
        if (aiCaseLaw > 0) n.merge(ReferenceClass.CASE_LAW, aiCaseLaw, Integer::sum);
        Map<String, Integer> out = new LinkedHashMap<>();
        n.forEach((k, v) -> out.put(k.code(), v));
        return out;
    }

    /** Template case law / rulings by stored library status. */
    public Map<String, Integer> templateStatusCounts() {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (LibraryCitation c : templateRecords) {
            if (caseOrRuling(c)) out.merge(c.status(), 1, Integer::sum);
        }
        return out;
    }

    /**
     * The citations block of the partner note (Section 13): counts by class, the template case law by library status,
     * the AI case law by search result, the searches made in this run and their cost.
     */
    public List<String> partnerNoteLines(List<VerifiedCitation> aiCaseResults, int searches, BigDecimal costInr) {
        List<String> lines = new ArrayList<>();
        Map<String, Integer> byClass = countsByClass(aiCaseResults != null ? aiCaseResults.size() : 0);
        StringBuilder cls = new StringBuilder();
        byClass.forEach((k, v) -> {
            if (cls.length() > 0) cls.append(", ");
            cls.append(ReferenceClass.ofCode(k).label()).append(' ').append(v);
        });
        lines.add("Citations block: " + (cls.length() == 0 ? "no citations" : cls) + ".");
        Map<String, Integer> lib = templateStatusCounts();
        if (!lib.isEmpty()) {
            lines.add("Citations block: library case law / rulings by stored status: " + joinCounts(lib)
                    + " (checked once in the library, not searched for this draft).");
        }
        Map<String, Integer> ai = new LinkedHashMap<>();
        for (VerifiedCitation v : aiCaseResults != null ? aiCaseResults : List.<VerifiedCitation>of()) ai.merge(v.status(), 1, Integer::sum);
        if (!ai.isEmpty()) lines.add("Citations block: AI-written case law by search result: " + joinCounts(ai) + ".");
        int official = (int) templateRecords.stream().filter(c -> !caseOrRuling(c)).count() + aiOfficial.size();
        if (official > 0) lines.add("Citations block: " + official + " official reference(s) (statutes, notifications, circulars ...) listed, not searched.");
        List<String> marked = new ArrayList<>();
        for (LibraryCitation c : templateRecords) {
            if (c.verifyMarker()) marked.add("[VERIFY] " + ReferenceClassifier.withoutVerifyMarker(c.citationText()).trim());
        }
        for (AiReference a : aiOfficial) if (a.reference().verifyMarker()) marked.add("[VERIFY] " + a.reference().text());
        for (AiReference a : aiRulings) if (a.reference().verifyMarker()) marked.add("[VERIFY] " + a.reference().text());
        if (!marked.isEmpty()) {
            lines.add("Citations block: marked to verify (the marker is kept out of the client-facing text): " + String.join("; ", marked) + ".");
        }
        lines.add("Citations block: IndianKanoon searches in this run: " + searches + ", cost Rs " + costInr.setScale(2, java.math.RoundingMode.HALF_UP)
                + " (only AI-written case law is searched).");
        return lines;
    }

    private static String joinCounts(Map<String, Integer> m) {
        StringBuilder sb = new StringBuilder();
        m.forEach((k, v) -> {
            if (sb.length() > 0) sb.append(", ");
            sb.append(k).append(' ').append(v);
        });
        return sb.toString();
    }

    /** Distinct keys of the AI references reported (for tests). */
    Set<String> aiKeys() {
        Set<String> out = new LinkedHashSet<>();
        aiRulings.forEach(a -> out.add(a.reference().key()));
        aiOfficial.forEach(a -> out.add(a.reference().key()));
        return out;
    }
}
