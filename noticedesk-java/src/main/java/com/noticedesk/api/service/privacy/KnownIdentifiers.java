package com.noticedesk.api.service.privacy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A second anonymisation pass with the identifiers the firm's own records hold for the client (legal / trade name,
 * PAN, GSTIN, address). {@link NoticeAnonymiser} finds names and addresses by their layout in the notice, which can
 * miss an unusual spelling or layout; this pass replaces every remaining occurrence of a known value (case and
 * whitespace insensitive, common company suffix spellings included) with a placeholder added to the same mapping, so
 * de-anonymisation restores it. It also gives the {@link PromptPrivacyGuard} the list of values that must never
 * appear in an outgoing prompt.
 */
public final class KnownIdentifiers {

    /** One identifier from the firm's records: its kind ({@link AnonymisationMap} kinds) and the real value. */
    public record Known(String kind, String value) {}

    private final List<Known> values = new ArrayList<>();

    public KnownIdentifiers add(String kind, String value) {
        if (value != null && value.strip().length() >= PromptPrivacyGuard.MIN_VALUE_CHARS) {
            values.add(new Known(kind, value.strip()));
        }
        return this;
    }

    public List<Known> values() {
        return List.copyOf(values);
    }

    /**
     * Anonymises {@code text} ({@link NoticeAnonymiser#anonymise}) and then replaces every remaining occurrence of a
     * known value. The residual self-check is run again on the final text.
     */
    public NoticeAnonymiser.Result anonymise(String text) {
        NoticeAnonymiser.Result first = NoticeAnonymiser.anonymise(text);
        String out = first.text();
        AnonymisationMap map = first.map();
        // longest first, so a name is replaced before a shorter value inside it
        List<Known> ordered = new ArrayList<>(values);
        ordered.sort((a, b) -> Integer.compare(b.value().length(), a.value().length()));
        for (Known k : ordered) {
            Pattern p = pattern(k.value());
            Matcher m = p.matcher(out);
            if (!m.find()) continue;
            String placeholder = placeholderFor(k, map);
            out = p.matcher(out).replaceAll(Matcher.quoteReplacement(placeholder));
        }
        out = foldLegalNameSuffix(out, map);
        return new NoticeAnonymiser.Result(out, map, NoticeAnonymiser.residualRisks(out));
    }

    /**
     * The layout pass reads "M/s Sahyadri Cement Depot Private Limited" as the name "Sahyadri Cement Depot" and leaves
     * "Private Limited" outside the placeholder, so the client's known legal name no longer matches and the draft
     * restored the name without its legal suffix ("M/s Sahyadri Cement Depot" in the prayer). For each known taxpayer
     * name with a company suffix whose stem is a taxpayer entry of the mapping: the suffix after that placeholder is
     * folded into it, and the placeholder now stands for the full legal name (in the notice's spelling when the notice
     * shows the suffix, else as the firm's records hold it).
     */
    private String foldLegalNameSuffix(String text, AnonymisationMap map) {
        String out = text;
        for (Known k : values) {
            if (!AnonymisationMap.KIND_TAXPAYER_NAME.equals(k.kind())) continue;
            String v = k.value().strip().replaceAll("\\s+", " ");
            String lower = v.toLowerCase(Locale.ROOT);
            for (Map.Entry<String, String> s : SUFFIXES.entrySet()) {
                if (!lower.endsWith(" " + s.getKey())) continue;
                String stem = normalise(v.substring(0, v.length() - s.getKey().length()));
                for (AnonymisationMap.Entry e : map.entries()) {
                    if (!AnonymisationMap.KIND_TAXPAYER_NAME.equals(e.kind()) || !normalise(e.value()).equals(stem)) continue;
                    Pattern p = Pattern.compile("(?i)(?<![A-Za-z0-9])" + Pattern.quote(e.placeholder()) + "[\\s,]+"
                            + s.getValue() + "(?![A-Za-z0-9])");
                    Matcher found = p.matcher(out);
                    // the notice's own spelling when it shows the suffix ("ZETA ALLOYS PRIVATE LIMITED"), else the records'
                    String full = found.find()
                            ? e.value() + " " + found.group().substring(e.placeholder().length()).replaceAll("^[\\s,]+", "")
                            : k.value();
                    out = p.matcher(out).replaceAll(Matcher.quoteReplacement(e.placeholder()));
                    map.replaceValue(e.placeholder(), full);
                }
                break;
            }
        }
        return out;
    }

    /** The placeholder already standing for this value in the mapping, else a new one of the value's kind. */
    private static String placeholderFor(Known k, AnonymisationMap map) {
        String norm = normalise(k.value());
        for (AnonymisationMap.Entry e : map.entries()) {
            if (normalise(e.value()).equals(norm)) return e.placeholder();
        }
        String base = switch (k.kind()) {
            case AnonymisationMap.KIND_TAXPAYER_NAME -> NoticeAnonymiser.TAXPAYER_PLACEHOLDER;
            case AnonymisationMap.KIND_ADDRESS -> NoticeAnonymiser.ADDRESS_PLACEHOLDER;
            case AnonymisationMap.KIND_PERSON_NAME -> NoticeAnonymiser.PERSON_PLACEHOLDER;
            default -> "CLIENT ID";
        };
        String placeholder = AnonymisationMap.KIND_TAXPAYER_NAME.equals(k.kind()) && !map.hasPlaceholder(base) ? base : null;
        for (int n = 1; placeholder == null; n++) {
            String candidate = base + " " + (AnonymisationMap.KIND_TAXPAYER_NAME.equals(k.kind()) ? n + 1 : n);
            if (!map.hasPlaceholder(candidate)) placeholder = candidate;
        }
        map.add(k.kind(), placeholder, k.value());
        return placeholder;
    }

    /** Company suffixes written several ways in notices. */
    private static final Map<String, String> SUFFIXES = new LinkedHashMap<>();
    static {
        SUFFIXES.put("private limited", "(?:private|pvt\\.?)\\s+(?:limited|ltd\\.?)");
        SUFFIXES.put("limited", "(?:limited|ltd\\.?)");
    }

    /** The value as a whole-token, case-insensitive pattern; any run of whitespace matches any whitespace. */
    static Pattern pattern(String value) {
        String v = value.strip().replaceAll("\\s+", " ");
        String lower = v.toLowerCase(Locale.ROOT);
        String suffixRegex = null;
        for (Map.Entry<String, String> s : SUFFIXES.entrySet()) {
            if (lower.endsWith(" " + s.getKey())) {
                v = v.substring(0, v.length() - s.getKey().length()).strip();
                suffixRegex = s.getValue();
                break;
            }
        }
        StringBuilder rx = new StringBuilder();
        for (String word : v.split(" ")) {
            if (!rx.isEmpty()) rx.append("[\\s,]+");
            rx.append(Pattern.quote(word));
        }
        if (suffixRegex != null) rx.append("\\s+").append(suffixRegex);
        return Pattern.compile("(?i)(?<![A-Za-z0-9])" + rx + "(?![A-Za-z0-9])");
    }

    static String normalise(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[\\s,.]+", " ").strip();
    }
}
