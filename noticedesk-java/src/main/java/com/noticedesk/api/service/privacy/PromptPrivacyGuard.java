package com.noticedesk.api.service.privacy;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The last check before a prompt leaves the server: the real client identifiers of the draft run (the values the
 * anonymiser replaced, and the client's own name / PAN / GSTIN / address from the firm's records) must not appear in
 * any text sent to a model. {@link #violation} names the kind of the first value found (never the value), and the
 * caller refuses the call.
 */
public final class PromptPrivacyGuard {

    /** Shorter values are not checked (a two-letter initial would match ordinary words). */
    public static final int MIN_VALUE_CHARS = 4;

    /** Kinds of mapped values that identify the client or a person; references and dates are not checked. */
    private static final Set<String> CHECKED_KINDS = Set.of(
            AnonymisationMap.KIND_GSTIN, AnonymisationMap.KIND_PAN, AnonymisationMap.KIND_TAXPAYER_NAME,
            AnonymisationMap.KIND_PARTY_NAME, AnonymisationMap.KIND_PERSON_NAME, AnonymisationMap.KIND_ADDRESS,
            AnonymisationMap.KIND_EMAIL, AnonymisationMap.KIND_PHONE, AnonymisationMap.KIND_AADHAAR,
            AnonymisationMap.KIND_ACCOUNT, AnonymisationMap.KIND_TAN, AnonymisationMap.KIND_CIN);

    private record Forbidden(String kind, Pattern pattern) {}

    private final List<Forbidden> forbidden = new ArrayList<>();

    /** The guard for one run: the mapped values of {@code map} (identifying kinds) and every known identifier. */
    public static PromptPrivacyGuard of(AnonymisationMap map, KnownIdentifiers known) {
        PromptPrivacyGuard g = new PromptPrivacyGuard();
        Set<String> seen = new LinkedHashSet<>();
        if (known != null) {
            for (KnownIdentifiers.Known k : known.values()) g.add(k.kind(), k.value(), seen);
        }
        if (map != null) {
            for (AnonymisationMap.Entry e : map.entries()) {
                if (CHECKED_KINDS.contains(e.kind())) g.add(e.kind(), e.value(), seen);
            }
        }
        return g;
    }

    private void add(String kind, String value, Set<String> seen) {
        if (value == null) return;
        String v = value.strip();
        if (v.length() < MIN_VALUE_CHARS || !seen.add(v.toLowerCase(Locale.ROOT))) return;
        // a value that is itself a placeholder shape of the anonymiser is not a real identifier
        if (v.equalsIgnoreCase(NoticeAnonymiser.TAXPAYER_PLACEHOLDER)) return;
        forbidden.add(new Forbidden(kind, KnownIdentifiers.pattern(v)));
    }

    public int size() {
        return forbidden.size();
    }

    /** The kind of the first real identifier found in {@code texts}, or null when none is there. */
    public String violation(String... texts) {
        for (String t : texts) {
            if (t == null || t.isEmpty()) continue;
            for (Forbidden f : forbidden) {
                if (f.pattern().matcher(t).find()) return f.kind();
            }
        }
        return null;
    }
}
