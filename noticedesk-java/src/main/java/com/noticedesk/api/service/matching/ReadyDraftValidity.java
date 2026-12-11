package com.noticedesk.api.service.matching;

import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.model.matching.ReplyTemplate;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether a ready draft (a reply template of a library card) may be used for an issue of this notice. Before phase A3
 * the template fill used the nearest template version with a warning when no version covered the period (a Rule 86B
 * ready draft valid from 01-01-2021 was once used for January to March 2020), and nothing tested the section or stage at
 * fill time. Validity has three parts, read ONLY from structured fields (no free text is parsed to invent a limit):
 * <ol>
 *   <li><b>period</b>: every day of the issue's tax period (whole months, start moved up to the GST start) must lie inside
 *       one template version's {@code effective_from} / {@code effective_to} AND inside the card's
 *       {@code period_from} / {@code period_to}; an open end is unlimited. A period that two versions cover only
 *       together is not valid ("spans versions"). A period that cannot be read as dates is not valid when a window is
 *       recorded (it cannot be checked);</li>
 *   <li><b>section</b> (only for a show cause notice): a card whose {@code stages} name {@code scn_73} and / or
 *       {@code scn_74} (and not {@code generic_scn}) is limited to those proceedings; a Section 74A notice takes either
 *       (as the shortlist's stage table already does);</li>
 *   <li><b>stage</b>: the card's {@code stages} must include one the notice's stage allows ({@link CardShortlister}'s
 *       stage table, the 73 / 74 distinction left to the section part); {@code other} allows every stage.</li>
 * </ol>
 * A part with no recorded data passes and is listed in {@link Verdict#notRecorded()} (one grouped warning per draft names
 * the entries). Nothing here blocks: a refused ready draft sends the issue to the no-ready-draft path.
 */
public final class ReadyDraftValidity {

    private ReadyDraftValidity() {}

    public static final String PART_PERIOD = "period";
    public static final String PART_SECTION = "section";
    public static final String PART_STAGE = "stage";

    /** Show cause notice keys of the stage table (the section part applies to them). */
    static final Set<String> SCN_KEYS = Set.of("scn_73", "scn_74", "scn_74a", "scn");

    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("d-M-uuuu");

    /** One part that failed, in plain English with the dates / sections. */
    public record Failure(String part, String reason) {}

    /**
     * The outcome: {@code template} is the version to use (null when not valid, or when the card has no template),
     * {@code failures} why not (empty when valid), {@code notRecorded} the parts with no validity data (period /
     * section / stage) of a valid ready draft.
     */
    public record Verdict(ReplyTemplate template, List<Failure> failures, List<String> notRecorded) {
        public Verdict {
            failures = failures != null ? List.copyOf(failures) : List.of();
            notRecorded = notRecorded != null ? List.copyOf(notRecorded) : List.of();
        }

        public boolean valid() {
            return failures.isEmpty() && template != null;
        }

        /** "period: ...; stage: ..." for the issue flag, the partner note and the finding. */
        public String reason() {
            List<String> parts = new ArrayList<>();
            for (Failure f : failures) parts.add(f.part() + ": " + f.reason());
            return String.join("; ", parts);
        }
    }

    /** What the notice says about itself, for the section and stage parts. */
    public record NoticeContext(String section, List<String> noticeKeys) {
        public NoticeContext {
            noticeKeys = noticeKeys != null ? List.copyOf(noticeKeys) : List.of();
        }

        /**
         * The notice's stage keys as the shortlist reads them ({@link CardShortlister#noticeKeys}, the letter patterns
         * when nothing else places it) from the header's resolved stage, the response stage and the text.
         */
        public static NoticeContext of(String section, String headerStage, StageResolver.ResponseStage responseStage, String text) {
            String t = text != null ? text : "";
            List<String> keys = CardShortlister.noticeKeys(headerStage, responseStage, t);
            if (CardShortlister.allowedStages(keys) == null) {
                String letter = CardShortlister.letterKey(t);
                if (letter != null) keys = List.of(letter);
            }
            return new NoticeContext(section, keys);
        }
    }

    /**
     * The verdict for one card.
     *
     * @param card     the library card (null when unknown: section and stage are then not recorded)
     * @param versions the card's template versions (any order)
     * @param period   the issue's tax period as the notice states it
     */
    public static Verdict check(IssueCard card, List<ReplyTemplate> versions, String period, NoticeContext notice) {
        List<ReplyTemplate> all = new ArrayList<>(versions != null ? versions : List.of());
        all.sort(Comparator.comparingInt(ReplyTemplate::version).reversed());
        if (all.isEmpty()) return new Verdict(null, List.of(), List.of());
        List<Failure> failures = new ArrayList<>();
        List<String> notRecorded = new ArrayList<>();

        ReplyTemplate chosen = periodPart(card, all, period, failures, notRecorded);
        stagePart(card, notice, failures, notRecorded);
        sectionPart(card, notice, failures, notRecorded);
        return new Verdict(failures.isEmpty() ? chosen : null, failures, failures.isEmpty() ? notRecorded : List.of());
    }

    // ------------------------------------------------------------------ period

    private static ReplyTemplate periodPart(IssueCard card, List<ReplyTemplate> all, String period, List<Failure> failures,
                                            List<String> notRecorded) {
        LocalDate cardFrom = card != null ? date(card.periodFrom()) : null;
        LocalDate cardTo = card != null ? date(card.periodTo()) : null;
        boolean cardWindow = cardFrom != null || cardTo != null;
        boolean anyTemplateWindow = all.stream().anyMatch(t -> t.effectiveFrom() != null || t.effectiveTo() != null);

        Optional<PeriodNormalizer.Period> parsed = PeriodNormalizer.parse(period);
        if (parsed.isEmpty()) {
            if (cardWindow || anyTemplateWindow) {
                failures.add(new Failure(PART_PERIOD, "the issue period \"" + nn(period) + "\" could not be read as dates, so it"
                        + " cannot be checked against the ready draft's validity (" + windows(all) + ")"));
                return null;
            }
            notRecorded.add(PART_PERIOD);
            return all.get(0);
        }
        PeriodNormalizer.Period p = wholeMonths(TemplateFillService.clampToGst(parsed.get()));
        String shown = fmt(p.start()) + " to " + fmt(p.end());

        if (cardWindow && !inside(cardFrom, cardTo, p)) {
            failures.add(new Failure(PART_PERIOD, "the library entry applies " + window(cardFrom, cardTo) + "; the notice period "
                    + shown + " is not wholly inside it"));
        }
        ReplyTemplate chosen = null;
        for (ReplyTemplate t : all) {
            if (inside(t.effectiveFrom(), t.effectiveTo(), p)) {
                chosen = t;   // highest version first
                break;
            }
        }
        if (chosen == null) {
            if (coveredTogether(all, p)) {
                failures.add(new Failure(PART_PERIOD, "the notice period " + shown + " spans more than one version of the ready draft ("
                        + windows(all) + "); no single version covers the whole period"));
            } else {
                failures.add(new Failure(PART_PERIOD, "the ready draft is valid " + windows(all) + "; the notice period " + shown
                        + " is not wholly inside it"));
            }
            return null;
        }
        if (!cardWindow && chosen.effectiveFrom() == null && chosen.effectiveTo() == null) notRecorded.add(PART_PERIOD);
        return chosen;
    }

    /** The period widened to whole months: every month of it must be covered. */
    static PeriodNormalizer.Period wholeMonths(PeriodNormalizer.Period p) {
        return new PeriodNormalizer.Period(p.start().withDayOfMonth(1), p.end().withDayOfMonth(p.end().lengthOfMonth()));
    }

    /** True when every day of {@code p} is inside [from, to] (null = open), the start compared after the GST clamp. */
    static boolean inside(LocalDate from, LocalDate to, PeriodNormalizer.Period p) {
        LocalDate start = p.start().isBefore(TemplateFillService.GST_START) ? TemplateFillService.GST_START : p.start();
        return (from == null || !start.isBefore(from)) && (to == null || !p.end().isAfter(to));
    }

    /** True when the versions' windows, joined, cover the whole period (with no day missing). */
    static boolean coveredTogether(List<ReplyTemplate> all, PeriodNormalizer.Period p) {
        LocalDate day = p.start().isBefore(TemplateFillService.GST_START) ? TemplateFillService.GST_START : p.start();
        boolean moved = true;
        while (moved && !day.isAfter(p.end())) {
            moved = false;
            for (ReplyTemplate t : all) {
                boolean covers = (t.effectiveFrom() == null || !day.isBefore(t.effectiveFrom()))
                        && (t.effectiveTo() == null || !day.isAfter(t.effectiveTo()));
                if (!covers) continue;
                if (t.effectiveTo() == null) return true;
                day = t.effectiveTo().plusDays(1);
                moved = true;
                break;
            }
        }
        return day.isAfter(p.end());
    }

    // ------------------------------------------------------------------ stage and section

    /** The card's stages, trimmed, lower case; empty when none are recorded. */
    static List<String> stages(IssueCard card) {
        List<String> out = new ArrayList<>();
        if (card == null || card.stages() == null) return out;
        for (String s : card.stages()) {
            if (s != null && !s.isBlank()) out.add(s.trim().toLowerCase(Locale.ROOT));
        }
        return out;
    }

    private static void stagePart(IssueCard card, NoticeContext notice, List<Failure> failures, List<String> notRecorded) {
        List<String> cardStages = stages(card);
        if (cardStages.isEmpty()) {
            notRecorded.add(PART_STAGE);
            return;
        }
        if (cardStages.contains(CardShortlister.STAGE_OTHER)) return;
        List<String> stageKeys = new ArrayList<>();
        for (String k : notice != null ? notice.noticeKeys() : List.<String>of()) stageKeys.add(SCN_KEYS.contains(k) ? "scn" : k);
        Set<String> allowed = CardShortlister.allowedStages(stageKeys);
        if (allowed == null) return;   // the notice's stage could not be placed: nothing to test against
        for (String s : cardStages) if (allowed.contains(s)) return;
        failures.add(new Failure(PART_STAGE, "the library entry is for " + stageLabels(cardStages) + "; this notice is "
                + noticeLabel(notice.noticeKeys())));
    }

    private static final Pattern SECTION_NO = Pattern.compile("(?i)\\b(?:sections?|sec\\.?|u/s\\.?|s\\.)\\s*(\\d{1,3}[A-Z]?)\\b");

    private static void sectionPart(IssueCard card, NoticeContext notice, List<Failure> failures, List<String> notRecorded) {
        boolean scnNotice = notice != null && notice.noticeKeys().stream().anyMatch(SCN_KEYS::contains);
        if (!scnNotice) return;
        List<String> cardStages = stages(card);
        if (cardStages.isEmpty()) {
            notRecorded.add(PART_SECTION);
            return;
        }
        if (cardStages.contains(CardShortlister.STAGE_OTHER) || cardStages.contains("generic_scn")) return;
        Set<String> limited = new TreeSet<>();
        if (cardStages.contains("scn_73")) limited.add("73");
        if (cardStages.contains("scn_74")) limited.add("74");
        if (limited.isEmpty()) return;   // no show cause stage at all: the stage part has already refused it
        String no = noticeSectionNumber(notice.section());
        if (no == null || "74A".equalsIgnoreCase(no) || limited.contains(no)) return;
        failures.add(new Failure(PART_SECTION, "the library entry is for Section " + String.join(" / ", limited)
                + " proceedings; this notice is under Section " + no));
    }

    /** "73", "74", "74A" or another section number of the notice's provision; null when none is stated. */
    static String noticeSectionNumber(String section) {
        if (section == null || section.isBlank()) return null;
        Matcher m = SECTION_NO.matcher(section);
        if (m.find()) return m.group(1).toUpperCase(Locale.ROOT);
        Matcher bare = Pattern.compile("^\\s*(\\d{1,3}[A-Za-z]?)\\b").matcher(section);
        return bare.find() ? bare.group(1).toUpperCase(Locale.ROOT) : null;
    }

    private static final Map<String, String> STAGE_LABELS = Map.ofEntries(
            Map.entry("scn_73", "Section 73 show cause notices"), Map.entry("scn_74", "Section 74 show cause notices"),
            Map.entry("generic_scn", "show cause notices"), Map.entry("drc_01a", "DRC-01A intimations"),
            Map.entry("asmt_10", "ASMT-10 scrutiny notices"), Map.entry("order_appeal", "appeals against orders"),
            Map.entry("refund", "refund notices"), Map.entry("registration", "registration notices"),
            Map.entry("recovery", "recovery proceedings"), Map.entry("inspection", "inspection / detention proceedings"),
            Map.entry("audit", "audit proceedings"), Map.entry("rfd_08", "RFD-08 refund notices"));

    private static final Map<String, String> NOTICE_LABELS = Map.ofEntries(
            Map.entry("scn_73", "a show cause notice under Section 73"), Map.entry("scn_74", "a show cause notice under Section 74"),
            Map.entry("scn_74a", "a show cause notice under Section 74A"), Map.entry("scn", "a show cause notice"),
            Map.entry("generic_scn", "a show cause notice"), Map.entry("drc_01a", "a DRC-01A intimation"),
            Map.entry("asmt_10", "an ASMT-10 scrutiny notice"), Map.entry("appeal", "an order (the reply is an appeal)"),
            Map.entry("order", "an order (the reply is an appeal)"), Map.entry("drc_07", "a DRC-07 order (the reply is an appeal)"));

    static String stageLabels(List<String> stages) {
        List<String> out = new ArrayList<>();
        for (String s : stages) out.add(STAGE_LABELS.getOrDefault(s, s));
        return String.join(", ", out);
    }

    static String noticeLabel(List<String> keys) {
        for (String k : keys) if (NOTICE_LABELS.containsKey(k)) return NOTICE_LABELS.get(k);
        return keys.isEmpty() ? "of an unknown stage" : "a " + String.join(" / ", keys) + " document";
    }

    // ------------------------------------------------------------------ helpers

    /** An ISO (2021-01-01) or day-first (01-01-2021, 01/01/2021, 01.01.2021) date; null when blank or not a date. */
    static LocalDate date(String s) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim();
        try {
            return LocalDate.parse(t);
        } catch (DateTimeParseException ignored) {
            // day-first below
        }
        try {
            return LocalDate.parse(t.replace('/', '-').replace('.', '-'), DMY);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String windows(List<ReplyTemplate> all) {
        List<ReplyTemplate> asc = new ArrayList<>(all);
        asc.sort(Comparator.comparingInt(ReplyTemplate::version));
        List<String> out = new ArrayList<>();
        for (ReplyTemplate t : asc) out.add((asc.size() > 1 ? "version " + t.version() + " " : "") + window(t.effectiveFrom(), t.effectiveTo()));
        return String.join(", ", out);
    }

    static String window(LocalDate from, LocalDate to) {
        if (from == null && to == null) return "with no dates recorded";
        if (to == null) return "from " + fmt(from);
        if (from == null) return "up to " + fmt(to);
        return "from " + fmt(from) + " to " + fmt(to);
    }

    static String fmt(LocalDate d) {
        return d.format(DateTimeFormatter.ofPattern("dd-MM-yyyy"));
    }

    private static String nn(String s) {
        return s != null ? s : "";
    }
}
