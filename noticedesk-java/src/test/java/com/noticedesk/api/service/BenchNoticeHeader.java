package com.noticedesk.api.service;

import com.noticedesk.api.service.matching.NoticeHeaderReader;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Header fields the live pipeline runner reads from a bench notice's OCR text. Reference, date, financial year and
 * section come from {@link NoticeHeaderReader}, the same reading the website's draft run uses. Understands both header
 * styles used by the test benches:
 * <ul>
 *   <li>the committed dummy testbench: {@code Reference No: SCN/MH/2023-24/606}, {@code Date: 18-09-2023},
 *       {@code Financial Year: 2022-23}, {@code Show Cause Notice under Section 73 of ...};</li>
 *   <li>the private set: {@code Reference No.: [____________]      Dated: 24.05.2024}, a subject line with
 *       {@code FY 2019-20}, {@code Show cause notice under Section 73(1) ...}.</li>
 * </ul>
 * A bracket / underscore placeholder such as {@code [____________]} means "value not present" and is
 * returned as {@code null}, never as a value. Every accessor returns {@code null} when nothing is found.
 */
final class BenchNoticeHeader {

    private BenchNoticeHeader() {}

    /** All header fields of one notice; any of them may be {@code null}. */
    record Header(String reference, String date, String clientName, String gstin, String financialYear, String section) {}

    static Header parse(String ocr) {
        return new Header(reference(ocr), date(ocr), clientName(ocr), gstin(ocr), financialYear(ocr), section(ocr));
    }

    /** "Date:" / "Dated:" at a line start or after a run of spaces (so "Due Date:" is not taken). */
    private static final Pattern CLIENT = Pattern.compile("To,\\s*\\n(M/s [^\\n]+)");
    private static final Pattern GSTIN = Pattern.compile("GSTIN:\\s*([0-9A-Z]{15})");
    /** Only brackets, underscores, dashes, dots or spaces: a form placeholder, not a value. */
    private static final Pattern PLACEHOLDER = Pattern.compile("^[\\[\\]_\\-.\\s]*$");

    /** "Reference No:" or "Reference No.:" value; a placeholder gives {@code null} (the shared {@link NoticeHeaderReader}). */
    static String reference(String ocr) {
        return NoticeHeaderReader.noticeNumber(ocr);
    }

    /** "Date:" or "Dated:" followed by dd-mm-yyyy or dd.mm.yyyy, normalised to dd-mm-yyyy. */
    static String date(String ocr) {
        return NoticeHeaderReader.issueDate(ocr);
    }

    /** The "M/s ..." line after "To,". */
    static String clientName(String ocr) {
        return valueOrNull(find(CLIENT, ocr, 1));
    }

    /** A full 15-character GSTIN; a placeholder has no 15-character value, so it gives {@code null}. */
    static String gstin(String ocr) {
        return valueOrNull(find(GSTIN, ocr, 1));
    }

    /** "Financial Year: 2022-23", else the first "FY 2019-20" / "F.Y. 2019-20"; normalised to "2019-20". */
    static String financialYear(String ocr) {
        return NoticeHeaderReader.financialYear(ocr);
    }

    /**
     * "Show cause notice under Section 73(1)", "Notice under Section 74", else the first "under Section 73 of":
     * always "Section N" with any sub-section in brackets stripped.
     */
    static String section(String ocr) {
        NoticeHeaderReader.Section s = NoticeHeaderReader.section(ocr);
        return s != null ? s.value() : null;
    }

    /** True for blank text or a form placeholder such as "[____________]". */
    static boolean isPlaceholder(String value) {
        return value == null || PLACEHOLDER.matcher(value.trim()).matches();
    }

    private static String find(Pattern pattern, String text, int group) {
        if (text == null) return null;
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group(group).trim() : null;
    }

    private static String valueOrNull(String value) {
        return isPlaceholder(value) ? null : value;
    }
}
