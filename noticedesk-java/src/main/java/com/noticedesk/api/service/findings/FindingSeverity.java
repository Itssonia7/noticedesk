package com.noticedesk.api.service.findings;

import java.util.Locale;
import java.util.Set;

/**
 * The one place that decides whether a draft check finding is {@code blocking} or a {@code warning}.
 *
 * <p>A blocking finding stops the draft leaving the system: export to Word, approval and marking final answer 409 while
 * one is open. It closes when the edited text passes the check again, or when a firm admin overrides it with a written
 * reason. Everything not listed here is a warning (shown, never blocking).
 */
public final class FindingSeverity {

    public static final String BLOCKING = "blocking";
    public static final String WARNING = "warning";

    /**
     * Blocking checks:
     * <ul>
     *   <li>an issue or demand of the notice the reply does not answer: CHECK_EVERY_ISSUE_ANSWERED (the matcher's issues)
     *       and CHECK_DEMAND_LINES_ANSWERED (demand lines read from the notice text by code), and CHECK_OBJECTIONS_COVERED
     *       (an objection the code counted in the notice that no issue the matcher returned covers; phase A3), and
     *       CHECK_UNSURE_RESOLVED (an issue the matcher could not decide between two or three cards, awaiting a CA's choice
     *       and reply; phase A4);</li>
     *   <li>total demand / figures not matching the notice: CHECK_FIGURE_CONSISTENCY;</li>
     *   <li>a CASE-LAW citation that failed verification or was never verified: CHECK_AI_CITATIONS_VERIFIED (AI-written
     *       case law searched in this run) and CHECK_TEMPLATE_CITATIONS_VERIFIED (template case law whose stored one-time
     *       library result is not_found or partial: a library problem);</li>
     *   <li>an unfilled placeholder or anonymisation token in the final text: CHECK_NO_UNRESOLVED_PLACEHOLDERS,
     *       CHECK_MARKERS_LIST ([[MISSING]], [[CONFIRM]], [[PENDING_AI]] markers), CHECK_NO_ANONYMISATION_TOKENS;</li>
     *   <li>a section / stage mismatch: CHECK_PROCEEDING_CONSISTENT, STAGE_MISMATCH (issue flag), and
     *       FLAG_STAGE_TEMPLATE_MISSING (no prayer / checklist template for the stage);</li>
     *   <li>a template used at a version that does not match the period: FLAG_TEMPLATE_WINDOW_MISMATCH (no version
     *       covers the period, the nearest was used) and FLAG_PERIOD_NOT_NORMALISED (the period could not be read, the
     *       latest version was used). Since phase A3 no template is used outside its validity (the issue takes the
     *       no-ready-draft path with a READY_DRAFT_NOT_VALID warning), so new drafts never raise these two; they stay
     *       blocking for the findings stored on drafts made before, which an edit carries forward;</li>
     *   <li>a reply missing one of its 15 sections: CHECK_ALL_SECTIONS_PRESENT;</li>
     *   <li>pipeline flags that mean part of the reply was not written: FLAG_AI_DRAFT_FAILED, FLAG_AI_BUDGET_EXHAUSTED,
     *       FLAG_SHORTLIST_AI_FAILED.</li>
     * </ul>
     */
    public static final Set<String> BLOCKING_CHECKS = Set.of(
            "CHECK_EVERY_ISSUE_ANSWERED",
            "CHECK_DEMAND_LINES_ANSWERED",
            "CHECK_OBJECTIONS_COVERED",
            "CHECK_UNSURE_RESOLVED",
            "CHECK_FIGURE_CONSISTENCY",
            "CHECK_AI_CITATIONS_VERIFIED",
            "CHECK_TEMPLATE_CITATIONS_VERIFIED",
            "CHECK_NO_UNRESOLVED_PLACEHOLDERS",
            "CHECK_MARKERS_LIST",
            "CHECK_NO_ANONYMISATION_TOKENS",
            "CHECK_PROCEEDING_CONSISTENT",
            "STAGE_MISMATCH",
            "FLAG_STAGE_TEMPLATE_MISSING",
            "FLAG_TEMPLATE_WINDOW_MISMATCH",
            "FLAG_PERIOD_NOT_NORMALISED",
            "CHECK_ALL_SECTIONS_PRESENT",
            "FLAG_AI_DRAFT_FAILED",
            "FLAG_AI_BUDGET_EXHAUSTED",
            "FLAG_SHORTLIST_AI_FAILED");

    /**
     * Warnings that group many references into ONE finding per draft (never blocking, no search, no cost):
     * CHECK_LIBRARY_CITATIONS_PENDING (template case law not yet checked in the library, advance rulings for a partner)
     * and CHECK_OFFICIAL_REFERENCES (statutes, notifications, circulars, instructions / orders, FAQs / press: listed by
     * class, never searched). Listed here for reference; like every check not in {@link #BLOCKING_CHECKS} they are warnings.
     */
    public static final Set<String> GROUPED_WARNINGS = Set.of("CHECK_LIBRARY_CITATIONS_PENDING", "CHECK_OFFICIAL_REFERENCES");

    private FindingSeverity() {}

    /** The severity of a check name; an issue flag "STAGE_MISMATCH#3" is read as "STAGE_MISMATCH". */
    public static String of(String checkName) {
        return isBlocking(checkName) ? BLOCKING : WARNING;
    }

    public static boolean isBlocking(String checkName) {
        return checkName != null && BLOCKING_CHECKS.contains(base(checkName));
    }

    /** "STAGE_MISMATCH#3" -> "STAGE_MISMATCH"; names are upper case. */
    public static String base(String checkName) {
        int hash = checkName.indexOf('#');
        return (hash >= 0 ? checkName.substring(0, hash) : checkName).trim().toUpperCase(Locale.ROOT);
    }
}
