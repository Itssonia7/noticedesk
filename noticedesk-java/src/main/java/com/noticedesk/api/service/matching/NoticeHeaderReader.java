package com.noticedesk.api.service.matching;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The header facts of a notice read by code from its full text, with the stored upload parse (the {@code notices} row
 * written by the quick upload parse) as a fallback for a fact the text does not give. The ONE reading used by the
 * website's draft run and the laptop test runner: {@code V7DraftingPipelineService.runPipeline} calls {@link #resolve}
 * for both, and the runner's bench header reader delegates here.
 *
 * <p>Facts: the charging section (the provision the notice is issued under), the stage / proceeding
 * ({@link StageDetector} on that section and the document type), notice number, issue date, tax period, financial
 * year, authority and reply due date. Where the text and the stored parse disagree on the section or the stage, the
 * text wins and the disagreement is returned as plain-English lines for a warning finding.
 *
 * <p>A section read from a strong heading ("Show cause notice under Section 74", "Section under which the notice is
 * issued: 74(1)") is {@link Section#strong}; one found only as a first "under Section N" anywhere in the text is weak
 * (the matcher's reading of the main issue's provision may then still override it, as before).
 */
public final class NoticeHeaderReader {

    private NoticeHeaderReader() {}

    public static final String SOURCE_TEXT = "notice_text";
    public static final String SOURCE_STORED = "upload_parse";

    /** Warn flag (and check FLAG_HEADER_READING_DISAGREES) when the stored parse and the notice text disagree. */
    public static final String FLAG_DISAGREES = "warn:header_reading_disagrees";

    /** The section the text gives, and whether it came from a heading that names the notice's own provision. */
    public record Section(String value, boolean strong) {}

    /** What the text says; any field may be null. */
    public record Reading(Section section, String noticeNumber, String issueDate, String taxPeriod, String financialYear,
                          String authority, String replyDueDate, String formName) {}

    /** What the stored upload parse says (the {@code notices} row); any field may be null. */
    public record Stored(String documentType, String section, String noticeNumber, String issueDate, String financialYear,
                         String taxPeriod, String authority, String replyDueDate) {
        public static final Stored NONE = new Stored(null, null, null, null, null, null, null, null);
    }

    /** A resolved fact and where it came from ({@link #SOURCE_TEXT} / {@link #SOURCE_STORED}); null value = neither. */
    public record Fact(String value, String source) {
        static Fact of(String text, String stored) {
            if (text != null && !text.isBlank()) return new Fact(text.trim(), SOURCE_TEXT);
            if (stored != null && !stored.isBlank()) return new Fact(stored.trim(), SOURCE_STORED);
            return new Fact(null, null);
        }

        public boolean fromText() {
            return SOURCE_TEXT.equals(source);
        }
    }

    /**
     * The header the draft uses. {@code sectionStrong} is true when the section came from a heading of the notice text;
     * {@code stage} is the {@link StageDetector} key; {@code disagreements} plain-English lines (empty when none).
     */
    public record Resolved(Fact section, boolean sectionStrong, String documentType, String stage, Fact noticeNumber,
                           Fact issueDate, Fact taxPeriod, Fact financialYear, Fact authority, Fact replyDueDate,
                           List<String> disagreements, Map<String, Object> details) {}

    // ------------------------------------------------------------------ patterns

    /** "Section under which the notice is issued: Section 74(1)" (the DRC-01 summary field). */
    private static final Pattern SECTION_FIELD = Pattern.compile(
            "(?i)\\bsection\\s+under\\s+which\\s+(?:the\\s+)?(?:show\\s+cause\\s+)?(?:notice|SCN|order)\\s+(?:is\\s+|has\\s+been\\s+)?issued\\s*[:\\-]?\\s*(?:Section\\s+)?(\\d+[A-Z]?)\\b");
    /** "Show cause notice under Section 74", "Notice issued under Section 73(1)", "Order under Section 129". */
    private static final Pattern SECTION_HEADING = Pattern.compile(
            "(?i)\\b(?:show\\s+cause\\s+notice|notice|order|intimation|letter)\\s+(?:issued\\s+)?under\\s+Section\\s+(\\d+[A-Z]?)\\b");
    private static final Pattern SECTION_ANY = Pattern.compile("(?i)\\bunder\\s+Section\\s+(\\d+[A-Z]?)\\b");

    /**
     * "Reference No.: X", "Ref. No. X", "SCN No: X", "Notice No. X", "O.C. No. X", "C.No. X": the value runs to two spaces,
     * a "Date(d)" label or the end of the line ("C.No. IV/16/118/2024-25 Adjn." keeps its suffix).
     */
    private static final Pattern REFERENCE = Pattern.compile(
            "(?im)\\b(?:Reference|Ref\\.?|SCN|Notice|O\\.?\\s?C\\.?|C\\.)\\s*No\\.?\\s*[:.\\-]?[ \\t]*"
                    + "([A-Z0-9][^\\n]*?|\\[[^\\]\\n]*\\])(?=[ \\t]{2,}|[ \\t]+Dated?\\b|[ \\t]*[,;]|[ \\t]*$)");
    /** "Date:" or "Dated:" at a line start or after a run of spaces (so "Due Date:" is not taken). */
    private static final Pattern DATE = Pattern.compile(
            "(?i)(?:^|\\n|\\s{2,}|\\t)\\s*(?:Dated?|Date\\s+of\\s+issue)\\s*:\\s*(\\d{1,2})[-./](\\d{1,2})[-./](\\d{4})");
    private static final Pattern TAX_PERIOD = Pattern.compile("(?im)^\\s*(?:Tax\\s+)?Period\\s*(?:\\(s\\))?\\s*:\\s*([^\\n]+?)\\s*$");
    private static final Pattern FY_LABEL = Pattern.compile("(?i)Financial\\s+Year\\s*:\\s*(\\d{4}\\s*-\\s*\\d{2,4})");
    private static final Pattern FY_SHORT = Pattern.compile("(?i)\\bF\\.?\\s?Y\\.?\\s*(\\d{4}\\s*-\\s*\\d{2,4})");
    /** An office heading or signature line naming the officer and State / Central tax. */
    private static final Pattern AUTHORITY = Pattern.compile(
            "(?im)^\\s*(?:OFFICE\\s+OF\\s+THE\\s+)?((?:(?:Additional|Joint|Deputy|Assistant|Principal|Chief)\\s+)?(?:Commissioner|Superintendent)"
                    + "\\s+of\\s+(?:State|Central)\\s+Tax\\b[^\\n]{0,80})$");
    private static final Pattern DUE_DAYS = Pattern.compile(
            "(?i)\\b(?:reply|response|submit)[^.\\n]{0,80}?\\bwithin\\s+(\\d{1,3})\\s+days\\s+(?:from|of)\\s+(?:the\\s+)?(?:date\\s+of\\s+)?(service|receipt|issue)");
    private static final Pattern DUE_DATE = Pattern.compile(
            "(?i)\\b(?:(?:last\\s+)?date\\s+(?:for|of)\\s+(?:submission\\s+of\\s+)?reply|reply[^.\\n]{0,60}?on\\s+or\\s+before)\\s*[:\\-]?\\s*(\\d{1,2})[-./](\\d{1,2})[-./](\\d{4})");
    private static final Pattern FORM = Pattern.compile("(?i)\\bFORM\\s+GST\\s+([A-Z]{2,5})[\\s_\\-]*(\\d{1,2}[A-Z]?)\\b");
    /** Only brackets, underscores, dashes, dots or spaces: a form placeholder, not a value. */
    private static final Pattern PLACEHOLDER = Pattern.compile("^[\\[\\]_\\-.\\s]*$");

    /** Characters of the head searched for the form name. */
    static final int HEAD_CHARS = 1500;

    // ------------------------------------------------------------------ reading

    public static Reading read(String text) {
        if (text == null || text.isBlank()) return new Reading(null, null, null, null, null, null, null, null);
        String period = taxPeriod(text);
        String fy = financialYear(text);
        if (fy == null && period != null) fy = NoticeHeaderFacts.financialYearLabel(period);
        return new Reading(section(text), noticeNumber(text), issueDate(text), period, fy, authority(text), replyDueDate(text),
                formName(text));
    }

    /** The earliest strong heading section, else the first "under Section N" (weak); null when none. */
    public static Section section(String text) {
        if (text == null) return null;
        int best = Integer.MAX_VALUE;
        String number = null;
        for (Pattern p : List.of(SECTION_FIELD, SECTION_HEADING)) {
            Matcher m = p.matcher(text);
            if (m.find() && m.start() < best) {
                best = m.start();
                number = m.group(1);
            }
        }
        if (number != null) return new Section("Section " + number.toUpperCase(Locale.ROOT), true);
        Matcher any = SECTION_ANY.matcher(text);
        return any.find() ? new Section("Section " + any.group(1).toUpperCase(Locale.ROOT), false) : null;
    }

    /** "Reference No.: SCN/74/..." and the like; a form placeholder gives null. */
    public static String noticeNumber(String text) {
        Matcher m = REFERENCE.matcher(text != null ? text : "");
        while (m.find()) {
            String v = m.group(1).trim();
            if (isPlaceholder(v) || v.startsWith("[")) return null;
            if (v.matches(".*\\d.*") && v.length() <= 60) return v.replaceAll("(?<!Adjn)[.]$", "");
        }
        return null;
    }

    /** "Date:" / "Dated:" / "Date of issue:" followed by d-m-yyyy, normalised to dd-mm-yyyy. */
    public static String issueDate(String text) {
        if (text == null) return null;
        Matcher m = DATE.matcher(text);
        if (!m.find()) return null;
        return dmy(m.group(1), m.group(2), m.group(3));
    }

    public static String taxPeriod(String text) {
        Matcher m = TAX_PERIOD.matcher(text != null ? text : "");
        if (!m.find()) return null;
        String v = m.group(1).trim();
        return isPlaceholder(v) ? null : v;
    }

    /** "Financial Year: 2022-23", else the first "FY 2019-20" / "F.Y. 2019-2020"; normalised to "2019-20". */
    public static String financialYear(String text) {
        if (text == null) return null;
        Matcher m = FY_LABEL.matcher(text);
        String raw = m.find() ? m.group(1) : null;
        if (raw == null) {
            Matcher s = FY_SHORT.matcher(text);
            raw = s.find() ? s.group(1) : null;
        }
        if (raw == null) return null;
        String compact = raw.replaceAll("\\s+", "");
        int dash = compact.indexOf('-');
        String start = compact.substring(0, dash);
        String end = compact.substring(dash + 1);
        if (end.length() == 4) end = end.substring(2);
        return start + "-" + end;
    }

    /** The officer named in an office heading or signature line ("Deputy Commissioner of State Tax, Ward-3"). */
    public static String authority(String text) {
        Matcher m = AUTHORITY.matcher(text != null ? text : "");
        if (!m.find()) return null;
        String v = m.group(1).trim().replaceAll("[,.;]+$", "");
        // headings are often in capitals: "DEPUTY COMMISSIONER OF STATE TAX" -> "Deputy Commissioner of State Tax"
        return v.equals(v.toUpperCase(Locale.ROOT)) ? titleCase(v) : v;
    }

    /** "30 days from the date of service" or a date "dd-mm-yyyy"; null when the text states neither. */
    public static String replyDueDate(String text) {
        if (text == null) return null;
        Matcher d = DUE_DATE.matcher(text);
        if (d.find()) return dmy(d.group(1), d.group(2), d.group(3));
        Matcher m = DUE_DAYS.matcher(text);
        if (m.find()) return m.group(1) + " days from the date of " + m.group(2).toLowerCase(Locale.ROOT);
        return null;
    }

    /** "DRC-01" from "FORM GST DRC-01" in the head; null when none. */
    public static String formName(String text) {
        if (text == null) return null;
        Matcher m = FORM.matcher(text.substring(0, Math.min(HEAD_CHARS, text.length())));
        if (!m.find()) return null;
        String no = m.group(2).toUpperCase(Locale.ROOT);
        if (no.matches("\\d[A-Z]?")) no = "0" + no;
        return m.group(1).toUpperCase(Locale.ROOT) + "-" + no;
    }

    // ------------------------------------------------------------------ resolving

    /** The text reading over the stored parse, with the disagreements on section and stage. */
    public static Resolved resolve(String text, Stored stored) {
        Stored s = stored != null ? stored : Stored.NONE;
        Reading r = read(text);
        Section textSection = r.section();
        Fact section = Fact.of(textSection != null ? textSection.value() : null, s.section());
        boolean strong = textSection != null && textSection.strong();
        String documentType = s.documentType() != null && !s.documentType().isBlank() ? s.documentType().trim() : r.formName();
        String stage = StageDetector.detect(section.value(), documentType);

        List<String> disagreements = new ArrayList<>();
        Map<String, Object> details = new LinkedHashMap<>();
        if (textSection != null && s.section() != null && !s.section().isBlank() && !sameProvision(textSection.value(), s.section())) {
            disagreements.add("The upload reading gave the notice's section as " + s.section().trim() + "; the notice text says "
                    + textSection.value() + ". The draft follows the notice text.");
            details.put("upload_section", s.section().trim());
            details.put("text_section", textSection.value());
        }
        if (s.documentType() != null && !s.documentType().isBlank()) {
            String storedStage = StageDetector.detect(s.section(), s.documentType());
            if (!storedStage.equalsIgnoreCase(stage) && section.fromText()) {
                disagreements.add("The upload reading classified this document as " + s.documentType().trim()
                        + (s.section() != null && !s.section().isBlank() ? " under " + s.section().trim() : " with no section")
                        + "; the notice text shows " + kindPhrase(text, documentType) + " under " + section.value()
                        + ", so the reply is drafted for the " + section.value() + " proceeding (stage " + stage
                        + ") and not as '" + storedStage + "'.");
                details.put("upload_document_type", s.documentType().trim());
                details.put("upload_stage", storedStage);
                details.put("text_stage", stage);
            }
        }
        if (!disagreements.isEmpty()) {
            details.put("flag", FLAG_DISAGREES);
            details.put("disagreements", disagreements);
        }
        return new Resolved(section, strong, documentType, stage, Fact.of(r.noticeNumber(), s.noticeNumber()),
                Fact.of(r.issueDate(), s.issueDate()), Fact.of(r.taxPeriod(), s.taxPeriod()),
                Fact.of(r.financialYear(), s.financialYear()), Fact.of(r.authority(), s.authority()),
                Fact.of(r.replyDueDate(), s.replyDueDate()), disagreements, details);
    }

    private static String kindPhrase(String text, String documentType) {
        StageResolver.DocumentKind kind = StageResolver.documentKind(documentType, text);
        if (kind == null || kind == StageResolver.DocumentKind.SCN) return "a show cause notice";
        String label = kind.label().toLowerCase(Locale.ROOT);
        return (label.matches("^[aeiou].*") ? "an " : "a ") + label;
    }

    static boolean sameProvision(String a, String b) {
        return Objects.equals(provisionNumber(a), provisionNumber(b));
    }

    private static String provisionNumber(String s) {
        if (s == null) return null;
        Matcher m = Pattern.compile("(?i)(\\d+[A-Z]?)").matcher(s);
        return m.find() ? m.group(1).toUpperCase(Locale.ROOT) : null;
    }

    /** True for blank text or a form placeholder such as "[____________]". */
    public static boolean isPlaceholder(String value) {
        return value == null || PLACEHOLDER.matcher(value.trim()).matches();
    }

    private static String dmy(String d, String m, String y) {
        return (d.length() == 1 ? "0" + d : d) + "-" + (m.length() == 1 ? "0" + m : m) + "-" + y;
    }

    private static String titleCase(String v) {
        StringBuilder out = new StringBuilder();
        for (String w : v.toLowerCase(Locale.ROOT).split(" ")) {
            if (!out.isEmpty()) out.append(' ');
            if (w.equals("of") || w.equals("the")) {
                out.append(w);
            } else if (!w.isEmpty()) {
                out.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
            }
        }
        // ward / circle codes keep their capitals after a hyphen ("Ward-3")
        return out.toString();
    }
}
