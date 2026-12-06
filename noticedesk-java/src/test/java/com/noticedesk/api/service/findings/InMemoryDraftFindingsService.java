package com.noticedesk.api.service.findings;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.CitationVerificationAgent.VerifiedCitation;
import com.noticedesk.api.service.matching.DraftCheckService;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@link DraftFindingsService} with its storage (drafts and draft_flags rows) in memory, for tests without a database.
 * Everything else (re-check, merge after an edit, override rules, blocking) is the real code. Rows are kept per tenant
 * and every read filters by the tenant, as the SQL does.
 */
public class InMemoryDraftFindingsService extends DraftFindingsService {

    /** A draft as the service reads it. */
    public static final class Draft {
        final UUID tenantId;
        final UUID noticeId;
        final String sectionsJson;
        Timestamp checkedAt;
        Map<String, Object> ctx;
        final List<VerifiedCitation> citations;
        final String noticeText;

        Draft(UUID tenantId, UUID noticeId, String sectionsJson, Map<String, Object> ctx, List<VerifiedCitation> citations, String noticeText) {
            this.tenantId = tenantId;
            this.noticeId = noticeId;
            this.sectionsJson = sectionsJson;
            this.ctx = ctx;
            this.citations = citations;
            this.noticeText = noticeText;
        }
    }

    private final ObjectMapper json = new ObjectMapper();
    public final Map<UUID, Draft> drafts = new HashMap<>();
    public final List<Map<String, Object>> flagRows = new ArrayList<>();
    /** user id -> name, for the override's "by". */
    public final Map<String, String> users = new HashMap<>();

    public InMemoryDraftFindingsService() {
        super(null, new DraftCheckService(null), new ObjectMapper());
    }

    /** Registers a draft (its sections as the API stores them: num, title, body_html). */
    public void putDraft(UUID draftId, UUID tenantId, UUID noticeId, List<Map<String, Object>> sections, Map<String, Object> ctx,
                         List<VerifiedCitation> citations, String noticeText) {
        try {
            drafts.put(draftId, new Draft(tenantId, noticeId, json.writeValueAsString(sections), ctx, citations, noticeText));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    protected Map<String, Object> draftRow(UUID tenantId, UUID draftId) {
        Draft d = drafts.get(draftId);
        if (d == null || !d.tenantId.equals(tenantId)) return null;
        Map<String, Object> row = new HashMap<>();
        row.put("notice_id", d.noticeId);
        row.put("sections_json", d.sectionsJson);
        row.put("findings_checked_at", d.checkedAt);
        return row;
    }

    @Override
    protected Map<String, Object> checkContext(UUID tenantId, UUID draftId) {
        Draft d = drafts.get(draftId);
        return d == null || !d.tenantId.equals(tenantId) || d.ctx == null ? Map.of() : d.ctx;
    }

    @Override
    protected List<VerifiedCitation> citations(UUID tenantId, UUID draftId) {
        Draft d = drafts.get(draftId);
        return d == null || !d.tenantId.equals(tenantId) || d.citations == null ? List.of() : d.citations;
    }

    @Override
    public String noticeText(UUID tenantId, UUID noticeId) {
        for (Draft d : drafts.values()) {
            if (d.tenantId.equals(tenantId) && noticeId != null && noticeId.equals(d.noticeId) && d.noticeText != null) return d.noticeText;
        }
        return null;
    }

    @Override
    protected void markChecked(UUID tenantId, UUID draftId, Map<String, Object> ctx) {
        Draft d = drafts.get(draftId);
        if (d == null || !d.tenantId.equals(tenantId)) return;
        d.checkedAt = Timestamp.from(Instant.now());
        if (ctx != null) d.ctx = ctx;
    }

    @Override
    protected void insert(UUID tenantId, UUID noticeId, UUID draftId, DraftFinding f, String status, String closedReason) {
        Map<String, Object> r = row(tenantId, draftId, f, status);
        if (CLOSED.equals(status)) {
            r.put("closed_at", Timestamp.from(Instant.now()));
            r.put("closed_reason", closedReason);
        }
        add(r);
    }

    @Override
    protected void copy(UUID tenantId, UUID noticeId, UUID draftId, DraftFinding f, Map<String, Object> prev, String status) {
        Map<String, Object> r = row(tenantId, draftId, f, status);
        if (CLOSED.equals(status)) {
            r.put("closed_at", prev.get("closed_at"));
            r.put("closed_reason", prev.get("closed_reason"));
        }
        if (OVERRIDDEN.equals(status)) {
            r.put("overridden_by", prev.get("overridden_by"));
            r.put("overridden_at", prev.get("overridden_at"));
            r.put("override_reason", prev.get("override_reason"));
            r.put("overridden_by_name", prev.get("overridden_by_name"));
        }
        add(r);
    }

    private void add(Map<String, Object> r) {
        for (Map<String, Object> x : flagRows) {
            if (x.get("draft_id").equals(r.get("draft_id")) && x.get("finding_key").equals(r.get("finding_key"))) {
                throw new IllegalStateException("unique (draft_id, finding_key) violated: " + r.get("finding_key"));
            }
        }
        flagRows.add(r);
    }

    private Map<String, Object> row(UUID tenantId, UUID draftId, DraftFinding f, String status) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("flag_id", UUID.randomUUID());
        r.put("tenant_id", tenantId);
        r.put("draft_id", draftId);
        r.put("finding_key", f.key());
        r.put("check_name", f.check());
        r.put("severity", f.severity());
        r.put("status", status);
        r.put("message", f.message());
        r.put("section_num", f.sectionNum());
        r.put("location", f.location());
        try {
            r.put("details_json", json.writeValueAsString(f.details()));
        } catch (Exception e) {
            r.put("details_json", "{}");
        }
        r.put("created_at", Timestamp.from(Instant.now()));
        return r;
    }

    @Override
    protected List<Map<String, Object>> rows(UUID tenantId, UUID draftId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : flagRows) {
            if (r.get("draft_id").equals(draftId) && r.get("tenant_id").equals(tenantId)) out.add(r);
        }
        out.sort(Comparator.<Map<String, Object>>comparingInt(r -> FindingSeverity.BLOCKING.equals(r.get("severity")) ? 0 : 1)
                .thenComparingInt(r -> OPEN.equals(r.get("status")) ? 0 : OVERRIDDEN.equals(r.get("status")) ? 1 : 2)
                .thenComparing(r -> String.valueOf(r.get("finding_key"))));
        return out;
    }

    @Override
    protected OverrideResult storeOverride(UUID tenantId, UUID draftId, UUID findingId, String userId, String reason) {
        for (Map<String, Object> r : flagRows) {
            if (!r.get("flag_id").equals(findingId) || !r.get("draft_id").equals(draftId) || !r.get("tenant_id").equals(tenantId)) continue;
            if (!OPEN.equals(r.get("status"))) return OverrideResult.NOT_OPEN;
            r.put("status", OVERRIDDEN);
            r.put("overridden_by", UUID.fromString(userId));
            r.put("overridden_at", Timestamp.from(Instant.now()));
            r.put("override_reason", reason);
            r.put("overridden_by_name", users.get(userId));
            return OverrideResult.DONE;
        }
        return OverrideResult.NOT_FOUND;
    }
}
