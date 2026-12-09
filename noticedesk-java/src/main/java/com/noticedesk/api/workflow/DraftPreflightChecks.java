package com.noticedesk.api.workflow;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.V7ModelPreflight;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.ocr.OcrFactory;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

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
    private final OcrFactory ocrFactory;
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;

    @Autowired
    public DraftPreflightChecks(V7DraftRunner runner, AppProperties properties, ApiUsageLogService usage,
                                OcrFactory ocrFactory, NamedParameterJdbcTemplate jdbc,
                                @Autowired(required = false) TransactionTemplate tx) {
        this.runner = runner;
        this.properties = properties;
        this.usage = usage;
        this.ocrFactory = ocrFactory;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    public DraftPreflightChecks(V7DraftRunner runner, AppProperties properties, ApiUsageLogService usage) {
        this(runner, properties, usage, null, null, null);
    }

    /** The issue-card catalogue the matcher reads; absent in narrow unit tests. */
    private com.noticedesk.api.service.matching.CatalogueService catalogue;

    @Autowired(required = false)
    public void setCatalogue(com.noticedesk.api.service.matching.CatalogueService catalogue) {
        this.catalogue = catalogue;
    }

    @PostConstruct
    void register() {
        // every model the run could use is set and priced (no silent fall-back to ANTHROPIC_MODEL)
        runner.addPreflightCheck(job -> V7ModelPreflight.message(properties, usage));
        // never draft with a real model on the OCR stub's canned text
        runner.addPreflightCheck(this::stubOcrProblem);
        // no cards to match against: say so, with the counts and how to load them, before any call
        runner.addPreflightCheck(job -> emptyCatalogueProblem());
        String startup = V7ModelPreflight.message(properties, usage);
        if (startup != null) log.warn("draft_preflight: {}", startup);
        if (ocrFactory != null && ocrFactory.stubOcrRefusal() != null) log.warn("draft_preflight: {}", ocrFactory.stubOcrRefusal());
    }

    /**
     * The reason to stop when the matcher would see no issue card at all (it used to fail later with a message about
     * the shortlist title pass), with the cards on file by status and how to load the catalogue; null when cards are
     * available.
     */
    String emptyCatalogueProblem() {
        if (catalogue == null) return null;
        if (!catalogue.getActiveCards().isEmpty() || !catalogue.learnedCardsForMatching().isEmpty()) return null;
        String counts = "none on file";
        if (jdbc != null) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT status, COUNT(*)::int AS n FROM issue_cards GROUP BY status ORDER BY status", Map.of());
            if (!rows.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (Map<String, Object> r : rows) {
                    if (sb.length() > 0) sb.append(", ");
                    sb.append(r.get("status")).append(' ').append(r.get("n"));
                }
                counts = sb.toString();
            }
        }
        boolean draftOnly = counts.contains("draft") && !counts.contains("active");
        return "The draft was not started: no active issue cards are loaded, so the notice cannot be matched (issue cards "
                + "on file by status: " + counts + "). Load the firm's catalogue: set PRIVATE_SEED_DIR to the folder with "
                + "cards/, templates/ and stage_templates/, start the backend with SPRING_PROFILES_ACTIVE=private-seed, and "
                + "check that SELECT status, COUNT(*) FROM issue_cards GROUP BY status shows active cards"
                + (draftOnly ? " (draft cards are used only with ALLOW_DRAFT_CARDS=true, for development)" : "")
                + ". No model call was made (cost INR 0).";
    }

    /** The OCR stub configured, or the notice's text produced by it, while a real model provider is configured. */
    String stubOcrProblem(Map<String, Object> job) {
        if (!OcrFactory.realLlmConfigured(properties)) return null;
        if (ocrFactory != null) {
            String configured = ocrFactory.stubOcrRefusal();
            if (configured != null) return "The draft was not started. " + configured + " No model call was made (cost INR 0).";
        }
        if (jdbc == null || tx == null || job.get("notice_id") == null || job.get("tenant_id") == null) return null;
        String tenant = String.valueOf(job.get("tenant_id"));
        List<String> used = tx.execute(s -> {
            jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)", Map.of("tid", tenant), String.class);
            return jdbc.queryForList("""
                    SELECT ib.ocr_provider_used FROM notices n
                    JOIN documents_inbox ib ON ib.inbox_id = n.source_inbox_id
                    WHERE n.notice_id = :nid AND n.tenant_id = CAST(:tid AS uuid)
                    """, Map.of("nid", UUID.fromString(String.valueOf(job.get("notice_id"))), "tid", tenant), String.class);
        });
        if (used != null && !used.isEmpty() && "stub".equalsIgnoreCase(String.valueOf(used.get(0)))) {
            return "The draft was not started: this notice's text came from the OCR stub (canned text, not the notice). "
                    + "Upload the notice again with OCR_PROVIDER_PRIMARY=local. No model call was made (cost INR 0).";
        }
        return null;
    }
}
