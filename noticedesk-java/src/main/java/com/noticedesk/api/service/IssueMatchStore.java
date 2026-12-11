package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.Savepoint;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Writes and reads {@code issue_matches}: one row per issue of a draft run, under the tenant, linked to the notice and
 * the draft (V23 + V37). The SQL lives here so the migration check ({@code ControllerSqlMatchesMigrationsTest}) reads it.
 *
 * <p>issue_matches is row-level secured: the caller runs inside a transaction with {@code app.current_tenant} set (the
 * draft runner's store transaction). {@link #saveInSavepoint} wraps the inserts in a savepoint, so a failed insert is
 * rolled back alone and never aborts the draft's own transaction.
 */
@Slf4j
public final class IssueMatchStore {

    private IssueMatchStore() {}

    public static final String INSERT_SQL = """
            INSERT INTO issue_matches (
                tenant_id, notice_id, draft_id, issue_no, kind, status, card_ids, alternate_card_ids, notice_paras,
                facts, why, not_this_if, facts_to_confirm, flags, writer, rejected_card_id, proposed_card_id, status_reason,
                candidates, deciding_facts
            ) VALUES (
                CAST(:tid AS UUID), CAST(:nid AS UUID), CAST(:did AS UUID), :issueNo, :kind, :status,
                CAST(:cardIds AS JSONB), CAST(:altIds AS JSONB), CAST(:paras AS JSONB),
                CAST(:facts AS JSONB), :why, CAST(:notThisIf AS JSONB), CAST(:toConfirm AS JSONB), CAST(:flags AS JSONB), :writer,
                :rejectedCardId, :proposedCardId, :statusReason, CAST(:candidates AS JSONB), CAST(:decidingFacts AS JSONB)
            )
            """;

    public static final String SELECT_FOR_DRAFT_SQL = """
            SELECT im.match_id, im.issue_no, im.kind, im.status, im.card_ids::text AS card_ids,
                   im.alternate_card_ids::text AS alternate_card_ids, im.notice_paras::text AS notice_paras, im.why,
                   im.not_this_if::text AS not_this_if, im.facts_to_confirm::text AS facts_to_confirm,
                   im.flags::text AS flags, im.facts::text AS facts, im.writer, im.rejected_card_id, im.proposed_card_id, im.status_reason,
                   im.candidates::text AS candidates, im.deciding_facts::text AS deciding_facts, im.chosen_card_id, im.chosen_by,
                   im.chosen_at, im.chosen_note, im.notice_id, im.draft_id, im.created_at
            FROM issue_matches im
            WHERE im.draft_id = :did AND im.tenant_id = CAST(:tid AS uuid)
            ORDER BY im.issue_no
            """;

    /** Inserts every record (in the caller's transaction); throws on the first failure. */
    public static void insertAll(NamedParameterJdbcTemplate jdbc, ObjectMapper om, UUID tenantId, UUID noticeId, UUID draftId,
                                 List<IssueMatchRecord> records) {
        ObjectMapper m = om != null ? om : new ObjectMapper();
        for (IssueMatchRecord r : records) {
            Map<String, Object> p = new HashMap<>();
            p.put("tid", tenantId.toString());
            p.put("nid", noticeId.toString());
            p.put("did", draftId != null ? draftId.toString() : null);
            p.put("issueNo", r.issueNo());
            p.put("kind", r.kind());
            p.put("status", r.status());
            try {
                p.put("cardIds", m.writeValueAsString(r.cardIds()));
                p.put("altIds", m.writeValueAsString(r.alternateCardIds()));
                p.put("paras", m.writeValueAsString(r.noticeParas()));
                p.put("facts", m.writeValueAsString(r.facts()));
                p.put("notThisIf", m.writeValueAsString(r.notThisIf()));
                p.put("toConfirm", m.writeValueAsString(r.factsToConfirm()));
                p.put("flags", m.writeValueAsString(r.flags()));
                p.put("candidates", m.writeValueAsString(r.candidatesForStorage()));
                p.put("decidingFacts", m.writeValueAsString(r.decidingFacts()));
            } catch (Exception e) {
                throw new IllegalStateException("could not serialise issue match #" + r.issueNo(), e);
            }
            p.put("why", r.why() != null ? r.why() : "");
            p.put("writer", r.writer());
            p.put("rejectedCardId", r.rejectedCardId());
            p.put("proposedCardId", r.proposedCardId());
            p.put("statusReason", r.statusReason());
            jdbc.update(INSERT_SQL, p);
        }
    }

    /**
     * {@link #insertAll} inside a savepoint of the caller's transaction (plain inserts when there is none). Returns null
     * when stored, else the reason (the savepoint is rolled back; the caller's transaction stays usable).
     */
    public static String saveInSavepoint(NamedParameterJdbcTemplate jdbc, ObjectMapper om, UUID tenantId, UUID noticeId,
                                         UUID draftId, List<IssueMatchRecord> records) {
        if (records == null || records.isEmpty()) return null;
        Savepoint[] sp = new Savepoint[1];
        try {
            jdbc.getJdbcTemplate().execute((ConnectionCallback<Void>) con -> {
                if (!con.getAutoCommit()) sp[0] = con.setSavepoint();
                return null;
            });
        } catch (RuntimeException e) {
            log.debug("issue_matches: no savepoint ({})", e.getMessage());
        }
        try {
            insertAll(jdbc, om, tenantId, noticeId, draftId, records);
            return null;
        } catch (RuntimeException e) {
            if (sp[0] != null) {
                try {
                    jdbc.getJdbcTemplate().execute((ConnectionCallback<Void>) con -> {
                        con.rollback(sp[0]);
                        return null;
                    });
                } catch (RuntimeException re) {
                    log.warn("issue_matches: rollback to savepoint failed: {}", re.getMessage());
                }
            }
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            String why = root.getMessage() != null ? root.getMessage().strip() : e.getMessage();
            log.error("Failed to persist issue_matches for notice {} draft {} (the draft continues): {}", noticeId, draftId, why);
            return why != null ? why : e.getClass().getSimpleName();
        }
    }

    /** The rows of a draft for the caller's tenant (inside a tenant transaction). */
    public static List<Map<String, Object>> forDraft(NamedParameterJdbcTemplate jdbc, UUID tenantId, UUID draftId) {
        return jdbc.queryForList(SELECT_FOR_DRAFT_SQL, Map.of("did", draftId, "tid", tenantId.toString()));
    }
}
