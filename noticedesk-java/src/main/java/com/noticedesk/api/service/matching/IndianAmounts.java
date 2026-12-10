package com.noticedesk.api.service.matching;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rupee amounts as notices write them: Indian grouping ("4,49,46,680"), western grouping ("4,494,680"), plain digits,
 * with or without "Rs." / "Rs" / "INR" / "₹", a trailing "/-", paise ("44,94,680.00"), and lakh / crore forms
 * ("₹44.95 lakh", "Rs 4.49 crore", "2 Cr"). A lakh / crore figure is marked approximate (it is usually rounded).
 */
public final class IndianAmounts {

    private IndianAmounts() {}

    /** One amount found in a text: its value, whether it was written in lakh / crore, and where it is. */
    public record Amount(BigDecimal value, boolean approximate, int start, int end, String text) {}

    private static final BigDecimal LAKH = new BigDecimal("100000");
    private static final BigDecimal CRORE = new BigDecimal("10000000");

    /**
     * Currency marker (optional), the number, paise (optional), "/-" (optional), lakh / crore (optional). The number
     * is grouped with commas or plain digits; a lakh / crore figure may carry decimals.
     */
    static final Pattern AMOUNT = Pattern.compile(
            "(?i)(?<![\\w.,])(?:(Rs\\.?|INR|₹)\\s*)?(\\d{1,3}(?:,\\d{2,3})+|\\d+)(?:\\.(\\d{1,4}))?(?![\\d,]*\\d)"
                    + "(?:\\s*/-)?(?:\\s*(lakhs?|lacs?|crores?|cr\\b\\.?))?");

    /** The first amount in {@code s} (any number when nothing better marks one), or null. */
    public static BigDecimal parse(String s) {
        Amount a = first(s, false);
        return a != null ? a.value() : null;
    }

    /** The first amount of {@code s}; with {@code markedOnly} only one with a currency marker, grouping or a unit. */
    public static Amount first(String s, boolean markedOnly) {
        List<Amount> all = findAll(s, markedOnly);
        return all.isEmpty() ? null : all.get(0);
    }

    /**
     * Every amount in {@code s}. With {@code markedOnly} a bare number ("30 days", "Section 74") is skipped: an amount
     * needs a currency marker, comma grouping or a lakh / crore unit.
     */
    public static List<Amount> findAll(String s, boolean markedOnly) {
        List<Amount> out = new ArrayList<>();
        if (s == null || s.isBlank()) return out;
        Matcher m = AMOUNT.matcher(s);
        while (m.find()) {
            String currency = m.group(1);
            String number = m.group(2);
            String fraction = m.group(3);
            String unit = m.group(4);
            boolean marked = currency != null || number.contains(",") || unit != null;
            if (markedOnly && !marked) continue;
            if (number.contains(",") && !validGrouping(number)) continue;
            BigDecimal v = new BigDecimal(number.replace(",", "") + (fraction != null ? "." + fraction : ""));
            if (unit != null) {
                String u = unit.toLowerCase(Locale.ROOT);
                v = v.multiply(u.startsWith("cr") ? CRORE : LAKH);
                v = v.setScale(0, java.math.RoundingMode.HALF_UP);
            }
            out.add(new Amount(v, unit != null, m.start(), m.end(), m.group().trim()));
        }
        return out;
    }

    /**
     * Indian grouping (last group of three, the others of two: "4,49,46,680") or western grouping (all of three:
     * "44,946,680"); anything else ("4,4946,680") is not read as one number.
     */
    static boolean validGrouping(String number) {
        String[] g = number.split(",");
        if (g[g.length - 1].length() != 3) return false;
        boolean indian = true;
        boolean western = true;
        for (int i = 1; i < g.length - 1; i++) {
            if (g[i].length() != 2) indian = false;
            if (g[i].length() != 3) western = false;
        }
        return indian || western;
    }
}
