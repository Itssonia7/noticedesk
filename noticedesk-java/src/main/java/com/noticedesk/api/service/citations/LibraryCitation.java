package com.noticedesk.api.service.citations;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * One verification record of a template citation (table {@code library_citations}, V38): which template version and
 * card it belongs to, the citation as written, its normalised key and class, and the result of the one-time check.
 */
public record LibraryCitation(
        UUID citationId,
        String templateId,
        int templateVersion,
        String cardId,
        String citationText,
        String normalisedKey,
        String refClass,
        boolean verifyMarker,
        String status,
        String matchedTitle,
        String matchedCourt,
        String matchedDate,
        String matchedUrl,
        String matchedDocId,
        String checkDetail,
        OffsetDateTime checkedAt,
        String checkMethod,
        int searchCount,
        int searchAttempts,
        String manualBy,
        OffsetDateTime manualAt,
        String manualSource,
        String manualNote,
        OffsetDateTime retiredAt
) {
    // statuses
    public static final String UNCHECKED = "unchecked";
    public static final String VERIFIED = "verified";
    public static final String PARTIAL = "partial";
    public static final String NOT_FOUND = "not_found";
    public static final String VERIFIED_MANUALLY = "verified_manually";
    public static final String NOT_SEARCHABLE = "not_searchable";
    public static final Set<String> STATUSES = Set.of(UNCHECKED, VERIFIED, PARTIAL, NOT_FOUND, VERIFIED_MANUALLY, NOT_SEARCHABLE);
    /** Statuses that are a result: copied to a new record of the same key instead of searching again. */
    public static final Set<String> RESULTS = Set.of(VERIFIED, PARTIAL, NOT_FOUND, VERIFIED_MANUALLY);

    // check methods
    public static final String METHOD_INDIANKANOON = "indiankanoon";
    public static final String METHOD_MANUAL = "manual";
    public static final String METHOD_COPIED = "copied";
    public static final String METHOD_CLASSIFIER = "classifier";

    public ReferenceClass referenceClass() {
        return ReferenceClass.ofCode(refClass);
    }

    public boolean retired() {
        return retiredAt != null;
    }

    /** A new record of a citation found in a template (status from its class: case law and rulings unchecked). */
    public static LibraryCitation fresh(String templateId, int version, String cardId, ReferenceClassifier.Reference ref,
                                        OffsetDateTime now) {
        boolean searchableLater = ref.refClass() == ReferenceClass.CASE_LAW || ref.refClass() == ReferenceClass.ADVANCE_RULING;
        return new LibraryCitation(UUID.randomUUID(), templateId, version, cardId, ref.raw().trim(), ref.key(), ref.refClass().code(),
                ref.verifyMarker(), searchableLater ? UNCHECKED : NOT_SEARCHABLE, null, null, null, null, null,
                searchableLater ? null : "not case law: " + ref.refClass().label() + ", never searched",
                searchableLater ? null : now, searchableLater ? null : METHOD_CLASSIFIER, 0, 0, null, null, null, null, null);
    }

    /** This record with the result fields of {@code from} (status, match, check), marked as copied. */
    public LibraryCitation withResultOf(LibraryCitation from, OffsetDateTime now) {
        return new LibraryCitation(citationId, templateId, templateVersion, cardId, citationText, normalisedKey, refClass, verifyMarker,
                from.status, from.matchedTitle, from.matchedCourt, from.matchedDate, from.matchedUrl, from.matchedDocId,
                from.checkDetail, now, METHOD_COPIED, 0, searchAttempts, from.manualBy, from.manualAt, from.manualSource,
                from.manualNote, retiredAt);
    }

    /** This record with the result of a search ({@code status}, match fields, detail, searches made). */
    public LibraryCitation withSearchResult(String status, String title, String court, String date, String url, String docId,
                                            String detail, int searches, OffsetDateTime now) {
        return new LibraryCitation(citationId, templateId, templateVersion, cardId, citationText, normalisedKey, refClass, verifyMarker,
                status, title, court, date, url, docId, detail, now, METHOD_INDIANKANOON, searches, searchAttempts + 1,
                manualBy, manualAt, manualSource, manualNote, retiredAt);
    }

    /** This record after a search that did not complete (API error): still unchecked, one attempt counted. */
    public LibraryCitation withFailedAttempt(String detail, int searches, OffsetDateTime now) {
        return new LibraryCitation(citationId, templateId, templateVersion, cardId, citationText, normalisedKey, refClass, verifyMarker,
                UNCHECKED, matchedTitle, matchedCourt, matchedDate, matchedUrl, matchedDocId, detail, now, METHOD_INDIANKANOON,
                searches, searchAttempts + 1, manualBy, manualAt, manualSource, manualNote, retiredAt);
    }

    /** This record after a partner's manual verification or confirmation. */
    public LibraryCitation withManual(String status, String by, String source, String note, OffsetDateTime now) {
        return new LibraryCitation(citationId, templateId, templateVersion, cardId, citationText, normalisedKey, refClass, verifyMarker,
                status, matchedTitle, matchedCourt, matchedDate, matchedUrl, matchedDocId,
                VERIFIED_MANUALLY.equals(status) ? "verified by a partner" : "confirmed not found by a partner",
                now, METHOD_MANUAL, searchCount, searchAttempts, by, now, source, note, retiredAt);
    }

    public LibraryCitation withRetiredAt(OffsetDateTime at) {
        return new LibraryCitation(citationId, templateId, templateVersion, cardId, citationText, normalisedKey, refClass, verifyMarker,
                status, matchedTitle, matchedCourt, matchedDate, matchedUrl, matchedDocId, checkDetail, checkedAt, checkMethod,
                searchCount, searchAttempts, manualBy, manualAt, manualSource, manualNote, at);
    }

    /** The record as the admin routes return it (JSON field names = column names). */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("citation_id", citationId);
        m.put("template_id", templateId);
        m.put("template_version", templateVersion);
        m.put("card_id", cardId);
        m.put("citation_text", citationText);
        m.put("normalised_key", normalisedKey);
        m.put("ref_class", refClass);
        m.put("verify_marker", verifyMarker);
        m.put("status", status);
        m.put("matched_title", matchedTitle);
        m.put("matched_court", matchedCourt);
        m.put("matched_date", matchedDate);
        m.put("matched_url", matchedUrl);
        m.put("matched_doc_id", matchedDocId);
        m.put("check_detail", checkDetail);
        m.put("checked_at", checkedAt != null ? checkedAt.toString() : null);
        m.put("check_method", checkMethod);
        m.put("search_count", searchCount);
        m.put("search_attempts", searchAttempts);
        m.put("manual_by", manualBy);
        m.put("manual_at", manualAt != null ? manualAt.toString() : null);
        m.put("manual_source", manualSource);
        m.put("manual_note", manualNote);
        m.put("retired_at", retiredAt != null ? retiredAt.toString() : null);
        return m;
    }
}
