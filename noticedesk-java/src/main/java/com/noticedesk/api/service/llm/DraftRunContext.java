package com.noticedesk.api.service.llm;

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
    private final DraftRunContext previous;

    private DraftRunContext(UUID tenantId, UUID draftId, DraftRunContext previous) {
        this.tenantId = tenantId;
        this.draftId = draftId;
        this.previous = previous;
    }

    /** Starts a draft run on this thread; close it (try-with-resources) when the run ends. */
    public static DraftRunContext open(UUID tenantId, UUID draftId) {
        DraftRunContext ctx = new DraftRunContext(tenantId, draftId, CURRENT.get());
        CURRENT.set(ctx);
        return ctx;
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
