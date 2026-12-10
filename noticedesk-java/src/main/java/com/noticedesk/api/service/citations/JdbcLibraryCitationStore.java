package com.noticedesk.api.service.citations;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.model.matching.ReplyTemplate;
import com.noticedesk.api.model.matching.TemplateBlock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** {@link LibraryCitationStore} on Postgres ({@code library_citations}, V38; global, no tenant, no row-level security). */
@Repository
public class JdbcLibraryCitationStore implements LibraryCitationStore {

    static final String COLUMNS = """
            citation_id, template_id, template_version, card_id, citation_text, normalised_key, ref_class, verify_marker, status,
            matched_title, matched_court, matched_date, matched_url, matched_doc_id, check_detail, checked_at, check_method,
            search_count, search_attempts, manual_by, manual_at, manual_source, manual_note, retired_at""";

    public static final String INSERT_SQL = """
            INSERT INTO library_citations (citation_id, template_id, template_version, card_id, citation_text, normalised_key,
                                           ref_class, verify_marker, status, matched_title, matched_court, matched_date,
                                           matched_url, matched_doc_id, check_detail, checked_at, check_method, search_count,
                                           search_attempts, manual_by, manual_at, manual_source, manual_note, retired_at)
            VALUES (:citation_id, :template_id, :template_version, :card_id, :citation_text, :normalised_key, :ref_class,
                    :verify_marker, :status, :matched_title, :matched_court, :matched_date, :matched_url, :matched_doc_id,
                    :check_detail, :checked_at, :check_method, :search_count, :search_attempts, :manual_by, :manual_at,
                    :manual_source, :manual_note, :retired_at)
            """;

    public static final String UPDATE_SQL = """
            UPDATE library_citations SET citation_text = :citation_text, ref_class = :ref_class, verify_marker = :verify_marker,
                   status = :status, matched_title = :matched_title, matched_court = :matched_court, matched_date = :matched_date,
                   matched_url = :matched_url, matched_doc_id = :matched_doc_id, check_detail = :check_detail,
                   checked_at = :checked_at, check_method = :check_method, search_count = :search_count,
                   search_attempts = :search_attempts, manual_by = :manual_by, manual_at = :manual_at,
                   manual_source = :manual_source, manual_note = :manual_note, retired_at = :retired_at, updated_at = NOW()
            WHERE citation_id = :citation_id
            """;

    public static final String LIST_SQL = "SELECT " + COLUMNS + """

            FROM library_citations
            WHERE (CAST(:status AS TEXT) IS NULL OR status = :status)
              AND (CAST(:ref_class AS TEXT) IS NULL OR ref_class = :ref_class)
              AND (CAST(:card_id AS TEXT) IS NULL OR card_id = :card_id)
              AND (:include_retired OR retired_at IS NULL)
            ORDER BY card_id, template_id, template_version, citation_text
            """;

    public static final String FOR_TEMPLATE_SQL = "SELECT " + COLUMNS
            + " FROM library_citations WHERE template_id = :template_id AND template_version = :template_version ORDER BY created_at";
    public static final String BY_KEY_SQL = "SELECT " + COLUMNS
            + " FROM library_citations WHERE normalised_key = :normalised_key ORDER BY created_at";
    public static final String BY_ID_SQL = "SELECT " + COLUMNS + " FROM library_citations WHERE citation_id = :citation_id";
    public static final String TEMPLATES_SQL = """
            SELECT template_id, version, card_id, status, blocks
            FROM reply_templates
            WHERE status <> 'retired'
            ORDER BY template_id, version
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    @Autowired
    public JdbcLibraryCitationStore(@Autowired(required = false) NamedParameterJdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    private static final RowMapper<LibraryCitation> ROW = (rs, n) -> new LibraryCitation(
            rs.getObject("citation_id", UUID.class), rs.getString("template_id"), rs.getInt("template_version"),
            rs.getString("card_id"), rs.getString("citation_text"), rs.getString("normalised_key"), rs.getString("ref_class"),
            rs.getBoolean("verify_marker"), rs.getString("status"), rs.getString("matched_title"), rs.getString("matched_court"),
            rs.getString("matched_date"), rs.getString("matched_url"), rs.getString("matched_doc_id"), rs.getString("check_detail"),
            rs.getObject("checked_at", OffsetDateTime.class), rs.getString("check_method"), rs.getInt("search_count"),
            rs.getInt("search_attempts"), rs.getString("manual_by"), rs.getObject("manual_at", OffsetDateTime.class),
            rs.getString("manual_source"), rs.getString("manual_note"), rs.getObject("retired_at", OffsetDateTime.class));

    private NamedParameterJdbcTemplate jdbc() {
        if (jdbc == null) throw new IllegalStateException("no database: the citation library is not available");
        return jdbc;
    }

    @Override
    public List<LibraryCitation> list(String status, String refClass, String cardId, boolean includeRetired) {
        return jdbc().query(LIST_SQL, new MapSqlParameterSource()
                .addValue("status", blankToNull(status)).addValue("ref_class", blankToNull(refClass))
                .addValue("card_id", blankToNull(cardId)).addValue("include_retired", includeRetired), ROW);
    }

    @Override
    public List<LibraryCitation> forTemplate(String templateId, int version) {
        return jdbc().query(FOR_TEMPLATE_SQL, new MapSqlParameterSource("template_id", templateId)
                .addValue("template_version", version), ROW);
    }

    @Override
    public List<LibraryCitation> byKey(String normalisedKey) {
        return jdbc().query(BY_KEY_SQL, new MapSqlParameterSource("normalised_key", normalisedKey), ROW);
    }

    @Override
    public Optional<LibraryCitation> byId(UUID citationId) {
        return jdbc().query(BY_ID_SQL, new MapSqlParameterSource("citation_id", citationId), ROW).stream().findFirst();
    }

    @Override
    public void insert(LibraryCitation c) {
        jdbc().update(INSERT_SQL, params(c));
    }

    @Override
    public void update(LibraryCitation c) {
        jdbc().update(UPDATE_SQL, params(c));
    }

    @Override
    public List<ReplyTemplate> templates() {
        return jdbc().query(TEMPLATES_SQL, new MapSqlParameterSource(), (rs, n) -> new ReplyTemplate(
                rs.getString("template_id"), rs.getInt("version"), rs.getString("card_id"), null, null, rs.getString("status"),
                blocks(rs.getString("blocks")), List.of(), List.of(), null, List.of(), null, null, null));
    }

    private List<TemplateBlock> blocks(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<List<TemplateBlock>>() {});
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private static MapSqlParameterSource params(LibraryCitation c) {
        return new MapSqlParameterSource()
                .addValue("citation_id", c.citationId()).addValue("template_id", c.templateId())
                .addValue("template_version", c.templateVersion()).addValue("card_id", c.cardId())
                .addValue("citation_text", c.citationText()).addValue("normalised_key", c.normalisedKey())
                .addValue("ref_class", c.refClass()).addValue("verify_marker", c.verifyMarker()).addValue("status", c.status())
                .addValue("matched_title", c.matchedTitle()).addValue("matched_court", c.matchedCourt())
                .addValue("matched_date", c.matchedDate()).addValue("matched_url", c.matchedUrl())
                .addValue("matched_doc_id", c.matchedDocId()).addValue("check_detail", c.checkDetail())
                .addValue("checked_at", c.checkedAt()).addValue("check_method", c.checkMethod())
                .addValue("search_count", c.searchCount()).addValue("search_attempts", c.searchAttempts())
                .addValue("manual_by", c.manualBy()).addValue("manual_at", c.manualAt())
                .addValue("manual_source", c.manualSource()).addValue("manual_note", c.manualNote())
                .addValue("retired_at", c.retiredAt());
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
