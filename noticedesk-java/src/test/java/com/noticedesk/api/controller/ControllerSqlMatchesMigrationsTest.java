package com.noticedesk.api.controller;

import com.noticedesk.api.testsupport.MigrationSchema;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every column a controller's SQL names exists in the schema the Flyway migrations build.
 *
 * <p>The suite has no database rig (Flyway is off in tests), so {@code DraftController} could select
 * and insert {@code drafts.internal_note} / {@code drafts.generated_by}, which no migration creates
 * (V15 adds {@code internal_partner_note} and {@code generated_by_user_id}), and only fail at run time.
 * This reads the migration files (see {@link MigrationSchema}) and checks the SQL text in the controller
 * sources against them.
 */
class ControllerSqlMatchesMigrationsTest {

    private static final Path MIGRATIONS = Path.of("src/main/resources/db/migration");
    private static final Path CONTROLLERS = Path.of("src/main/java/com/noticedesk/api/controller");

    private static MigrationSchema schema;

    @BeforeAll
    static void load() throws Exception {
        schema = MigrationSchema.load(MIGRATIONS);
    }

    @Test
    void schemaReaderSeesTheMigrationColumns() {
        // Spot checks against the columns Postgres 16 reports after applying V1..V29.
        assertTrue(schema.hasColumn("drafts", "internal_partner_note"));
        assertTrue(schema.hasColumn("drafts", "generated_by_user_id"));
        assertTrue(schema.hasColumn("drafts", "sections"));
        assertFalse(schema.hasColumn("drafts", "internal_note"));
        assertFalse(schema.hasColumn("drafts", "generated_by"));
        assertTrue(schema.hasColumn("documents", "s3_key"));
        assertTrue(schema.hasColumn("documents", "size_bytes"));
        assertTrue(schema.hasColumn("documents", "deleted_at"));
        assertFalse(schema.hasColumn("documents", "storage_key"));
        assertTrue(schema.hasColumn("documents_inbox", "routing_error"));
        assertTrue(schema.hasColumn("notices", "source_inbox_id"));
        assertTrue(schema.hasColumn("citations", "action_taken"));
        assertFalse(schema.tables().containsKey("draft_citations"));
        assertEquals(Set.of("tenant_id", "matter_id", "status", "content"),
                schema.tables().get("drafts").required());
        assertEquals(Set.of("tenant_id", "matter_id", "filename"),
                schema.tables().get("documents").required());
    }

    @Test
    void checkerCatchesTheOldDraftColumnNames() {
        List<String> select = schema.check("""
                SELECT d.draft_id, d.sections, d.internal_note, u.name AS generated_by_name
                FROM drafts d LEFT JOIN users u ON u.user_id = d.generated_by
                WHERE d.draft_id = :did
                """);
        assertTrue(select.contains("unknown column drafts.internal_note (as d.internal_note)"), select.toString());
        assertTrue(select.contains("unknown column drafts.generated_by (as d.generated_by)"), select.toString());

        List<String> insert = schema.check("""
                INSERT INTO drafts (matter_id, tenant_id, version, status, sections, internal_note, generated_by)
                VALUES (:mid, :tid::uuid, :version, :status, :sections::jsonb, :note, :gen_by::uuid)
                """);
        assertTrue(insert.contains("unknown column drafts.internal_note (INSERT)"), insert.toString());
        assertTrue(insert.contains("unknown column drafts.generated_by (INSERT)"), insert.toString());
        assertTrue(insert.contains("INSERT into drafts misses NOT NULL column content"), insert.toString());

        List<String> unaliased = schema.check(
                "SELECT draft_id, internal_note FROM drafts WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)");
        assertEquals(List.of("unknown column drafts.internal_note"), unaliased);

        assertEquals(List.of("unknown table draft_citations"),
                schema.check("SELECT citation_id FROM draft_citations WHERE draft_id = :did"));
    }

    @Test
    void theIssueMatchesInsertNamesOnlyMigratedColumns() {
        // the columns the draft run writes per issue (V37 adds the detail columns)
        for (String c : List.of("tenant_id", "notice_id", "draft_id", "issue_no", "kind", "status", "card_ids",
                "alternate_card_ids", "notice_paras", "facts", "why", "not_this_if", "facts_to_confirm", "flags", "writer",
                // V39 (phase A3): the card the matcher chose but was not shown
                "rejected_card_id",
                // V40: the proposed entry whose ready draft was refused, and why the issue has its status
                "proposed_card_id", "status_reason",
                // V43 (phase A4): an unsure issue's candidates and deciding facts, and the CA's choice
                "candidates", "deciding_facts", "chosen_card_id", "chosen_by", "chosen_at", "chosen_note")) {
            assertTrue(schema.hasColumn("issue_matches", c), "issue_matches." + c);
        }
        assertEquals(List.of(), schema.check(com.noticedesk.api.service.IssueMatchStore.INSERT_SQL));
        assertEquals(List.of(), schema.check(com.noticedesk.api.service.IssueMatchStore.SELECT_FOR_DRAFT_SQL));
        // a column no migration creates fails here, in the ordinary run, without a database
        assertTrue(schema.check(com.noticedesk.api.service.IssueMatchStore.INSERT_SQL.replace("writer", "written_by"))
                .contains("unknown column issue_matches.written_by (INSERT)"));
        assertTrue(schema.check(com.noticedesk.api.service.IssueMatchStore.INSERT_SQL.replace("deciding_facts", "decisive_facts"))
                .contains("unknown column issue_matches.decisive_facts (INSERT)"));
    }

    @Test
    void theIssueChoiceSqlNamesOnlyMigratedColumns() {
        // phase A4: POST /v1/drafts/{id}/issues/{issue_no}/choose reads the draft and the issue row and records the choice (V43)
        for (String sql : List.of(com.noticedesk.api.service.IssueChoiceService.DRAFT_SQL,
                com.noticedesk.api.service.IssueChoiceService.ISSUE_SQL,
                com.noticedesk.api.service.IssueChoiceService.USER_SQL,
                com.noticedesk.api.service.IssueChoiceService.CHOOSE_SQL)) {
            assertEquals(List.of(), schema.check(sql), sql);
        }
        assertTrue(schema.check(com.noticedesk.api.service.IssueChoiceService.CHOOSE_SQL.replace("chosen_note", "choice_note"))
                .contains("unknown column issue_matches.choice_note (UPDATE SET)"));
    }

    @Test
    void theMatchingLogSqlNamesOnlyMigratedColumns() {
        // V42 (phase A3): one matching log per draft run
        for (String c : List.of("log_id", "tenant_id", "notice_id", "draft_id", "shortlist", "calls", "issues", "summary", "cost_inr",
                "created_at")) {
            assertTrue(schema.hasColumn("matching_logs", c), "matching_logs." + c);
        }
        assertEquals(List.of(), schema.check(com.noticedesk.api.service.MatchingLogStore.INSERT_SQL));
        assertEquals(List.of(), schema.check(com.noticedesk.api.service.MatchingLogStore.SELECT_FOR_DRAFT_SQL));
        assertTrue(schema.check(com.noticedesk.api.service.MatchingLogStore.INSERT_SQL.replace("summary", "summaries"))
                .contains("unknown column matching_logs.summaries (INSERT)"));
    }

    @Test
    void theLibraryCitationSqlNamesOnlyMigratedColumns() {
        // V38: one verification record per distinct template citation (global catalogue, no tenant_id)
        for (String c : List.of("citation_id", "template_id", "template_version", "card_id", "citation_text", "normalised_key",
                "ref_class", "verify_marker", "status", "matched_title", "matched_court", "matched_date", "matched_url",
                "matched_doc_id", "check_detail", "checked_at", "check_method", "search_count", "search_attempts", "manual_by",
                "manual_at", "manual_source", "manual_note", "retired_at", "created_at", "updated_at")) {
            assertTrue(schema.hasColumn("library_citations", c), "library_citations." + c);
        }
        assertFalse(schema.hasColumn("library_citations", "tenant_id"), "the library is global like reply_templates");
        for (String sql : List.of(com.noticedesk.api.service.citations.JdbcLibraryCitationStore.INSERT_SQL,
                com.noticedesk.api.service.citations.JdbcLibraryCitationStore.UPDATE_SQL,
                com.noticedesk.api.service.citations.JdbcLibraryCitationStore.LIST_SQL,
                com.noticedesk.api.service.citations.JdbcLibraryCitationStore.FOR_TEMPLATE_SQL,
                com.noticedesk.api.service.citations.JdbcLibraryCitationStore.BY_KEY_SQL,
                com.noticedesk.api.service.citations.JdbcLibraryCitationStore.BY_ID_SQL,
                com.noticedesk.api.service.citations.JdbcLibraryCitationStore.TEMPLATES_SQL)) {
            assertEquals(List.of(), schema.check(sql), sql);
        }
        assertTrue(schema.check(com.noticedesk.api.service.citations.JdbcLibraryCitationStore.INSERT_SQL.replace("manual_note", "manual_notes"))
                .contains("unknown column library_citations.manual_notes (INSERT)"));
    }

    @Test
    void checkerAcceptsCorrectStatements() {
        assertEquals(List.of(), schema.check("""
                SELECT d.draft_id, d.internal_partner_note, u.name AS generated_by_name
                FROM drafts d LEFT JOIN users u ON u.user_id = d.generated_by_user_id
                WHERE d.draft_id = :did AND d.tenant_id = CAST(:tid AS uuid)
                """));
        assertEquals(List.of(), schema.check(
                "UPDATE documents_inbox SET ocr_status = 'pending', ocr_error = NULL WHERE inbox_id = :id"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DraftController.java", "DocumentController.java", "MatterDocumentController.java",
            "../workflow/WorkflowDispatcher.java", "../workflow/V7DraftRunner.java",
            // every other controller the website calls (notices.issue / notices.assigned_to, missing before V33, and
            // a matters INSERT without the NOT NULL law made POST /v1/notices answer 500 on Postgres)
            "NoticeController.java", "RoutingController.java", "RegistrationController.java", "ClientController.java",
            "SearchController.java", "SessionController.java", "TriageController.java",
            // the issue_matches insert and the GET /v1/drafts/{id}/issues read (V23 + V37)
            "../service/IssueMatchStore.java", "../service/V7DraftingPipelineService.java",
            // the unsure-issue choice (V43)
            "../service/IssueChoiceService.java",
            // the citation library (V38)
            "../service/citations/JdbcLibraryCitationStore.java"})
    void controllerSqlNamesOnlyMigratedColumns(String file) throws Exception {
        String source = Files.readString(CONTROLLERS.resolve(file));
        List<String> statements = MigrationSchema.sqlInJavaSource(source);
        assertFalse(statements.isEmpty(), "no SQL found in " + file);

        List<String> problems = new ArrayList<>();
        for (String sql : statements) {
            for (String p : schema.check(sql)) {
                problems.add(p + "\n    in: " + sql.strip().replaceAll("\\s+", " "));
            }
        }
        assertTrue(problems.isEmpty(), file + ":\n" + String.join("\n", problems));
    }
}
