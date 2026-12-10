package com.noticedesk.api.service.citations;

import java.util.Locale;

/**
 * The kind of a legal reference in a reply (template or AI text), decided by {@link ReferenceClassifier} without a model
 * call. Only {@link #CASE_LAW} is ever sent to the IndianKanoon case-law search.
 */
public enum ReferenceClass {
    /** Court judgments and orders, tribunal orders included (party v. party, "In re", writ / appeal numbers, law reports). */
    CASE_LAW,
    /** AAR / AAAR rulings. Not searched (IndianKanoon coverage not established); a partner verifies them. */
    ADVANCE_RULING,
    /** Sections, sub-sections, rules, schedules, entries of an Act or Rules, and the Constitution. */
    STATUTE,
    NOTIFICATION,
    CIRCULAR,
    /** CBIC instructions, removal-of-difficulty orders, office memoranda, guidelines. */
    INSTRUCTION_OR_ORDER,
    /** FAQs, press releases, flyers. */
    FAQ_OR_PRESS,
    OTHER;

    /** The stored / JSON spelling: "case_law", "advance_ruling", ... */
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** The class of a stored spelling ("case_law"); OTHER for an unknown one. */
    public static ReferenceClass ofCode(String code) {
        if (code == null) return OTHER;
        try {
            return valueOf(code.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return OTHER;
        }
    }

    /** Plain-English label for findings and the partner note. */
    public String label() {
        return switch (this) {
            case CASE_LAW -> "case law";
            case ADVANCE_RULING -> "advance ruling";
            case STATUTE -> "statute";
            case NOTIFICATION -> "notification";
            case CIRCULAR -> "circular";
            case INSTRUCTION_OR_ORDER -> "instruction / order";
            case FAQ_OR_PRESS -> "FAQ / press release";
            case OTHER -> "other reference";
        };
    }

    /** True only for case law: the one class a draft run may search on IndianKanoon (AI-written text only). */
    public boolean searchable() {
        return this == CASE_LAW;
    }

    /** Statutes, notifications, circulars, instructions / orders, FAQs / press and other: never searched, never blocking. */
    public boolean official() {
        return this != CASE_LAW && this != ADVANCE_RULING;
    }
}
