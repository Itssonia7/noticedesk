package com.noticedesk.api.worker;

import com.noticedesk.api.workflow.InboxParseService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Every 15 seconds: parses and routes the inbox rows whose OCR is done but whose parse never ran (for example the
 * server stopped between OCR and parse, or a transient model error asked for a retry). The work itself is
 * {@link InboxParseService#process}: the claim commits before the model call and counts the attempt, so a row is
 * never parsed twice at once and never more than {@link InboxParseService#MAX_PARSE_ATTEMPTS} times in all.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InboxProcessingWorker {

    private final NamedParameterJdbcTemplate jdbc;
    private final InboxParseService inboxParseService;

    @Scheduled(fixedDelay = 15000)
    public void processPendingDocuments() {
        // tenants is not row-level secured
        List<UUID> tenants = jdbc.queryForList("SELECT tenant_id FROM tenants", Map.of(), UUID.class);
        for (UUID tenantId : tenants) {
            try {
                int exhausted = inboxParseService.failExhausted(tenantId);
                if (exhausted > 0) {
                    log.warn("inbox_worker.attempts_exhausted tenant={} rows={}", tenantId, exhausted);
                }
                for (UUID inboxId : inboxParseService.claimable(tenantId, 5)) {
                    inboxParseService.process(tenantId, inboxId);
                }
            } catch (Exception e) {
                log.error("inbox_worker.tenant_failed tenant={}", tenantId, e);
            }
        }
    }
}
