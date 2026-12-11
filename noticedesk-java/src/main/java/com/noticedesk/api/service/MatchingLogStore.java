package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.math.BigDecimal;
import java.sql.Savepoint;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Writes and reads {@code matching_logs} (V42): one row per draft run, under the tenant, linked to the notice and the
 * draft. The SQL lives here so the migration check ({@code ControllerSqlMatchesMigrationsTest}) reads it. The table is
 * row-level secured: the caller runs inside a transaction with {@code app.current_tenant} set. {@link #saveInSavepoint}
 * never throws: a failed insert is rolled back alone and its reason returned, so the draft is stored either way.
 */
@Slf4j
public final class MatchingLogStore {

    private MatchingLogStore() {}

    public static final String INSERT_SQL = """
            INSERT INTO matching_logs (tenant_id, notice_id, draft_id, shortlist, calls, issues, summary, cost_inr)
            VALUES (CAST(:tid AS UUID), CAST(:nid AS UUID), CAST(:did AS UUID), CAST(:shortlist AS JSONB), CAST(:calls AS JSONB),
                    CAST(:issues AS JSONB), CAST(:summary AS JSONB), :cost)
            """;

    public static final String SELECT_FOR_DRAFT_SQL = """
            SELECT ml.log_id, ml.notice_id, ml.draft_id, ml.shortlist::text AS shortlist, ml.calls::text AS calls,
                   ml.issues::text AS issues, ml.summary::text AS summary, ml.cost_inr, ml.created_at
            FROM matching_logs ml
            WHERE ml.draft_id = :did AND ml.tenant_id = CAST(:tid AS uuid)
            ORDER BY ml.created_at DESC
            LIMIT 1
            """;

    /** Inserts the log (in the caller's transaction); throws on failure. */
    public static void insert(NamedParameterJdbcTemplate jdbc, ObjectMapper om, UUID tenantId, UUID noticeId, UUID draftId,
                              Map<String, Object> log) {
        ObjectMapper m = om != null ? om : new ObjectMapper();
        Map<String, Object> p = new HashMap<>();
        p.put("tid", tenantId.toString());
        p.put("nid", noticeId.toString());
        p.put("did", draftId.toString());
        try {
            p.put("shortlist", m.writeValueAsString(log.getOrDefault("shortlist", Map.of())));
            p.put("calls", m.writeValueAsString(log.getOrDefault("calls", Map.of())));
            p.put("issues", m.writeValueAsString(log.getOrDefault("issues", List.of())));
            p.put("summary", m.writeValueAsString(log.getOrDefault("summary", Map.of())));
        } catch (Exception e) {
            throw new IllegalStateException("could not serialise the matching log", e);
        }
        Object summary = log.get("summary");
        Object cost = summary instanceof Map<?, ?> s ? s.get("cost_total_inr") : null;
        p.put("cost", cost instanceof BigDecimal b ? b : cost instanceof Number n ? new BigDecimal(n.toString()) : null);
        jdbc.update(INSERT_SQL, p);
    }

    /** {@link #insert} inside a savepoint; null when stored (or there is no log), else the reason. Never throws. */
    public static String saveInSavepoint(NamedParameterJdbcTemplate jdbc, ObjectMapper om, UUID tenantId, UUID noticeId, UUID draftId,
                                         Map<String, Object> log) {
        if (log == null || log.isEmpty()) return "no matching log was built for this run";
        Savepoint[] sp = new Savepoint[1];
        try {
            jdbc.getJdbcTemplate().execute((ConnectionCallback<Void>) con -> {
                if (!con.getAutoCommit()) sp[0] = con.setSavepoint();
                return null;
            });
        } catch (RuntimeException e) {
            MatchingLogStore.log.debug("matching_logs: no savepoint ({})", e.getMessage());
        }
        try {
            insert(jdbc, om, tenantId, noticeId, draftId, log);
            return null;
        } catch (RuntimeException e) {
            if (sp[0] != null) {
                try {
                    jdbc.getJdbcTemplate().execute((ConnectionCallback<Void>) con -> {
                        con.rollback(sp[0]);
                        return null;
                    });
                } catch (RuntimeException re) {
                    MatchingLogStore.log.warn("matching_logs: rollback to savepoint failed: {}", re.getMessage());
                }
            }
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            String why = root.getMessage() != null ? root.getMessage().strip() : e.getClass().getSimpleName();
            MatchingLogStore.log.error("Failed to persist matching_logs for draft {} (the draft continues): {}", draftId, why);
            return why;
        }
    }

    /** The draft's log row for the caller's tenant, or null (inside a tenant transaction). */
    public static Map<String, Object> forDraft(NamedParameterJdbcTemplate jdbc, UUID tenantId, UUID draftId) {
        List<Map<String, Object>> rows = jdbc.queryForList(SELECT_FOR_DRAFT_SQL, Map.of("did", draftId, "tid", tenantId.toString()));
        return rows.isEmpty() ? null : rows.get(0);
    }
}
