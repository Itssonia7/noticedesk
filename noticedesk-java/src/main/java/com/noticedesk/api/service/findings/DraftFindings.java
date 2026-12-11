package com.noticedesk.api.service.findings;

import com.noticedesk.api.agent.CitationVerificationAgent;
import com.noticedesk.api.model.matching.DraftCheckResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Turns failed draft checks ({@link DraftCheckResult}) into findings with a severity ({@link FindingSeverity}), a
 * plain-English message and the place in the draft they apply to. Checks with several items (unanswered issues,
 * unanswered demand lines, unverified citations) give one finding per item, so an admin overrides one item at a time.
 */
public final class DraftFindings {

    private DraftFindings() {}

    /** The 15 reply sections' titles (as the assembly names them). */
    static final Map<Integer, String> SECTION_TITLES = Map.ofEntries(
            Map.entry(1, "Executive Summary"), Map.entry(2, "Notice Understanding"), Map.entry(3, "Factual Background"),
            Map.entry(4, "Issue-wise Response"), Map.entry(5, "Para-wise Reply"), Map.entry(6, "Legal Submissions"),
            Map.entry(7, "Procedural Objections"), Map.entry(8, "Cross-Examination Request"),
            Map.entry(9, "Related Context from Other Registrations"), Map.entry(10, "Documents Enclosed"),
            Map.entry(11, "Annexure Index"), Map.entry(12, "Prayer"), Map.entry(13, "Internal Partner Note"),
            Map.entry(14, "Client Summary"), Map.entry(15, "Filing Checklist"));

    /**
     * Checks the edit re-check runs again on the edited text (deterministic, no model call). A finding of any other check
     * is carried to the edited version unchanged: it closes only by an admin override.
     */
    public static final Set<String> RECHECKED_ON_EDIT = Set.of(
            "CHECK_ALL_SECTIONS_PRESENT", "CHECK_EVERY_ISSUE_ANSWERED", "CHECK_PARA_MAP_ANSWERED", "CHECK_FIGURE_CONSISTENCY",
            "CHECK_NO_UNRESOLVED_PLACEHOLDERS", "CHECK_MARKERS_LIST", "CHECK_PROCEEDING_CONSISTENT",
            "CHECK_DEMAND_LINES_ANSWERED", "CHECK_OBJECTIONS_COVERED", "CHECK_UNSURE_RESOLVED", "CHECK_NO_ANONYMISATION_TOKENS",
            "CHECK_AI_CITATIONS_VERIFIED",
            "CHECK_TEMPLATE_CITATIONS_VERIFIED");

    public static String location(Integer sectionNum) {
        if (sectionNum == null) return null;
        String title = SECTION_TITLES.get(sectionNum);
        return String.format(Locale.ROOT, "Section %02d%s", sectionNum, title != null ? " " + title : "");
    }

    /** The findings of the failed checks (passed checks give none). */
    public static List<DraftFinding> fromChecks(List<DraftCheckResult> checks) {
        List<DraftFinding> out = new ArrayList<>();
        Set<String> keys = new java.util.HashSet<>();
        for (DraftCheckResult c : checks != null ? checks : List.<DraftCheckResult>of()) {
            if (c == null || c.passed() || c.checkName() == null) continue;
            for (DraftFinding f : fromCheck(c)) {
                if (keys.add(f.key())) out.add(f);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    static List<DraftFinding> fromCheck(DraftCheckResult c) {
        String name = c.checkName();
        String base = FindingSeverity.base(name);
        String severity = FindingSeverity.of(name);
        Map<String, Object> d = c.details() != null ? c.details() : Map.of();
        List<DraftFinding> out = new ArrayList<>();
        switch (base) {
            case "CHECK_EVERY_ISSUE_ANSWERED" -> {
                for (Object n : list(d.get("unanswered_issues"))) {
                    out.add(f(name + "#" + n, name, severity, "Issue #" + n + " of the notice is not answered: no reply to it in"
                            + " Section 04 (issue-wise response), 06 (legal submissions) or 07 (procedural objections).", 4,
                            Map.of("issue_no", n)));
                }
            }
            case "CHECK_DEMAND_LINES_ANSWERED" -> {
                for (Object o : list(d.get("unanswered"))) {
                    Map<String, Object> l = o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                    String section = l.get("section") != null ? " under " + l.get("section") : "";
                    out.add(f(name + "#" + l.get("key"), name, severity, "The notice demands " + lower(l.get("kind")) + " of "
                            + l.get("amount") + section + ", but no answering section of the reply (04 to 07) states this"
                            + " amount or deals with it. Notice text: \"" + l.get("notice_text") + "\"", 4, l));
                }
            }
            case "CHECK_OBJECTIONS_COVERED" -> {
                for (Object o : list(d.get("uncovered"))) {
                    Map<String, Object> ob = o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                    String paras = ob.get("paras_text") != null && !ob.get("paras_text").toString().isBlank() ? ", " + ob.get("paras_text") : "";
                    String title = ob.get("title") != null && !ob.get("title").toString().isBlank() ? " \"" + ob.get("title") + "\"" : "";
                    List<?> lines = list(ob.get("demand_lines"));
                    out.add(f(name + "#" + ob.get("key"), name, severity, ob.get("label") + " of the notice" + title + " (" + ob.get("amounts_text")
                            + paras + ") is not answered: the system did not identify it as an issue, so no reply was drafted for it."
                            + " A CA must add the reply at the marked gap in Section 04 (issue #" + ob.get("issue_no") + ")"
                            + (lines.isEmpty() ? "." : "; the notice's demand clauses propose for it: " + join(lines) + "."), 4, ob));
                }
            }
            case "CHECK_UNSURE_RESOLVED" -> {
                for (Object o : list(d.get("unsure"))) {
                    Map<String, Object> u = o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                    List<String> cands = new ArrayList<>();
                    for (Object cand : list(u.get("candidates"))) {
                        Map<String, Object> cm = cand instanceof Map<?, ?> cmap ? (Map<String, Object>) cmap : Map.of();
                        String t = String.valueOf(cm.get("card_id"));
                        if (cm.get("title") != null && !cm.get("title").toString().isBlank()) t += " (" + cm.get("title") + ")";
                        if (cm.get("ready_draft_not_valid") != null) t += " [ready draft not valid: " + cm.get("ready_draft_not_valid") + "]";
                        cands.add(t);
                    }
                    List<?> facts = list(u.get("deciding_facts"));
                    String ids = cands.size() <= 1 ? String.join("", cands)
                            : String.join(", ", cands.subList(0, cands.size() - 1)) + " and " + cands.get(cands.size() - 1);
                    out.add(f(name + "#issue-" + u.get("issue_no"), name, severity, "Issue #" + u.get("issue_no") + " needs a CA's choice:"
                            + " the system could not decide between " + ids + ", because the notice does not state the fact that"
                            + " decides between them, so no reply was drafted for it. To decide: " + (facts.isEmpty()
                            ? "compare each candidate's decisive facts with the client's file" : join(facts)) + ". Choose the"
                            + " entry (POST /v1/drafts/{id}/issues/" + u.get("issue_no") + "/choose) and write the reply at the marked"
                            + " gap in Section 04.", 4, u));
                }
            }
            case "CHECK_ISSUES_WITHOUT_OBJECTION" -> {
                List<String> items = new ArrayList<>();
                for (Object o : list(d.get("issues"))) {
                    Map<String, Object> im = o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                    items.add("issue #" + im.get("issue_no") + " (notice paragraphs " + join(im.get("notice_paras"))
                            + (im.get("amount") != null ? ", amount " + im.get("amount") : "") + ")");
                }
                out.add(f(name, name, severity, items.size() + " issue(s) the system identified map to no objection the code found in"
                        + " the notice: " + String.join("; ", items) + ". The system may have split an objection or found one the layout"
                        + " reader missed; check these issues against the notice.", 4, d));
            }
            case "CHECK_MATCHING_LOG" -> out.add(f(name, name, severity, "The matching log of this draft (the shortlist shown to the"
                    + " system, the cost of the matching step and the rank of each chosen entry) was " + d.getOrDefault("reason", "not recorded")
                    + ". The draft itself is complete; only the measurement of the matching step is missing.", 13, d));
            case "CHECK_OBJECTIONS_COUNTED" -> out.add(f(name, name, severity, "The notice's objections could not be counted by code"
                    + " for this layout; the issue list is the system's reading only. Check the reply answers every objection of the"
                    + " notice.", 4, d));
            case "CHECK_AI_CITATIONS_VERIFIED" -> {
                for (Object o : list(d.get("unverified"))) {
                    String label = String.valueOf(o);
                    int bracket = label.indexOf(" [");
                    String caseName = bracket > 0 ? label.substring(0, bracket) : label;
                    out.add(f(name + "#" + CitationVerificationAgent.citationIdentity(caseName), name, severity,
                            "Citation " + caseName + " was not verified against IndianKanoon (" + (bracket > 0
                                    ? label.substring(bracket + 2, label.length() - (label.endsWith("]") ? 1 : 0)) : "status unknown")
                                    + "). Check it or remove it from the text.", null, Map.of("case", caseName, "label", label)));
                }
            }
            case "CHECK_TEMPLATE_CITATIONS_VERIFIED" -> {
                for (Object o : list(d.get("unverified"))) {
                    Map<String, Object> cd = o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                    String caseName = String.valueOf(cd.get("case"));
                    if (cd.containsKey("card_id")) {
                        // the stored one-time library result (phase A2): a library problem, not a problem of this draft
                        out.add(f(name + "#" + CitationVerificationAgent.citationIdentity(caseName), name, severity,
                                "Template citation " + caseName + " (library entry: card " + cd.get("card_id") + ", template "
                                        + cd.get("template_id") + " version " + cd.get("template_version") + ") failed the one-time library"
                                        + " check: " + libraryWhy(cd) + ". This is a library problem: fix it in the library entry or have a"
                                        + " partner verify it.", null, cd));
                        continue;
                    }
                    String status = String.valueOf(cd.get("status"));
                    String why = "NOT_CHECKED".equals(status) ? "it could not be checked" + (cd.get("reason") != null
                            ? " (" + cd.get("reason") + ")" : "") + ", so it is unverified"
                            : "NOT_FOUND".equals(status) ? "no judgment with this name was found"
                            : "it matched only partly (" + status + (cd.get("reason") != null ? ": " + cd.get("reason") : "") + ")";
                    out.add(f(name + "#" + CitationVerificationAgent.citationIdentity(caseName), name, severity,
                            "Template citation " + caseName + " is not verified: " + why + ". Check it or remove it from the text.",
                            null, cd));
                }
            }
            case "CHECK_LIBRARY_CITATIONS_PENDING" -> {
                List<String> items = new ArrayList<>();
                int i = 1;
                for (Object o : list(d.get("citations"))) {
                    Map<String, Object> cd = o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                    items.add((i++) + ". " + cd.get("citation") + " (" + cd.get("source") + "): " + cd.get("note"));
                }
                out.add(f(name, name, severity, items.size() + " citation(s) in this reply are not yet verified in the library"
                        + " (no search was made for this draft, no cost): " + String.join("; ", items) + ". Run the one-time library"
                        + " check or have a partner record a manual verification.", null, d));
            }
            case "CHECK_OFFICIAL_REFERENCES" -> out.add(f(name, name, severity,
                    "Official references used in this reply (not case law, not searched): " + officialList(d) + ".", null, d));
            case "CHECK_FIGURE_CONSISTENCY" -> out.add(f(name, name, severity,
                    "Figures in the reply do not match the notice: " + join(d.get("mismatches")) + ".", 1, d));
            case "CHECK_NO_UNRESOLVED_PLACEHOLDERS" -> {
                List<String> parts = new ArrayList<>();
                addIf(parts, "unfilled template variables {{...}}: ", d.get("unresolved_placeholders"));
                addIf(parts, "unresolved references: ", d.get("unresolved_refs"));
                addIf(parts, "the word \"null\" where a value belongs: ", d.get("null_values"));
                addIf(parts, "stray [[ markers: ", d.get("stray_markers"));
                addIf(parts, "internal text: ", d.get("internal_text"));
                out.add(f(name, name, severity, "The client-facing text still contains " + String.join("; ", parts) + ".", null, d));
            }
            case "CHECK_MARKERS_LIST" -> {
                List<String> parts = new ArrayList<>();
                addIf(parts, "missing information [[MISSING: ...]]: ", d.get("missing_markers"));
                addIf(parts, "facts to confirm with the client [[CONFIRM: ...]]: ", d.get("confirm_markers"));
                addIf(parts, "parts not yet written [[PENDING_AI: ...]]: ", d.get("pending_ai_markers"));
                out.add(f(name, name, severity, "The draft still has open markers to fill in: " + String.join("; ", parts) + ".", null, d));
            }
            case "CHECK_NO_ANONYMISATION_TOKENS" -> out.add(f(name, name, severity,
                    "The final text still contains anonymisation placeholders instead of the real details: "
                            + join(d.get("tokens")) + ".", null, d));
            case "CHECK_PROCEEDING_CONSISTENT" -> out.add(f(name, name, severity,
                    "The reply does not match the notice's proceeding (" + d.get("notice_section") + "): " + join(d.get("problems")) + ".",
                    12, d));
            case "CHECK_ALL_SECTIONS_PRESENT" -> out.add(f(name, name, severity,
                    "The reply is missing section(s) " + join(d.get("missing_sections")) + " of the 15-section format.", null, d));
            case "FLAG_TEMPLATE_WINDOW_MISMATCH" -> out.add(f(name, name, severity,
                    "No version of the reply template for card " + d.getOrDefault("card_id", "?") + " covers the issue period "
                            + d.getOrDefault("period", "?") + "; version " + d.getOrDefault("template_version", "?") + " (in force "
                            + blankAs(d.get("template_effective_from"), "?") + " to " + blankAs(d.get("template_effective_to"), "open")
                            + ") was used. The law in force for the period may differ.", 4, d));
            case "FLAG_PERIOD_NOT_NORMALISED" -> out.add(f(name, name, severity,
                    "The issue period \"" + d.getOrDefault("period", "") + "\" could not be read, so the latest version "
                            + d.getOrDefault("template_version", "?") + " of the reply template for card " + d.getOrDefault("card_id", "?")
                            + " was used without checking it covers the period.", 4, d));
            case "STAGE_MISMATCH" -> out.add(f(name, name, severity,
                    "Issue " + name.substring(name.indexOf('#') + 1) + ": the matched card belongs to another stage of proceedings"
                            + " than the notice (" + d.getOrDefault("detail", d.getOrDefault("flag", "")) + ").", 4, d));
            case "CARD_NOT_SHOWN" -> out.add(f(name, name, severity,
                    "Issue " + name.substring(name.indexOf('#') + 1) + ": the system proposed entry "
                            + flagDetail(d.get("flag")) + ", which it was not shown; treated as no match. The issue was"
                            + " written without a ready draft: check the entry and the reply.", 4, d));
            case "REDUCED_FROM_UNSURE" -> out.add(f(name, name, severity,
                    "Issue " + name.substring(name.indexOf('#') + 1) + ": the system was unsure between two or more library entries,"
                            + " but fewer than two could be used (" + flagDetail(d.get("flag")) + "). Check the entry and the reply"
                            + " for this issue.", 4, d));
            case "UNKNOWN_STATUS" -> out.add(f(name, name, severity,
                    "Issue " + name.substring(name.indexOf('#') + 1) + ": the system answered a match status it is not allowed to"
                            + " give (\"" + flagDetail(d.get("flag")) + "\"); it was read as unsure when it named two shown entries,"
                            + " else as no match. Check the issue.", 4, d));
            case "UNSURE_CANDIDATE_NOT_SHOWN" -> out.add(f(name, name, severity,
                    "Issue " + name.substring(name.indexOf('#') + 1) + ": the system named entry " + flagDetail(d.get("flag"))
                            + " as a candidate although it was not shown to it; the entry was dropped from the candidates.", 4, d));
            case "READY_DRAFT_NOT_VALID" -> {
                String detail = flagDetail(d.get("flag"));
                int colon = detail.indexOf(':');
                String card = colon > 0 ? detail.substring(0, colon).trim() : detail;
                String why = colon > 0 ? detail.substring(colon + 1).trim() : "reason not recorded";
                out.add(f(name, name, severity, "Issue " + name.substring(name.indexOf('#') + 1) + ": the ready draft of library entry "
                        + card + " was not used because it is not valid for this notice (" + why + "). The issue was written"
                        + " without a ready draft: check the reply for this issue.", 4, d));
            }
            case "CHECK_READY_DRAFT_VALIDITY_RECORDED" -> {
                List<String> items = new ArrayList<>();
                for (Object o : list(d.get("entries"))) {
                    Map<String, Object> e = o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                    items.add("issue #" + e.get("issue_no") + ": entry " + e.get("card_id") + " (ready draft " + e.get("template_id")
                            + " version " + e.get("template_version") + "): " + join(e.get("not_recorded")));
                }
                out.add(f(name, name, severity, items.size() + " ready draft(s) used in this reply have no recorded validity for some"
                        + " part (period, section or stage), so the system could not check them: " + String.join("; ", items)
                        + ". The library owner should record these in the library.", 4, d));
            }
            case "FLAG_STAGE_TEMPLATE_MISSING" -> out.add(f(name, name, severity,
                    "No prayer / filing checklist template exists for this notice's stage; Sections 12 and 15 hold a placeholder.",
                    12, d));
            case "FLAG_HEADER_READING_DISAGREES" -> out.add(f(name, name, severity,
                    "The quick upload reading and the notice text disagree; the draft follows the notice text. "
                            + join(d.get("disagreements")), 2, d));
            case "FLAG_TOTAL_DEMAND_RECONCILIATION" -> out.add(f(name, name, severity,
                    String.valueOf(d.getOrDefault("message", "The total demand could not be reconciled with the notice.")), 1, d));
            case "FLAG_ISSUE_MATCHES_NOT_SAVED" -> out.add(f(name, name, severity,
                    "The issue-by-issue match record of this draft (" + d.getOrDefault("issues", "?") + " issue(s): cards chosen,"
                            + " why, facts to confirm) could not be saved, so the website cannot show it. The draft itself is"
                            + " complete. Reason: " + d.getOrDefault("reason", "not recorded") + ".", 13, d));
            default -> out.add(f(name, name, severity, readable(base) + " did not pass" + summary(d) + ".", null, d));
        }
        if (out.isEmpty()) {
            // a failed per-item check whose details list no item: one finding for the whole check
            out.add(f(name, name, severity, readable(base) + " did not pass" + summary(d) + ".", null, d));
        }
        return out;
    }

    /** What the one-time library check found for a template citation, in plain English. */
    private static String libraryWhy(Map<String, Object> cd) {
        String status = String.valueOf(cd.get("status"));
        Object reason = cd.get("reason");
        if ("not_found".equals(status)) {
            if ("manual".equals(cd.get("check_method"))) return "a partner confirmed it cannot be found" + (reason != null ? " (" + reason + ")" : "");
            return "no judgment with this name was found on IndianKanoon" + (reason != null ? " (" + reason + ")" : "");
        }
        StringBuilder sb = new StringBuilder("it matched only partly");
        if (reason != null) sb.append(" (").append(reason).append(")");
        if (cd.get("found") instanceof Map<?, ?> found && !found.isEmpty()) {
            sb.append("; closest judgment found: ").append(found.get("title"));
            if (found.get("court") != null) sb.append(", ").append(found.get("court"));
            if (found.get("date") != null) sb.append(", ").append(found.get("date"));
        }
        return sb.toString();
    }

    /** The official references by class, the "[VERIFY]" ones first. */
    @SuppressWarnings("unchecked")
    private static String officialList(Map<String, Object> d) {
        List<String> verify = new ArrayList<>();
        Map<String, List<String>> byClass = new LinkedHashMap<>();
        for (Object o : list(d.get("references"))) {
            Map<String, Object> r = o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            String label = com.noticedesk.api.service.citations.ReferenceClass.ofCode(String.valueOf(r.get("class"))).label();
            if (Boolean.TRUE.equals(r.get("verify"))) verify.add("[VERIFY] " + r.get("reference") + " (" + label + ")");
            else byClass.computeIfAbsent(label, k -> new ArrayList<>()).add(String.valueOf(r.get("reference")));
        }
        List<String> parts = new ArrayList<>();
        if (!verify.isEmpty()) parts.add("marked to verify: " + String.join("; ", verify));
        byClass.forEach((k, v) -> parts.add(k + ": " + String.join("; ", v)));
        return parts.isEmpty() ? "(none listed)" : String.join(". ", parts);
    }

    private static DraftFinding f(String key, String check, String severity, String message, Integer section, Map<String, Object> d) {
        return new DraftFinding(key, FindingSeverity.base(check), severity, message, section, location(section),
                d != null ? new LinkedHashMap<>(d) : Map.of());
    }

    private static List<?> list(Object o) {
        if (o instanceof List<?> l) return l;
        if (o instanceof java.util.Collection<?> c) return new ArrayList<>(c);
        return List.of();
    }

    private static String join(Object o) {
        List<String> parts = new ArrayList<>();
        for (Object x : list(o)) parts.add(String.valueOf(x));
        return parts.isEmpty() ? "(details not recorded)" : String.join("; ", parts);
    }

    private static void addIf(List<String> parts, String label, Object items) {
        List<?> l = list(items);
        if (!l.isEmpty()) parts.add(label + join(l));
    }

    private static String lower(Object o) {
        return o == null ? "an amount" : o.toString().toLowerCase(Locale.ROOT);
    }

    /** The text after the name of an issue flag ("card_not_shown: NDK-101" -> "NDK-101"); "?" when there is none. */
    static String flagDetail(Object flag) {
        String s = flag != null ? flag.toString() : "";
        int colon = s.indexOf(':');
        String d = colon >= 0 ? s.substring(colon + 1).trim() : "";
        return d.isEmpty() ? "?" : d;
    }

    private static Object blankAs(Object o, String alt) {
        return o == null || o.toString().isBlank() ? alt : o;
    }

    /** "CHECK_PARA_MAP_ANSWERED" -> "Check: para map answered"; "FLAG_X_Y" -> "Flag: x y". */
    static String readable(String base) {
        String s = base.toLowerCase(Locale.ROOT);
        if (s.startsWith("check_")) return "Check: " + s.substring(6).replace('_', ' ');
        if (s.startsWith("flag_")) return "Flag: " + s.substring(5).replace('_', ' ');
        return s.replace('_', ' ');
    }

    private static String summary(Map<String, Object> d) {
        Object flag = d.get("flag");
        if (flag != null) return " (" + flag + ")";
        return "";
    }
}
