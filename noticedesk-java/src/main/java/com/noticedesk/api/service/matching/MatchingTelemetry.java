package com.noticedesk.api.service.matching;

import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.llm.ApiUsageLogService.UsageCall;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * What the matching step measured (Guardrail 4, phase A3): the label score of every card on the shortlist, the cutoff
 * settings in force, and per model call (the shortlist's AI title pass, the matching call) the model, tokens, max_tokens,
 * effort, whether a retry happened, the duration and the cost in INR split into input, output and cache. No prompt text,
 * no notice text.
 *
 * <p>Reasoning (thinking) tokens: the provider reports them inside {@code output_tokens} and not separately
 * (AnthropicLlmProvider: "output_tokens ... includes thinking tokens"), so {@link CallLog#reasoningTokens()} is null and the
 * output tokens include them.
 */
public record MatchingTelemetry(CallLog titlePass, CallLog matching, Map<String, Double> labelScores, Map<String, Object> cutoffs) {

    public static final String REASONING_NOTE = "not reported separately by the provider; included in output_tokens";

    public MatchingTelemetry {
        labelScores = labelScores != null ? Collections.unmodifiableMap(new LinkedHashMap<>(labelScores)) : Map.of();
        cutoffs = cutoffs != null ? Collections.unmodifiableMap(new LinkedHashMap<>(cutoffs)) : Map.of();
    }

    /** One step's model call(s): the attempts summed. Costs are null when the model has no configured price. */
    public record CallLog(String step, String model, int calls, int inputTokens, int outputTokens, int cacheReadTokens,
                          int cacheWriteTokens, Integer reasoningTokens, Integer maxTokens, String effort, boolean retried,
                          long durationMs, BigDecimal costInputInr, BigDecimal costOutputInr, BigDecimal costCacheInr,
                          BigDecimal costTotalInr) {

        /**
         * The log of a step from the calls captured on the run's thread ({@code captured}, filtered by step), else from the
         * caller's own token totals when nothing was captured (a usage service without capture).
         */
        public static CallLog of(String step, List<UsageCall> captured, String fallbackModel, int[] fallbackTokens, int fallbackCalls,
                                 Integer maxTokens, String effort, long durationMs, ApiUsageLogService pricing) {
            List<UsageCall> calls = new ArrayList<>();
            for (UsageCall c : captured != null ? captured : List.<UsageCall>of()) if (step.equals(c.step())) calls.add(c);
            int in = 0, out = 0, cr = 0, cw = 0;
            String model = fallbackModel;
            BigDecimal ci = BigDecimal.ZERO, co = BigDecimal.ZERO, cc = BigDecimal.ZERO;
            boolean priced = pricing != null;
            if (calls.isEmpty()) {
                if (fallbackTokens != null) {
                    in = fallbackTokens[0];
                    out = fallbackTokens[1];
                    cr = fallbackTokens[2];
                    cw = fallbackTokens[3];
                }
                BigDecimal[] split = split(pricing, model, in, out, cr, cw);
                if (split == null) priced = false;
                else {
                    ci = split[0];
                    co = split[1];
                    cc = split[2];
                }
            } else {
                for (UsageCall c : calls) {
                    in += c.inputTokens();
                    out += c.outputTokens();
                    cr += c.cacheReadTokens();
                    cw += c.cacheWriteTokens();
                    if (c.model() != null) model = c.model();
                    BigDecimal[] split = split(pricing, c.model(), c.inputTokens(), c.outputTokens(), c.cacheReadTokens(), c.cacheWriteTokens());
                    if (split == null) {
                        priced = false;
                        continue;
                    }
                    ci = ci.add(split[0]);
                    co = co.add(split[1]);
                    cc = cc.add(split[2]);
                }
            }
            int n = calls.isEmpty() ? fallbackCalls : calls.size();
            return new CallLog(step, model, n, in, out, cr, cw, null, maxTokens, effort, n > 1, durationMs,
                    priced ? scale(ci) : null, priced ? scale(co) : null, priced ? scale(cc) : null,
                    priced ? scale(ci.add(co).add(cc)) : null);
        }

        /** [input, output, cache] INR for one call, or null when the model cannot be priced. */
        private static BigDecimal[] split(ApiUsageLogService pricing, String model, int in, int out, int cr, int cw) {
            if (pricing == null || model == null || !pricing.hasPrice(model)) return null;
            try {
                return new BigDecimal[]{pricing.calculateCost(model, in, 0, 0, 0)[1], pricing.calculateCost(model, 0, out, 0, 0)[1],
                        pricing.calculateCost(model, 0, 0, cr, cw)[1]};
            } catch (RuntimeException e) {
                return null;
            }
        }

        private static BigDecimal scale(BigDecimal v) {
            return v.setScale(4, RoundingMode.HALF_UP);
        }

        /** The JSON-shaped map stored in the matching log. */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("model", model);
            m.put("calls", calls);
            m.put("retried", retried);
            m.put("input_tokens", inputTokens);
            m.put("output_tokens", outputTokens);
            m.put("cache_read_tokens", cacheReadTokens);
            m.put("cache_write_tokens", cacheWriteTokens);
            m.put("reasoning_tokens", reasoningTokens);
            m.put("reasoning_tokens_note", REASONING_NOTE);
            m.put("max_tokens", maxTokens);
            m.put("effort", effort);
            m.put("duration_ms", durationMs);
            Map<String, Object> cost = new LinkedHashMap<>();
            cost.put("input", costInputInr);
            cost.put("output", costOutputInr);
            cost.put("cache", costCacheInr);
            cost.put("total", costTotalInr);
            m.put("cost_inr", cost);
            return m;
        }

        /** "Rs 3.1200 (input Rs 1.0000, output Rs 2.0000, cache Rs 0.1200)", or why it cannot be computed. */
        public String costLine() {
            if (costTotalInr == null) return "cost not computable (no price configured for model " + model + ")";
            return "Rs " + costTotalInr.toPlainString() + " (input Rs " + costInputInr.toPlainString() + ", output Rs "
                    + costOutputInr.toPlainString() + ", cache Rs " + costCacheInr.toPlainString() + ")";
        }
    }
}
