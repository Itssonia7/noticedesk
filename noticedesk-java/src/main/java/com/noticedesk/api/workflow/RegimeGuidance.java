package com.noticedesk.api.workflow;

import java.util.List;
import java.util.Locale;

/**
 * Regime-aware drafting guidance and reply-format profiles for the one-shot drafting path
 * ({@link WorkflowDispatcher#dispatchGenerateDraft}), ported from the Python
 * {@code apps/api/app/agents/regime_guidance.py}.
 *
 * <p>The matter's law decides the regime (Income Tax: DIRECT, otherwise INDIRECT) and the provision the
 * Prayer cites for a personal hearing; the partner's reply-format choice decides which sections the reply
 * has. Both are rendered as text blocks for the user prompt.
 *
 * <p>Not ported yet: the Python block also lists the canonical authorities of the citation whitelist for
 * the regime. That case list is not copied into Java here; the regime line still tells the model which
 * courts and tribunals belong to the regime.
 */
public final class RegimeGuidance {

    public enum Regime { DIRECT, INDIRECT }

    public static final List<String> FORMAT_PROFILES =
            List.of("full_submission", "tabular_reconciliation", "adjournment");

    private RegimeGuidance() {}

    /** Maps {@code matters.law} / {@code notices.law} ('IT' / 'GST' / ...) to the regime. */
    public static Regime regimeForLaw(String law) {
        String normalised = law == null ? "" : law.strip().toUpperCase(Locale.ROOT);
        return switch (normalised) {
            case "IT", "INCOME TAX", "INCOME_TAX" -> Regime.DIRECT;
            default -> Regime.INDIRECT;
        };
    }

    /** The provision the Prayer should cite when requesting a personal hearing. */
    public static String hearingProvision(String law, String documentType) {
        if (regimeForLaw(law) == Regime.DIRECT) {
            return "Section 144B(6)(vii) read with Section 144B(7) of the Income-tax "
                    + "Act, 1961 (personal hearing in faceless assessment, conducted "
                    + "through video conferencing)";
        }
        String doc = documentType == null ? "" : documentType.toUpperCase(Locale.ROOT);
        if (doc.contains("ASMT")) {
            // ASMT-10 scrutiny: hearing is sought before proceeding to s.73/74.
            return "Section 61 read with Section 75(4) of the CGST Act, 2017 (and the "
                    + "corresponding State GST Act)";
        }
        return "Section 75(4) of the CGST Act, 2017 (and the corresponding State GST Act)";
    }

    /** The REGIME GUIDANCE block: regime scope of authorities and the hearing provision. */
    public static String renderRegimeGuidance(String law, String documentType) {
        String scope = regimeForLaw(law) == Regime.DIRECT
                ? "Regime: DIRECT TAX (Income-tax Act, 1961). Cite only Supreme "
                  + "Court, High Court (direct-tax benches) and ITAT authorities. Do "
                  + "NOT cite Central Excise / Customs / Service Tax / GST / CESTAT "
                  + "decisions."
                : "Regime: INDIRECT TAX (CGST / SGST / IGST Acts, with Central "
                  + "Excise / Service Tax precedents where the principle carries "
                  + "over). Cite Supreme Court, High Court, CESTAT / GSTAT "
                  + "authorities. Do NOT cite Income-tax Act / ITAT decisions.";
        return scope + "\n\n"
                + "Personal-hearing provision for the Prayer: "
                + hearingProvision(law, documentType) + ".";
    }

    /** The REPLY FORMAT block; an unknown or absent profile is the full submission. */
    public static String renderFormatProfile(String profile) {
        String p = profile != null && FORMAT_PROFILES.contains(profile) ? profile : "full_submission";
        return switch (p) {
            case "tabular_reconciliation" -> """
                    Profile: TABULAR RECONCILIATION + COVERING NOTE. Suited to simple \
                    mismatch / inquiry notices (e.g. s.142(1) IT, ASMT-10). Emit ONLY \
                    these sections:
                      01 Covering Letter — 2-4 short paragraphs: reference the notice \
                    (DIN, date), state that the reconciliation is enclosed, and \
                    summarise the outcome.
                      04 Reconciliation Statement — an HTML <table> with a header row \
                    (<thead>) and one row per discrepancy: Item / As per notice / As per \
                    books or return / Difference / Explanation & supporting document. \
                    Add a totals row.
                      10 Documents Enclosed — numbered <ol>.
                      12 Prayer — one paragraph: accept the reconciliation and drop the \
                    proceedings; request a personal hearing only if any item remains \
                    disputed.
                      13 Internal Partner Note and 14 Client Summary — as usual.
                      15 Filing Checklist — numbered <ol>.
                    Keep legal argument brief; no separate Legal Submissions section \
                    unless an item cannot be reconciled on facts.""";
            case "adjournment" -> """
                    Profile: ADJOURNMENT / TIME-EXTENSION PETITION. The client needs \
                    more time; do NOT argue the merits. Emit ONLY these sections:
                      01 Petition for Adjournment — reference the notice (DIN, date, \
                    due date), state the specific reasons more time is needed (e.g. \
                    documents being collated from the client, the authorised \
                    representative's prior engagements), and request a specific \
                    extension of 15 to 30 days. Use [ASSUMED — please verify] for \
                    any reason not supported by the inputs.
                      10 Documents Enclosed — numbered <ol> (authorisation letter \
                    etc.; may be short).
                      12 Prayer — grant the extension to a specific date and keep \
                    proceedings in abeyance till then; reserve the right to file \
                    detailed submissions.
                      13 Internal Partner Note and 14 Client Summary — as usual \
                    (Client Summary lists what the client must send and by when).
                      15 Filing Checklist — numbered <ol>.
                    No citations are needed.""";
            default -> "Profile: COMPREHENSIVE SUBMISSIONS. Produce the full section list "
                    + "described in the system prompt (01-07, 10-15, plus 08 / 09 when they "
                    + "apply).";
        };
    }
}
