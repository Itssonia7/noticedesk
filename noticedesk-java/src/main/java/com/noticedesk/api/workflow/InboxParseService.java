package com.noticedesk.api.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.DocumentParsingAgent;
import com.noticedesk.api.agent.NoticeRoutingAgent;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.llm.LlmTransientException;
import com.noticedesk.api.service.rag.RagStoreService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Parses one OCR'd inbox row with the model, routes it to a client / matter / notice, then indexes it as evidence.
 * The one place this happens: the inline path right after OCR ({@link ParseAndRouteWorkflow}) and the 15-second
 * worker ({@link com.noticedesk.api.worker.InboxProcessingWorker}) both call {@link #process}.
 *
 * <p>Each step is its own short transaction with the tenant set inside it (row-level security):
 * <ol>
 *   <li><b>claim</b>: {@code parse_status} 'pending' to 'in_progress' and {@code parse_attempts + 1}, committed before
 *       the model is called. Only one caller can win the claim, so the inline path and the worker never both parse
 *       the same upload; and a row whose attempts reached {@link #MAX_PARSE_ATTEMPTS} is never claimed again, but set
 *       to 'failed' with the reason (the hard cap on paid parse calls per upload);</li>
 *   <li><b>parse</b>: the model call, outside any transaction;</li>
 *   <li><b>store + route</b>: the parsed JSON, 'completed', and the routing (matter / notice) in one transaction. If
 *       routing throws, the parsed JSON is still stored with the error in {@code routing_error}; the row is never
 *       parsed again;</li>
 *   <li><b>evidence</b>: the notice text indexed for the matter, after routing committed, in its own transaction. A
 *       failure here is logged and never touches the routing.</li>
 * </ol>
 */
@Slf4j
@Service
public class InboxParseService {

    /** No inbox row is ever sent to the parsing model more than this many times. */
    public static final int MAX_PARSE_ATTEMPTS = 3;

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final DocumentParsingAgent documentParsingAgent;
    private final NoticeRoutingAgent noticeRoutingAgent;
    private final RagStoreService ragStoreService;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    public InboxParseService(NamedParameterJdbcTemplate jdbc, TransactionTemplate tx,
                             DocumentParsingAgent documentParsingAgent, NoticeRoutingAgent noticeRoutingAgent,
                             RagStoreService ragStoreService, AuditService auditService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.documentParsingAgent = documentParsingAgent;
        this.noticeRoutingAgent = noticeRoutingAgent;
        this.ragStoreService = ragStoreService;
        this.auditService = auditService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    /** Key of the stored parse JSON (raw_parsed_json / notices.raw_extracted_json) naming the provider that parsed it. */
    public static final String PARSE_PROVIDER_KEY = "parse_provider";

    /** The parse with {@link #PARSE_PROVIDER_KEY} added to its payload. */
    static DocumentParsingAgent.ParsedDocument withProvider(DocumentParsingAgent.ParsedDocument p) {
        if (p == null || p.payload() == null) return p;
        Map<String, Object> payload = new java.util.LinkedHashMap<>(p.payload());
        payload.put(PARSE_PROVIDER_KEY, p.providerName());
        return new DocumentParsingAgent.ParsedDocument(payload, p.promptVersion(), p.model(), p.providerName(), p.inputTokens(),
                p.outputTokens());
    }

    /** What {@link #process} did with the row. */
    public enum Outcome { NOT_CLAIMED, PARSE_FAILED, PARSE_RETRY_LATER, ROUTING_FAILED, ROUTED, NOT_ROUTED }

    /**
     * Parses and routes the row if this call can claim it (OCR completed, parse and routing pending, attempts left).
     * Never throws for a parse or routing failure: the row records it.
     */
    public Outcome process(UUID tenantId, UUID inboxId) {
        Map<String, Object> row = inTenantTx(tenantId, () -> claim(tenantId, inboxId));
        if (row == null) {
            log.info("inbox_parse.not_claimed inbox_id={} (not pending, already taken, or out of attempts)", inboxId);
            return Outcome.NOT_CLAIMED;
        }
        int attempt = ((Number) row.get("parse_attempts")).intValue();
        log.info("inbox_parse.start inbox_id={} attempt={}/{}", inboxId, attempt, MAX_PARSE_ATTEMPTS);

        DocumentParsingAgent.ParseInput input = new DocumentParsingAgent.ParseInput(
                inboxId.toString(),
                str(row.get("original_filename")),
                row.get("ingest_channel") != null ? row.get("ingest_channel").toString() : "web_upload",
                row.get("ocr_text") != null ? row.get("ocr_text").toString() : "",
                str(row.get("ocr_provider_used")),
                row.get("page_count") instanceof Number n ? n.intValue() : null);

        DocumentParsingAgent.ParsedDocument parsedRaw;
        try {
            parsedRaw = documentParsingAgent.parseDocument(input, tenantId);
        } catch (RuntimeException e) {
            boolean retry = e instanceof LlmTransientException && attempt < MAX_PARSE_ATTEMPTS;
            String reason = (retry ? "Parsing attempt " + attempt + " of " + MAX_PARSE_ATTEMPTS + " failed; it will be retried: "
                    : "Parsing failed (attempt " + attempt + " of " + MAX_PARSE_ATTEMPTS + "): ")
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            log.warn("inbox_parse.parse_failed inbox_id={} retry={} error={}", inboxId, retry, e.getMessage());
            inTenantTx(tenantId, () -> {
                jdbc.update("UPDATE documents_inbox SET parse_status = :st, parse_error = :err WHERE inbox_id = :id",
                        Map.of("st", retry ? "pending" : "failed", "err", reason, "id", inboxId));
                auditService.emit(tenantId.toString(), null, "document.parsing.failed", "documents_inbox",
                        inboxId.toString(), null, Map.of("error", reason, "attempt", attempt), 2);
                return null;
            });
            return retry ? Outcome.PARSE_RETRY_LATER : Outcome.PARSE_FAILED;
        }

        // which provider produced the parse is kept with it (the notice page says "stub" only for a stub parse)
        final DocumentParsingAgent.ParsedDocument parsed = withProvider(parsedRaw);
        String parsedJson;
        try {
            parsedJson = objectMapper.writeValueAsString(parsed.payload());
        } catch (Exception e) {
            parsedJson = "{}";
        }
        final String json = parsedJson;

        NoticeRoutingAgent.RoutingResult result;
        try {
            result = inTenantTx(tenantId, () -> storeAndRoute(tenantId, inboxId, parsed, json));
        } catch (RuntimeException e) {
            // the routing transaction rolled back: keep the paid parse, record why routing stopped, never parse again
            String reason = "Routing failed: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            log.error("inbox_parse.routing_failed inbox_id={}", inboxId, e);
            inTenantTx(tenantId, () -> {
                jdbc.update("""
                        UPDATE documents_inbox
                        SET raw_parsed_json = CAST(:parsed AS JSONB), parse_status = 'completed', routing_error = :err
                        WHERE inbox_id = :id
                        """, Map.of("parsed", json, "err", reason, "id", inboxId));
                return null;
            });
            return Outcome.ROUTING_FAILED;
        }

        if (result == null || result.matterId() == null || !"routed".equals(result.status())) {
            return Outcome.NOT_ROUTED;
        }

        // evidence indexing: after routing committed, its own transaction; a failure never affects the routing
        try {
            String docType = parsed.payload() != null && parsed.payload().get("document_type") != null
                    ? parsed.payload().get("document_type").toString() : "NOTICE";
            int chunks = inTenantTx(tenantId, () -> ragStoreService.indexInboxNotice(tenantId, result.matterId(), inboxId,
                    str(row.get("original_filename")), str(row.get("ocr_text")), docType).size());
            log.info("inbox_parse.evidence_indexed inbox_id={} matter_id={} chunks={}", inboxId, result.matterId(), chunks);
        } catch (RuntimeException e) {
            log.warn("inbox_parse.evidence_index_failed inbox_id={} (routing kept): {}", inboxId, e.getMessage());
        }
        return Outcome.ROUTED;
    }

    /**
     * Claims the row for one parse. Returns the row's OCR fields, or null when it cannot be claimed. A pending row
     * that already used every attempt is set to 'failed' here with the reason.
     */
    Map<String, Object> claim(UUID tenantId, UUID inboxId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                UPDATE documents_inbox
                SET parse_status = 'in_progress', parse_attempts = parse_attempts + 1, parse_error = NULL
                WHERE inbox_id = :id AND tenant_id = CAST(:tid AS uuid)
                  AND ocr_status = 'completed' AND parse_status = 'pending' AND routing_status = 'pending'
                  AND parse_attempts < :max
                RETURNING inbox_id, original_filename, ingest_channel, ocr_text, ocr_provider_used, page_count,
                          parse_attempts
                """, Map.of("id", inboxId, "tid", tenantId.toString(), "max", MAX_PARSE_ATTEMPTS));
        if (!rows.isEmpty()) return rows.get(0);
        int exhausted = jdbc.update("""
                UPDATE documents_inbox
                SET parse_status = 'failed',
                    parse_error = COALESCE(parse_error || ' ', '') || :why
                WHERE inbox_id = :id AND tenant_id = CAST(:tid AS uuid)
                  AND parse_status = 'pending' AND parse_attempts >= :max
                """, Map.of("id", inboxId, "tid", tenantId.toString(), "max", MAX_PARSE_ATTEMPTS,
                "why", "Stopped after " + MAX_PARSE_ATTEMPTS + " parse attempts; not parsed again. Upload the file again "
                        + "or assign it by hand."));
        if (exhausted > 0) log.warn("inbox_parse.attempts_exhausted inbox_id={}", inboxId);
        return null;
    }

    private NoticeRoutingAgent.RoutingResult storeAndRoute(UUID tenantId, UUID inboxId,
                                                           DocumentParsingAgent.ParsedDocument parsed, String json) {
        jdbc.update("""
                UPDATE documents_inbox
                SET raw_parsed_json = CAST(:parsed AS JSONB), parse_status = 'completed', parse_error = NULL
                WHERE inbox_id = :id
                """, Map.of("id", inboxId, "parsed", json));

        Map<String, Object> audit = new HashMap<>();
        audit.put("document_type", parsed.payload().get("document_type"));
        audit.put("law", parsed.payload().get("law"));
        audit.put("parse_confidence", parsed.payload().get("parse_confidence"));
        audit.put("model", parsed.model());
        audit.put("prompt_version", parsed.promptVersion());
        audit.put("provider", parsed.providerName());
        audit.put("input_tokens", parsed.inputTokens());
        audit.put("output_tokens", parsed.outputTokens());
        auditService.emit(tenantId.toString(), null, "document.parsing.completed", "documents_inbox",
                inboxId.toString(), null, audit, 1);

        NoticeRoutingAgent.RoutingResult result = noticeRoutingAgent.route(
                new NoticeRoutingAgent.RoutingInput(tenantId, inboxId, parsed.payload()), jdbc);
        log.info("inbox_parse.routing_done inbox_id={} status={}", inboxId, result != null ? result.status() : null);
        return result;
    }

    /**
     * Marks every pending row of the tenant that already used all its attempts as failed (the worker calls this so
     * such a row shows its reason instead of staying pending).
     */
    public int failExhausted(UUID tenantId) {
        Integer n = inTenantTx(tenantId, () -> jdbc.update("""
                UPDATE documents_inbox
                SET parse_status = 'failed',
                    parse_error = COALESCE(parse_error || ' ', '') || :why
                WHERE tenant_id = CAST(:tid AS uuid) AND parse_status = 'pending' AND parse_attempts >= :max
                """, Map.of("tid", tenantId.toString(), "max", MAX_PARSE_ATTEMPTS,
                "why", "Stopped after " + MAX_PARSE_ATTEMPTS + " parse attempts; not parsed again. Upload the file again "
                        + "or assign it by hand.")));
        return n != null ? n : 0;
    }

    /** The rows of the tenant the worker may claim (OCR done, parse and routing pending, attempts left). */
    public List<UUID> claimable(UUID tenantId, int limit) {
        return inTenantTx(tenantId, () -> jdbc.queryForList("""
                SELECT inbox_id FROM documents_inbox
                WHERE tenant_id = CAST(:tid AS uuid) AND ocr_status = 'completed' AND parse_status = 'pending'
                  AND routing_status = 'pending' AND parse_attempts < :max
                ORDER BY uploaded_at
                LIMIT :limit
                """, Map.of("tid", tenantId.toString(), "max", MAX_PARSE_ATTEMPTS, "limit", limit), UUID.class));
    }

    private <T> T inTenantTx(UUID tenantId, Supplier<T> work) {
        return tx.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                    Map.of("tid", tenantId.toString()), String.class);
            return work.get();
        });
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}
