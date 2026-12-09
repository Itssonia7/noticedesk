package com.noticedesk.api.workflow;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Parse-and-route straight after OCR (the upload's background thread, {@code DocumentController}).
 *
 * <p>The work is {@link InboxParseService#process}: every database step runs in its own {@code TransactionTemplate}
 * transaction with {@code app.current_tenant} set inside it. (This class used to call its own {@code @Transactional}
 * methods on {@code this}; Spring's proxy never saw those calls, so the transaction-local tenant setting was gone
 * before the next statement, row-level security hid the row and every upload logged {@code parse_route.inbox_missing},
 * leaving the parse to the 15-second worker.) The claim inside {@code process} makes the inline path and the worker
 * exclusive: one parse per upload.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ParseAndRouteWorkflow {

    private final InboxParseService inboxParseService;

    public InboxParseService.Outcome run(UUID inboxId, UUID tenantId) {
        log.info("parse_route.start inbox_id={} tenant_id={}", inboxId, tenantId);
        InboxParseService.Outcome outcome = inboxParseService.process(tenantId, inboxId);
        log.info("parse_route.done inbox_id={} outcome={}", inboxId, outcome);
        return outcome;
    }
}
