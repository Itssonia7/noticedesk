package com.noticedesk.api.service.citations;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sorts a legal reference into a {@link ReferenceClass} by its text alone (pure code, no model call). One classifier for
 * template citations and AI citations alike; only {@link ReferenceClass#CASE_LAW} is ever searched as a judgment.
 *
 * <p>Order of the rules (the first that applies wins):
 * <ol>
 *   <li>a "[VERIFY]" marker is stripped and kept as a flag; Hindi head words (धारा, नियम, अधिसूचना, परिपत्र, अनुसूची) are
 *       read as Section, Rule, Notification, Circular, Schedule;</li>
 *   <li>a catalogue id ("CIT-001") is {@code other};</li>
 *   <li>the HEAD of the reference (its first words, after "see" / "vide" / "CBIC" / "Board's" ...): an instruction or
 *       order, a circular, a notification, a statute word (Section, Sec., S., u/s, Rule, r., Schedule, Entry, Article,
 *       proviso, Explanation, clause, an Act or Rules named first), an FAQ / press release;</li>
 *   <li>advance-ruling words anywhere (AAR, AAAR, "Advance Ruling", TSAAR ...), unless it is a party-v-party court case
 *       (a writ against an AAAR order is case law);</li>
 *   <li>case-law signs anywhere: "v." / "vs" / "versus", "In re", a law report (SCC, SCC OnLine, AIR, GSTL, TMI,
 *       taxmann.com, ELT, STR, LiveLaw, MANU/...), a writ / appeal / SLP number, a court or tribunal name;</li>
 *   <li>shapes anywhere: FAQ / press words, a notification number ("14/2022-Central Tax"), a circular number
 *       ("122/41/2019-GST"), a section or rule of an Act;</li>
 *   <li>otherwise {@code other}.</li>
 * </ol>
 * A compound reference of a non-case head ("Rule 89(1A) ..., inserted by Notification No. ...", two notifications joined
 * by "and", "Section 16(2)(c) r/w Rule 36(4)") is split into its parts; the whole takes the class of its head, so nothing
 * in it is searched as a case. A case-law head is never split.
 */
public final class ReferenceClassifier {

    private ReferenceClassifier() {}

    /**
     * A classified reference.
     *
     * @param raw          the reference as written
     * @param text         the reference without the "[VERIFY]" marker, spaces collapsed
     * @param refClass     its class (the head's class for a compound reference)
     * @param verifyMarker true when the reference carried a "[VERIFY]" marker
     * @param parts        the parts of a compound reference (each classified); a single reference has itself only
     */
    public record Reference(String raw, String text, ReferenceClass refClass, boolean verifyMarker, List<Reference> parts) {
        public boolean caseLaw() {
            return refClass == ReferenceClass.CASE_LAW;
        }

        /** The normalised key of this reference ({@link ReferenceClassifier#normalisedKey}). */
        public String key() {
            return normalisedKey(this);
        }
    }

    // ------------------------------------------------------------------ markers and head words

    /** "[VERIFY]", "[[VERIFY]]", "(VERIFY)", "[verify: ...]". */
    static final Pattern VERIFY_MARKER = Pattern.compile("(?i)\\s*(?:\\[{1,2}\\s*verify\\b[^\\]]*\\]{1,2}|\\(\\s*verify\\s*\\))");
    private static final Pattern CATALOGUE_ID = Pattern.compile("^[A-Z]{2,8}-[A-Z0-9-]*\\d[A-Z0-9-]*$");
    /** Words before the head that carry no class: "see", "vide", "as per", "CBIC", "the Board's", "GST Council" ... */
    private static final Pattern LEAD_IN = Pattern.compile(
            "(?i)^(?:(?:see\\s+also|see|cf\\.?|refer(?:ence)?(?:\\s+to)?|vide|as\\s+per|in\\s+terms\\s+of|under|relying\\s+on|"
            + "the|cbic(?:'s)?|cbec(?:'s)?|board(?:'s)?|central\\s+board(?:\\s+of\\s+indirect\\s+taxes(?:\\s+and\\s+customs)?)?(?:'s)?|"
            + "gst\\s+council(?:'s)?|ministry\\s+of\\s+finance(?:'s)?|mof|govt\\.?|government(?:'s)?|dept\\.?|department(?:'s)?|"
            + "departmental|state|central|union|gstn(?:'s)?)\\s*[:,]?\\s+)+");

    private static final Pattern HEAD_INSTRUCTION = Pattern.compile(
            "(?i)^(?:instructions?\\b|instr\\.|inst\\.\\s*no|removal\\s+of\\s+difficult(?:y|ies)\\s+order|rod\\s+order|"
            + "order\\s+no\\.?\\s*\\d+\\s*/\\s*\\d{4}\\s*[-–]?\\s*(?:central|state|integrated|union|gst)|office\\s+memorandum|o\\.\\s*m\\.\\s*no|"
            + "guidelines?\\b|standard\\s+operating\\s+procedure|sop\\b|policy\\s+wing)");
    private static final Pattern HEAD_CIRCULAR = Pattern.compile(
            "(?i)^(?:master\\s+|trade\\s+)?(?:circulars?\\b|circ\\.|cir\\.|trade\\s+notice\\b)");
    private static final Pattern HEAD_NOTIFICATION = Pattern.compile(
            "(?i)^(?:notifications?\\b|notfn\\.?|notf\\.?|ntfn\\.?|noti\\.|n/n\\b|nn\\.?\\s*(?:no\\.?)?\\s*\\d|n\\.\\s*n\\.)");
    private static final Pattern HEAD_STATUTE = Pattern.compile(
            "(?i)^(?:(?:first|second|third|fourth|fifth|1st|2nd|3rd|4th|5th)\\s+)?"
            + "(?:sections?\\s*\\(?\\d|secs?\\.\\s*\\(?\\d|sec\\s*\\d|ss?\\.\\s*\\d|u\\s*/\\s*s\\.?\\s*\\(?\\d|under\\s+section\\s*\\d|"
            + "rules?\\s*\\(?\\d|r\\.\\s*\\d|rr\\.\\s*\\d|schedules?\\s+(?:[ivx]+\\b|\\d)|sch\\.\\s*(?:[ivx]+|\\d)|entry\\b|entries\\b|"
            + "articles?\\s*\\d|art\\.\\s*\\d|chapter\\s+[ivx\\d]|para(?:graph)?\\s*\\d|provisos?\\b|explanation\\b|clause\\b|"
            + "sub-?clause\\b|sub-?sections?\\b|sub-?rules?\\b|item\\b|serial\\s+no|sl\\.\\s*no|s\\.\\s*no\\.|form\\s+gst\\b|"
            + "constitution\\b|(?:cgst|sgst|igst|utgst|gst|kgst|tngst|mgst|central\\s+excise|customs|finance)\\s+(?:act|rules)\\b)");
    private static final Pattern HEAD_FAQ = Pattern.compile(
            "(?i)^(?:faqs?\\b|frequently\\s+asked|press\\s+release|press\\s+note|pib\\b|flyers?\\b|media\\s+release|tweet)");

    private static final Pattern PART_OF = Pattern.compile(
            "(?i)^(?:para(?:graph)?s?|clause|entry|entries|item|serial\\s+no\\.?|sl\\.?\\s*no\\.?|s\\.\\s*no\\.?|annexure|table)\\s*"
            + "[\\w().\\-]*\\s+(?:of|in|under|to)\\s+(?:the\\s+)?(.+)$");

    // ------------------------------------------------------------------ advance rulings and case law

    private static final Pattern ADVANCE_RULING = Pattern.compile(
            "(?i)(?:\\baaar\\b|\\baar\\b|a\\.a\\.r\\.|advance\\s+ruling|authority\\s+for\\s+advance|\\btsaar\\b|\\bkar\\s*adrg\\b|"
            + "\\bgst-ara\\b|\\bara-|/aar/|\\bwbaar\\b|\\bgujaar\\b|\\b[a-z]{2,4}/aaar\\b|\\b[a-z]{2,4}/aar\\b|\\bappellate\\s+authority\\s+for\\b)");
    static final Pattern VERSUS = Pattern.compile("(?i)\\s(?:v\\.?|vs\\.?|v/s\\.?|versus)\\s");
    private static final Pattern IN_RE = Pattern.compile("(?i)(?:\\bin\\s+re\\b|^re\\s*:|,\\s*re\\b)");
    private static final Pattern REPORTER = Pattern.compile(
            "(?i)(?:\\bscc\\b|scc\\s*online|\\bair\\s*(?:19|20)\\d{2}|(?:19|20)\\d{2}\\s*air\\b|\\bgstl\\b|g\\.s\\.t\\.l|\\btmi\\b|taxmann|"
            + "\\belt\\b|e\\.l\\.t|\\bstr\\b|\\(\\d+\\)\\s*gstr\\s+\\d|livelaw|\\bitr\\b|\\bstc\\b|\\bvst\\b|\\bctr\\b|\\btaxman\\b|"
            + "\\bmanu/|\\bcentax\\b|\\bscr\\b|\\bdlt\\b|\\bmlj\\b|\\bklt\\b|\\bbomlr\\b|\\bgst\\s*law\\s*times|\\bjt\\s+(?:19|20)\\d{2}|"
            + "\\bscale\\b|\\btiol\\b|\\btax\\s*tmi|\\bcitation\\s*:|\\binsc\\b)");
    private static final Pattern DOCKET_OR_COURT = Pattern.compile(
            "(?i)(?:\\bw\\.?\\s*p\\.?\\s*(?:a\\.?\\s*)?(?:\\(\\s*(?:c|civil|t|tax|l)\\s*\\))?\\s*(?:no|\\d)|writ\\s+petition|civil\\s+appeal|"
            + "\\bc\\.?\\s*a\\.?\\s*no|\\bslp\\b|s\\.\\s*l\\.\\s*p|special\\s+leave|tax\\s+(?:appeal|case|revision)|criminal\\s+appeal|"
            + "\\bcwp\\b|\\bwpa\\b|\\bwpc\\b|\\br/scam?\\b|\\bscam?\\s+no|\\blpa\\b|\\bita\\s*no|\\bstrp?\\b|\\bstrev\\b|"
            + "(?:excise|customs|service\\s+tax|gst)\\s+appeal\\s+no|final\\s+order\\s+no|\\bcestat\\b|\\bitat\\b|\\bnclat?\\b|"
            + "\\bgstat\\b|high\\s+court|supreme\\s+court|\\bhc\\b|\\(\\s*sc\\s*\\)|\\(\\s*s\\.c\\.\\s*\\)|tribunal|\\(\\s*tri\\b|"
            + "\\b(?:decided|judgment|judgement)\\s+(?:on|dated)\\b|\\bdecided\\s+\\d|"
            + "\\(\\s*(?:bom|bombay|del|delhi|mad|madras|cal|calcutta|guj|gujarat|ker|kerala|kar|karn|karnataka|all|allahabad|"
            + "p\\s*&\\s*h|p&h|raj|rajasthan|ori|orissa|odisha|pat|patna|jhar|jharkhand|mp|m\\.p\\.|ap|a\\.p\\.|ts|telangana|tel|"
            + "gau|gauhati|uttarakhand|utt|hp|h\\.p\\.|j\\s*&\\s*k|chh|chhattisgarh|sikkim|tripura|meghalaya|manipur)"
            + "\\.?\\s*(?:hc|h\\.c\\.|high\\s+court)?\\s*\\))");

    // ------------------------------------------------------------------ shapes anywhere (no head, no case signs)

    private static final Pattern ANY_FAQ = Pattern.compile("(?i)(?:\\bfaqs?\\b|frequently\\s+asked|press\\s+release|\\bflyers?\\b|media\\s+release)");
    private static final Pattern ANY_NOTIFICATION = Pattern.compile(
            "(?i)(?:\\bnotification\\b|\\bnotfn\\b|\\b\\d{1,3}\\s*/\\s*(?:19|20)\\d{2}\\s*[-–]\\s*(?:central|integrated|union\\s+territory|state|"
            + "compensation)\\s+(?:tax|cess))");
    private static final Pattern ANY_CIRCULAR = Pattern.compile("(?i)(?:\\bcircular\\b|\\b\\d{1,3}\\s*/\\s*\\d{1,3}\\s*/\\s*(?:19|20)\\d{2}\\s*[-–]\\s*gst\\b)");
    private static final Pattern ANY_INSTRUCTION = Pattern.compile("(?i)(?:\\binstruction\\s+no|removal\\s+of\\s+difficult)");
    private static final Pattern ANY_STATUTE = Pattern.compile(
            "(?i)(?:\\bsection\\s*\\d|\\bsec\\.\\s*\\d|\\bu\\s*/\\s*s\\.?\\s*\\d|\\brule\\s*\\d|\\bschedule\\s+[ivx\\d]|\\barticle\\s*\\d)");

    // ------------------------------------------------------------------ compound references

    /** Joins between the parts of a compound non-case reference. */
    private static final Pattern JOIN = Pattern.compile(
            "(?i)\\s*;\\s*|,?\\s+(?:and|&)\\s+|\\s*&\\s*|,?\\s+r\\s*/\\s*w\\.?\\s+|,?\\s+read\\s+with\\s+|"
            + ",?\\s+(?:as\\s+)?(?:inserted|substituted|amended|omitted|notified|issued|introduced)\\s+(?:by|vide|w\\.e\\.f\\.)\\s+|"
            + ",?\\s+vide\\s+|,?\\s+with\\s+|,?\\s+along\\s+with\\s+|,?\\s+and\\s+also\\s+");

    /** Classifies {@code raw} (null or blank gives {@code other}). */
    public static Reference classify(String raw) {
        String original = raw == null ? "" : raw;
        String s = normalise(original);
        boolean verify = VERIFY_MARKER.matcher(s).find();
        s = VERIFY_MARKER.matcher(s).replaceAll(" ").replaceAll("\\s+", " ").trim();
        s = s.replaceAll("[\\s,;:.]+$", "").trim();
        ReferenceClass head = classOf(s);
        List<Reference> parts = new ArrayList<>();
        if (head != ReferenceClass.CASE_LAW && head != ReferenceClass.ADVANCE_RULING) {
            for (String p : splitCompound(s)) {
                if (p.equals(s)) break;
                parts.add(new Reference(p, p, classOf(p), false, List.of()));
            }
        }
        Reference self = new Reference(original, s, head, verify, List.of());
        if (parts.size() < 2) return new Reference(original, s, head, verify, List.of(self));
        return new Reference(original, s, head, verify, List.copyOf(parts));
    }

    /** Text without the "[VERIFY]" marker (for client-facing text and display). */
    public static String withoutVerifyMarker(String text) {
        if (text == null) return null;
        return VERIFY_MARKER.matcher(text).replaceAll("");
    }

    /** NBSP / zero-width / curly quotes folded, Hindi head words read in English, spaces collapsed. */
    static String normalise(String s) {
        String t = s.replace('\u00a0', ' ').replace("\u200b", "").replace("\u200c", "").replace("\u200d", "")
                .replace('\u2018', '\'').replace('\u2019', '\'').replace('\u201c', '"').replace('\u201d', '"')
                .replace('\u2013', '-').replace('\u2014', '-');
        t = t.replace("धारा", " Section ").replace("नियम", " Rule ").replace("अधिसूचना", " Notification ")
                .replace("परिपत्र", " Circular ").replace("अनुसूची", " Schedule ").replace("बनाम", " v. ")
                .replace("सं.", " No. ").replace("संख्या", " No. ");
        // "Section74" / "Rule36(4)" / "Notfn.No.10/2017": a space between a head word and its number
        t = t.replaceAll("(?i)\\b(section|sec\\.|rule|notification|notfn\\.|circular|circ\\.|article)(?=\\d)", "$1 ");
        t = t.replaceAll("(?i)\\b(notfn\\.|notf\\.|circ\\.|cir\\.|no\\.)(?=[A-Za-z0-9])", "$1 ");
        return t.replaceAll("\\s+", " ").trim();
    }

    /** The class of one (already normalised, marker-free) reference. */
    static ReferenceClass classOf(String text) {
        if (text == null || text.isBlank()) return ReferenceClass.OTHER;
        String s = text.trim();
        if (CATALOGUE_ID.matcher(s).matches()) return ReferenceClass.OTHER;
        String head = LEAD_IN.matcher(s).replaceFirst("");
        if (head.isBlank()) head = s;

        // "Para 3.2 of Circular No. ...", "Entry 122A of Notification No. ...": the document the part belongs to
        Matcher partOf = PART_OF.matcher(head);
        if (partOf.find()) {
            ReferenceClass of = classOf(partOf.group(1));
            if (of == ReferenceClass.NOTIFICATION || of == ReferenceClass.CIRCULAR || of == ReferenceClass.INSTRUCTION_OR_ORDER
                    || of == ReferenceClass.FAQ_OR_PRESS) {
                return of;
            }
        }

        if (HEAD_INSTRUCTION.matcher(head).find()) return ReferenceClass.INSTRUCTION_OR_ORDER;
        if (HEAD_CIRCULAR.matcher(head).find()) return ReferenceClass.CIRCULAR;
        if (HEAD_NOTIFICATION.matcher(head).find()) return ReferenceClass.NOTIFICATION;
        if (HEAD_STATUTE.matcher(head).find() && !VERSUS.matcher(head).find()) return ReferenceClass.STATUTE;
        if (HEAD_FAQ.matcher(head).find()) return ReferenceClass.FAQ_OR_PRESS;

        boolean versus = VERSUS.matcher(" " + s + " ").find();
        boolean court = DOCKET_OR_COURT.matcher(s).find();
        if (ADVANCE_RULING.matcher(s).find() && !(versus && court)) return ReferenceClass.ADVANCE_RULING;
        if (versus || IN_RE.matcher(s).find() || REPORTER.matcher(s).find() || court) return ReferenceClass.CASE_LAW;

        if (ANY_FAQ.matcher(s).find()) return ReferenceClass.FAQ_OR_PRESS;
        if (ANY_INSTRUCTION.matcher(s).find()) return ReferenceClass.INSTRUCTION_OR_ORDER;
        if (ANY_NOTIFICATION.matcher(s).find()) return ReferenceClass.NOTIFICATION;
        if (ANY_CIRCULAR.matcher(s).find()) return ReferenceClass.CIRCULAR;
        if (ANY_STATUTE.matcher(s).find()) return ReferenceClass.STATUTE;
        return ReferenceClass.OTHER;
    }

    /**
     * The parts of a compound non-case reference: the text is cut at a join ("and", "&", ";", "r/w", "read with",
     * "inserted by", "vide", "with") only where the text after it starts with a head of its own (a section, rule,
     * notification, circular ...); "Rules" in "the CGST Rules" or "both dated ..." stay with their part.
     */
    static List<String> splitCompound(String s) {
        List<String> out = new ArrayList<>();
        Matcher m = JOIN.matcher(s);
        int start = 0;
        while (m.find()) {
            String rest = s.substring(m.end());
            if (startsWithHead(rest)) {
                String part = s.substring(start, m.start()).trim();
                if (!part.isEmpty()) out.add(part);
                start = m.end();
            }
        }
        String last = s.substring(start).trim();
        if (!last.isEmpty()) out.add(last);
        return out;
    }

    private static boolean startsWithHead(String rest) {
        String head = LEAD_IN.matcher(rest).replaceFirst("");
        return HEAD_INSTRUCTION.matcher(head).find() || HEAD_CIRCULAR.matcher(head).find()
                || HEAD_NOTIFICATION.matcher(head).find() || HEAD_STATUTE.matcher(head).find() || HEAD_FAQ.matcher(head).find();
    }

    // ------------------------------------------------------------------ normalised key

    private static final Pattern DATED = Pattern.compile("(?i),?\\s*(?:both\\s+)?dated\\s+[0-9./\\-]+\\s*(?:[A-Za-z]+\\s*,?\\s*\\d{4})?");

    /**
     * The key one reference is stored and de-duplicated under: its class and, for case law and advance rulings, the
     * party words of the case ({@link CaseCitation#identity}: "M/s ABC Pvt. Ltd. v. Union of India, (2023) 5 SCC 1" and
     * "ABC Private Limited vs UOI" share a key); for other classes the reference without "dated ...", "No." and
     * punctuation, in lower case ("Circular No. 122/41/2019-GST dated 05.11.2019" == "circular 122/41/2019-gst").
     */
    public static String normalisedKey(Reference r) {
        if (r == null) return "";
        if (r.refClass() == ReferenceClass.CASE_LAW || r.refClass() == ReferenceClass.ADVANCE_RULING) {
            String id = CaseCitation.parse(r.text()).identity();
            if (!id.isBlank()) return r.refClass().code() + ":" + id;
        }
        String t = DATED.matcher(r.text()).replaceAll(" ").toLowerCase(Locale.ROOT);
        if (r.refClass() == ReferenceClass.STATUTE) {
            // "Sec. 16(4) of the CGST Act, 2017" == "Section 16(4), CGST Act"
            t = t.replaceAll("\\bu\\s*/\\s*s\\.?\\s*|\\bsecs?\\.?\\s*(?=\\(?\\d)|\\bs\\.\\s*(?=\\d)", "section ")
                    .replaceAll("\\br\\.\\s*(?=\\d)", "rule ")
                    .replaceAll("\\b(?:of|the|under)\\b", " ")
                    .replaceAll("(?<![/\\d])\\b(?:19|20)\\d{2}\\b(?![/\\d])", " ");
        }
        t = t.replaceAll("\\bno\\.?\\s*", " ").replaceAll("[^a-z0-9/()\\- ]", " ").replaceAll("\\s+", " ").trim();
        return r.refClass().code() + ":" + t;
    }
}
