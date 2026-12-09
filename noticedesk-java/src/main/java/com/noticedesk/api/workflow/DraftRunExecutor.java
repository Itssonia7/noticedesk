package com.noticedesk.api.workflow;

import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.llm.LlmFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs draft generations off the request thread, so the website's POST returns at once and the run is not cut off
 * by a proxy or Node's 300-second headers timeout.
 *
 * <p>Every task runs with the caller's tenant / user set on the thread ({@link TenantContextHolder}) and the thread
 * marked privacy-strict ({@link LlmFactory#runPrivacyStrict}): as on a request thread, a model call made with no
 * anonymisation scope open is refused. The run itself opens its own scope and per-draft cost cap
 * ({@code DraftRunContext}), exactly as it did on the request thread. Both thread-locals are cleared after each task.
 *
 * <p>A small fixed pool (two runs at a time, a short queue): a full queue refuses the task with
 * {@link RejectedExecutionException} and the caller marks the draft failed.
 */
@Slf4j
@Component
public class DraftRunExecutor implements DisposableBean {

    static final int THREADS = 2;
    static final int QUEUE = 20;

    private final Executor executor;
    private final ThreadPoolExecutor pool;

    public DraftRunExecutor() {
        AtomicInteger n = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(THREADS, THREADS, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE), r -> {
            Thread t = new Thread(r, "draft-run-" + n.incrementAndGet());
            t.setDaemon(true);
            // the application's class loader (prompt files are classpath resources of the packaged jar)
            t.setContextClassLoader(DraftRunExecutor.class.getClassLoader());
            return t;
        });
        this.executor = pool;
    }

    /** For tests: run tasks on the given executor (still wrapped with the context and the privacy-strict mark). */
    public DraftRunExecutor(Executor executor) {
        this.pool = null;
        this.executor = executor;
    }

    /** Runs {@code work} in the background as {@code claims}. */
    public void submit(AuthClaims claims, Runnable work) {
        executor.execute(() -> {
            TenantContextHolder.set(claims);
            try {
                LlmFactory.runPrivacyStrict(work);
            } catch (RuntimeException e) {
                log.error("draft_run_executor.task_failed", e);
            } finally {
                TenantContextHolder.clear();
            }
        });
    }

    @Override
    public void destroy() {
        if (pool != null) pool.shutdownNow();
    }
}
