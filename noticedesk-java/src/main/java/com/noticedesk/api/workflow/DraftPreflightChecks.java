package com.noticedesk.api.workflow;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.V7ModelPreflight;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * The checks the website's draft run makes before its first model call (registered with {@link V7DraftRunner}). A
 * problem fails the new draft row at zero cost with the reason, which the website shows; nothing is scheduled.
 */
@Slf4j
@Component
public class DraftPreflightChecks {

    private final V7DraftRunner runner;
    private final AppProperties properties;
    private final ApiUsageLogService usage;

    public DraftPreflightChecks(V7DraftRunner runner, AppProperties properties, ApiUsageLogService usage) {
        this.runner = runner;
        this.properties = properties;
        this.usage = usage;
    }

    @PostConstruct
    void register() {
        // every model the run could use is set and priced (no silent fall-back to ANTHROPIC_MODEL)
        runner.addPreflightCheck(job -> V7ModelPreflight.message(properties, usage));
        String startup = V7ModelPreflight.message(properties, usage);
        if (startup != null) log.warn("draft_preflight: {}", startup);
    }
}
