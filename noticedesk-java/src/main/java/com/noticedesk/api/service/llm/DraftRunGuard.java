package com.noticedesk.api.service.llm;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.llm.ApiUsageLogService.CallOutcome;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * The cost and failure safeguards of one draft run, shared by the website's draft button and the live test runners
 * (which used to keep their own copy in {@code LiveRunGuard}):
 * <ul>
 *   <li>a hard per-draft cost cap in INR: {@link #budget} gives the run a strict {@link NoticeCallBudget}, which checks
 *       the worst case of every model and IndianKanoon call before it is made and stops the run
 *       ({@link CostCapExceededException}) when the call would not fit;</li>
 *   <li>fail fast: after {@code maxConsecutiveFailures} failed or unusable model calls in a row (an agent's first
 *       attempt and its retry both failing) the run is stopped by throwing {@link LlmFatalException} from inside the
 *       agent, so no further call is made and no fallback text is produced.</li>
 * </ul>
 * One instance per run; not shared between runs or threads.
 */
public final class DraftRunGuard {

    public static final BigDecimal DEFAULT_MAX_COST_INR = new BigDecimal("60");
    public static final int DEFAULT_MAX_CONSECUTIVE_FAILURES = 2;

    private final BigDecimal maxCostInr;
    private final int maxConsecutiveFailures;
    private int consecutiveFailures;
    private final List<String> recentFailures = new ArrayList<>();
    private String limitName = "drafting.max-consecutive-failures";

    public DraftRunGuard(BigDecimal maxCostInr, int maxConsecutiveFailures) {
        this.maxCostInr = maxCostInr != null && maxCostInr.signum() > 0 ? maxCostInr : DEFAULT_MAX_COST_INR;
        this.maxConsecutiveFailures = maxConsecutiveFailures > 0 ? maxConsecutiveFailures : DEFAULT_MAX_CONSECUTIVE_FAILURES;
    }

    /** The guard configured by {@code noticedesk.drafting.max-cost-inr-per-draft} / {@code max-consecutive-failures}. */
    public static DraftRunGuard fromProperties(AppProperties properties) {
        AppProperties.Drafting d = properties != null ? properties.getDrafting() : null;
        double cap = d != null ? d.getMaxCostInrPerDraft() : DEFAULT_MAX_COST_INR.doubleValue();
        int failures = d != null ? d.getMaxConsecutiveFailures() : DEFAULT_MAX_CONSECUTIVE_FAILURES;
        return new DraftRunGuard(cap > 0 ? BigDecimal.valueOf(cap) : null, failures);
    }

    /** Names the setting in the abort message (the live runners use their environment variable). */
    public DraftRunGuard limitName(String name) {
        if (name != null && !name.isBlank()) this.limitName = name;
        return this;
    }

    public BigDecimal maxCostInr() {
        return maxCostInr;
    }

    public int maxConsecutiveFailures() {
        return maxConsecutiveFailures;
    }

    /**
     * A strict budget for this run: the per-draft cap, the high-stakes call cap from {@code llm.high-stakes}, priced by
     * {@code pricing}; any refusal stops the run.
     */
    public NoticeCallBudget budget(AppProperties properties, ApiUsageLogService pricing) {
        AppProperties.Llm llm = properties != null ? properties.getLlm() : null;
        Integer calls = llm != null && llm.getHighStakes() != null ? llm.getHighStakes().getMaxCallsPerNotice() : null;
        return new NoticeCallBudget(calls != null && calls > 0 ? calls : Integer.MAX_VALUE, maxCostInr, pricing).stopOnRefusal();
    }

    /** Counts call outcomes reported by the agents; stops the run once the limit is reached. */
    public synchronized void onOutcome(CallOutcome o) {
        if (o.usable()) {
            consecutiveFailures = 0;
            recentFailures.clear();
            return;
        }
        consecutiveFailures++;
        recentFailures.add(o.step() + "#" + o.attempt() + ":" + o.reason());
        if (consecutiveFailures >= maxConsecutiveFailures) {
            throw new LlmFatalException(consecutiveFailures + " consecutive failed or unusable model calls " + recentFailures
                    + " (" + limitName + "=" + maxConsecutiveFailures + ")");
        }
    }

    public synchronized int consecutiveFailures() {
        return consecutiveFailures;
    }
}
