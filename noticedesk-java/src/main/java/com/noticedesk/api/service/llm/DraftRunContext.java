package com.noticedesk.api.service.llm;

import com.noticedesk.api.service.privacy.PromptPrivacyGuard;

import java.util.UUID;

/**
 * The draft run in progress on this thread: which tenant and draft the model calls belong to. The v7 pipeline runs
 * every stage on the request thread, so a thread-local reaches the agents without changing their signatures.
 * {@link ApiUsageLogService} stamps every usage row with the tenant and draft, so the cost of one draft run can be
 * summed. Opened with {@link #open} in a try-with-resources block; nothing is set outside a draft run.
 */
public final class DraftRunContext implements AutoCloseable {

    private static final ThreadLocal<DraftRunContext> CURRENT = new ThreadLocal<>();

    private final UUID tenantId;
    private final UUID draftId;
    private final DraftRunGuard guard;
    private final PromptPrivacyGuard privacy;
    private final DraftRunContext previous;

    private DraftRunContext(UUID tenantId, UUID draftId, DraftRunGuard guard, PromptPrivacyGuard privacy,
                            DraftRunContext previous) {
        this.tenantId = tenantId;
        this.draftId = draftId;
        this.guard = guard;
        this.privacy = privacy;
        this.previous = previous;
    }

    /** Starts a draft run on this thread; close it (try-with-resources) when the run ends. */
    public static DraftRunContext open(UUID tenantId, UUID draftId) {
        return open(tenantId, draftId, null);
    }

    /**
     * As {@link #open(UUID, UUID)}; with a {@code guard} every call outcome the agents report on this thread is
     * counted by it, and it stops the run after too many failed calls in a row.
     */
    public static DraftRunContext open(UUID tenantId, UUID draftId, DraftRunGuard guard) {
        return open(tenantId, draftId, guard, null);
    }

    /**
     * As {@link #open(UUID, UUID, DraftRunGuard)}; with a {@code privacy} guard every model provider
     * {@link LlmFactory} hands out on this thread checks each outgoing prompt for the run's real client identifiers.
     */
    public static DraftRunContext open(UUID tenantId, UUID draftId, DraftRunGuard guard, PromptPrivacyGuard privacy) {
        DraftRunContext ctx = new DraftRunContext(tenantId, draftId, guard, privacy, CURRENT.get());
        CURRENT.set(ctx);
        return ctx;
    }

    /**
     * A privacy scope for a model call outside a draft run (triage, document parsing, the legacy one-shot draft): no
     * draft id and no failure guard, only the {@code privacy} guard every provider {@link LlmFactory} hands out on this
     * thread enforces. Close it (try-with-resources) when the call ends.
     */
    public static DraftRunContext openPrivacyScope(UUID tenantId, PromptPrivacyGuard privacy) {
        if (privacy == null) throw new IllegalArgumentException("a privacy scope needs a guard");
        return open(tenantId, null, null, privacy);
    }

    /** The outgoing-prompt privacy guard of this run, or null. */
    public PromptPrivacyGuard privacy() {
        return privacy;
    }

    /** The failure guard of this run, or null. */
    public DraftRunGuard guard() {
        return guard;
    }

    /** The run in progress on this thread, or null. */
    public static DraftRunContext current() {
        return CURRENT.get();
    }

    public UUID tenantId() {
        return tenantId;
    }

    public UUID draftId() {
        return draftId;
    }

    @Override
    public void close() {
        if (previous != null) CURRENT.set(previous);
        else CURRENT.remove();
    }
}
