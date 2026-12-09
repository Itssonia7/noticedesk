package com.noticedesk.api.service.rag;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.rag.*;
import com.noticedesk.api.service.embedding.EmbeddingProvider;
import com.noticedesk.api.service.embedding.EmbeddingService;
import com.noticedesk.api.service.llm.PrivacyGuardedLlmProvider;
import com.noticedesk.api.service.privacy.AnonymisationMap;
import com.noticedesk.api.service.privacy.KnownIdentifiers;
import com.noticedesk.api.service.privacy.NoticeAnonymiser;
import com.noticedesk.api.service.privacy.PromptPrivacyGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
@Slf4j
public class RagStoreService {

    private final NamedParameterJdbcTemplate jdbc;
    private final EmbeddingService          embeddingService;
    private final EmbeddingProvider         embeddingProvider;
    private final AppProperties              properties;

    @org.springframework.beans.factory.annotation.Autowired
    public RagStoreService(NamedParameterJdbcTemplate jdbc, EmbeddingService embeddingService, EmbeddingProvider embeddingProvider, AppProperties properties) {
        this.jdbc = jdbc;
        this.embeddingService = embeddingService;
        this.embeddingProvider = embeddingProvider;
        this.properties = properties != null ? properties : new AppProperties();
    }

    public RagStoreService(NamedParameterJdbcTemplate jdbc, EmbeddingService embeddingService, EmbeddingProvider embeddingProvider) {
        this(jdbc, embeddingService, embeddingProvider, new AppProperties());
    }

    private static final List<EvidenceChunk> IN_MEMORY_EVIDENCE_STORE = new CopyOnWriteArrayList<>();
    private static final List<LegalChunk>    IN_MEMORY_LEGAL_STORE    = new CopyOnWriteArrayList<>();

    public static final String GOLD_STANDARD_GSTR2A_TEMPLATE =
            "GOLD-STANDARD TEMPLATE GUIDANCE (FY 2017-18 / 2018-19 ITC Mismatch Defense):\n" +
            "1. Synopsis: State demand under Section 73 is misconceived as GSTR-2A was a dynamic view statement.\n" +
            "2. Primary Ground: Section 16(2) conditions (invoice possession, receipt of goods, payment) fully satisfied.\n" +
            "3. CBIC Circular 183/15/2022-GST: Mismatches are verification triggers, not automatic reversal grounds.\n" +
            "4. Prospective Application: Rule 36(4) matching restrictions apply prospectively from 9 Oct 2019.\n" +
            "5. Judicial Precedents: Cite Calcutta HC Suncraft Energy (2023) and Madras HC D.Y. Beathel (2021) " +
            "confirming department must first proceed against defaulting supplier before reversing buyer ITC.";

    /**
     * The chunks as the embedding model may see them: the whole document is anonymised once by the drafting
     * anonymiser, then every chunk is anonymised with the values that pass found (and its own layout pass), and checked
     * by the {@link PromptPrivacyGuard} of those values. A chunk still holding one is refused
     * ({@link PrivacyGuardedLlmProvider.PromptPrivacyException}): nothing is embedded.
     */
    static List<String> maskedForEmbedding(String content, List<String> chunks) {
        AnonymisationMap map = NoticeAnonymiser.anonymise(content).map();
        KnownIdentifiers found = new KnownIdentifiers();
        for (AnonymisationMap.Entry e : map.entries()) found.add(e.kind(), e.value());
        PromptPrivacyGuard guard = PromptPrivacyGuard.of(map, found);
        List<String> out = new ArrayList<>(chunks.size());
        for (String chunk : chunks) {
            String masked = found.anonymise(chunk).text();
            String kind = guard.violation(masked);
            if (kind != null) throw new PrivacyGuardedLlmProvider.PromptPrivacyException(kind);
            out.add(masked);
        }
        return out;
    }

    /**
     * Indexes a document of the matter ({@code documents} row {@code documentId}). A database error is logged and
     * skipped (the chunks stay searchable in memory).
     */
    public List<EvidenceChunk> indexEvidenceDocument(
            UUID tenantId,
            UUID matterId,
            UUID documentId,
            String filename,
            String content,
            String documentType) {
        return index(tenantId, matterId, documentId, null, filename, content, documentType, false);
    }

    /**
     * Indexes an uploaded notice that was routed to {@code matterId}. The notice lives in {@code documents_inbox}, not
     * in {@code documents}, so the chunks carry the inbox row in {@code source_inbox_id} and no {@code document_id}
     * (V35). A database error is thrown, not swallowed: the caller runs this in its own transaction after routing has
     * committed, and must see the failure (a failed statement aborts the whole Postgres transaction).
     */
    public List<EvidenceChunk> indexInboxNotice(
            UUID tenantId,
            UUID matterId,
            UUID inboxId,
            String filename,
            String content,
            String documentType) {
        return index(tenantId, matterId, null, inboxId, filename, content, documentType, true);
    }

    private List<EvidenceChunk> index(UUID tenantId, UUID matterId, UUID documentId, UUID sourceInboxId,
                                      String filename, String content, String documentType, boolean throwOnDbError) {

        if (content == null || content.isBlank()) {
            return List.of();
        }

        List<String> chunks = embeddingService.chunkText(content, 500, 50);
        // the embedding model sees each chunk anonymised; the stored chunk text keeps the real values
        List<List<Double>> vectors = embeddingProvider.embedDocuments(maskedForEmbedding(content, chunks));
        List<EvidenceChunk> created = new ArrayList<>();

        for (int i = 0; i < chunks.size(); i++) {
            String chunkText = chunks.get(i);
            List<Double> vector = vectors.get(i);

            EvidenceChunk chunk = new EvidenceChunk(
                    UUID.randomUUID(), tenantId, matterId, documentId != null ? documentId : sourceInboxId,
                    documentType, filename, i, chunkText,
                    embeddingService.estimateTokens(chunkText),
                    vector, OffsetDateTime.now(), null
            );
            created.add(chunk);

            if (jdbc != null) {
                try {
                    String vecStr = vector != null ? "[" + String.join(",", vector.stream().map(Object::toString).toList()) + "]" : null;
                    jdbc.update(
                            """
                            INSERT INTO evidence_chunks (
                                chunk_id, tenant_id, matter_id, document_id, source_inbox_id, document_type,
                                filename, chunk_index, content, token_count, embedding
                            ) VALUES (
                                :chunk_id, :tenant_id, :matter_id, :document_id, :source_inbox_id, :document_type,
                                :filename, :chunk_index, :content, :token_count, :embedding::vector
                            )
                            """,
                            new MapSqlParameterSource()
                                    .addValue("chunk_id", chunk.chunkId())
                                    .addValue("tenant_id", tenantId)
                                    .addValue("matter_id", matterId)
                                    .addValue("document_id", documentId)
                                    .addValue("source_inbox_id", sourceInboxId)
                                    .addValue("document_type", documentType)
                                    .addValue("filename", filename)
                                    .addValue("chunk_index", i)
                                    .addValue("content", chunkText)
                                    .addValue("token_count", chunk.tokenCount())
                                    .addValue("embedding", vecStr)
                    );
                } catch (RuntimeException e) {
                    if (throwOnDbError) throw e;
                    log.debug("Database evidence chunk insert skipped or deferred: {}", e.getMessage());
                }
            }
        }
        IN_MEMORY_EVIDENCE_STORE.addAll(created);
        return created;
    }

    public LegalChunk indexLegalChunk(
            String actOrCircular,
            String sectionOrPara,
            String title,
            String content) {
        return indexLegalChunk(actOrCircular, sectionOrPara, title, content, content);
    }

    public LegalChunk indexLegalChunk(
            String actOrCircular,
            String sectionOrPara,
            String title,
            String content,
            String embeddingText) {

        if (content == null || content.isBlank()) {
            return null;
        }

        String textToEmbed = (embeddingText != null && !embeddingText.isBlank()) ? embeddingText : content;
        List<Double> vector = embeddingProvider.embedQuery(textToEmbed);
        OffsetDateTime now = OffsetDateTime.now();
        int ttlDays = properties.getDrafting() != null ? properties.getDrafting().getChunkTtlDays() : 365;
        OffsetDateTime expiresAt = isExemptFromExpiry(actOrCircular) ? null : now.plusDays(ttlDays);

        LegalChunk chunk = new LegalChunk(
                UUID.randomUUID(), actOrCircular, sectionOrPara, title,
                0, content, embeddingService.estimateTokens(content),
                vector, now, null, now, null, expiresAt
        );
        IN_MEMORY_LEGAL_STORE.add(chunk);

        if (jdbc != null) {
            try {
                String vecStr = vector != null ? "[" + String.join(",", vector.stream().map(Object::toString).toList()) + "]" : null;
                jdbc.update(
                        """
                        INSERT INTO legal_chunks (
                            chunk_id, act_or_circular, section_or_para, title,
                            chunk_index, content, token_count, embedding, saved_at, expires_at
                        ) VALUES (
                            :chunk_id, :act_or_circular, :section_or_para, :title,
                            :chunk_index, :content, :token_count, :embedding::vector, :saved_at, :expires_at
                        )
                        """,
                        new MapSqlParameterSource()
                                .addValue("chunk_id", chunk.chunkId())
                                .addValue("act_or_circular", actOrCircular)
                                .addValue("section_or_para", sectionOrPara)
                                .addValue("title", title)
                                .addValue("chunk_index", 0)
                                .addValue("content", content)
                                .addValue("token_count", chunk.tokenCount())
                                .addValue("embedding", vecStr)
                                .addValue("saved_at", chunk.savedAt())
                                .addValue("expires_at", chunk.expiresAt())
                );
            } catch (Exception e) {
                log.debug("Database legal chunk insert skipped or deferred: {}", e.getMessage());
            }
        }
        return chunk;
    }

    private boolean isExemptFromExpiry(String actOrCircular) {
        if (actOrCircular == null) return false;
        String lower = actOrCircular.toLowerCase();
        return lower.contains("act") || lower.contains("rules") || lower.contains("court") 
                || lower.contains("tribunal") || "GST_CORPUS".equalsIgnoreCase(actOrCircular);
    }

    public List<EvidenceChunk> searchEvidence(UUID matterId, String query, int topK) {
        if (query == null || query.isBlank()) {
            return List.of();
        }

        List<Double> qvec = embeddingProvider.embedQuery(query);

        if (jdbc != null) {
            try {
                String vecStr = "[" + String.join(",", qvec.stream().map(Object::toString).toList()) + "]";
                List<EvidenceChunk> dbResults = jdbc.query(
                        """
                        SELECT chunk_id, tenant_id, matter_id, document_id, document_type,
                               filename, chunk_index, content, token_count,
                               1 - (embedding <=> :qvec::vector) AS similarity_score
                        FROM evidence_chunks
                        WHERE (:matter_id IS NULL OR matter_id = :matter_id)
                        ORDER BY embedding <=> :qvec::vector ASC
                        LIMIT :top_k
                        """,
                        new MapSqlParameterSource()
                                .addValue("qvec", vecStr)
                                .addValue("matter_id", matterId)
                                .addValue("top_k", topK),
                        (rs, rowNum) -> new EvidenceChunk(
                                UUID.fromString(rs.getString("chunk_id")),
                                rs.getString("tenant_id") != null ? UUID.fromString(rs.getString("tenant_id")) : null,
                                rs.getString("matter_id") != null ? UUID.fromString(rs.getString("matter_id")) : null,
                                rs.getString("document_id") != null ? UUID.fromString(rs.getString("document_id")) : null,
                                rs.getString("document_type"),
                                rs.getString("filename"),
                                rs.getInt("chunk_index"),
                                rs.getString("content"),
                                rs.getInt("token_count"),
                                null,
                                null,
                                rs.getDouble("similarity_score")
                        )
                );
                if (!dbResults.isEmpty()) {
                    return dbResults;
                }
            } catch (Exception e) {
                log.debug("Database evidence search skipped or deferred: {}", e.getMessage());
            }
        }

        List<EvidenceChunk> candidates = IN_MEMORY_EVIDENCE_STORE.stream()
                .filter(c -> matterId == null || Objects.equals(c.matterId(), matterId))
                .toList();

        List<EvidenceChunk> scored = new ArrayList<>();
        for (EvidenceChunk c : candidates) {
            if (c.embedding() != null) {
                double score = cosineSimilarity(qvec, c.embedding());
                scored.add(c.withSimilarityScore(Math.round(score * 10000.0) / 10000.0));
            }
        }
        scored.sort((a, b) -> Double.compare(b.similarityScore(), a.similarityScore()));
        return scored.stream().limit(topK).toList();
    }

    public List<LegalChunk> searchLegal(String query, int topK) {
        if (query == null || query.isBlank()) {
            return List.of();
        }

        List<Double> qvec = embeddingProvider.embedQuery(query);
        boolean excludeExpired = properties.getDrafting() != null 
                && "EXCLUDE".equalsIgnoreCase(properties.getDrafting().getExpiredChunkPolicy());

        if (jdbc != null) {
            try {
                String vecStr = "[" + String.join(",", qvec.stream().map(Object::toString).toList()) + "]";
                List<LegalChunk> dbResults = jdbc.query(
                        """
                        SELECT chunk_id, act_or_circular, section_or_para, title,
                               chunk_index, content, token_count, created_at, saved_at, effective_date, expires_at,
                               1 - (embedding <=> :qvec::vector) AS similarity_score
                        FROM legal_chunks
                        WHERE (:exclude_expired = FALSE OR expires_at IS NULL OR expires_at > NOW())
                        ORDER BY embedding <=> :qvec::vector ASC
                        LIMIT :top_k
                        """,
                        new MapSqlParameterSource()
                                .addValue("qvec", vecStr)
                                .addValue("top_k", topK)
                                .addValue("exclude_expired", excludeExpired),
                        (rs, rowNum) -> {
                            java.sql.Timestamp createdTs = rs.getTimestamp("created_at");
                            java.sql.Timestamp savedTs = rs.getTimestamp("saved_at");
                            java.sql.Timestamp effTs = rs.getTimestamp("effective_date");
                            java.sql.Timestamp expTs = rs.getTimestamp("expires_at");
                            java.time.OffsetDateTime createdAt = createdTs != null ? createdTs.toInstant().atOffset(java.time.ZoneOffset.UTC) : null;
                            java.time.OffsetDateTime savedAt = savedTs != null ? savedTs.toInstant().atOffset(java.time.ZoneOffset.UTC) : createdAt;
                            java.time.OffsetDateTime effectiveDate = effTs != null ? effTs.toInstant().atOffset(java.time.ZoneOffset.UTC) : null;
                            java.time.OffsetDateTime expiresAt = expTs != null ? expTs.toInstant().atOffset(java.time.ZoneOffset.UTC) : null;

                            return new LegalChunk(
                                    UUID.fromString(rs.getString("chunk_id")),
                                    rs.getString("act_or_circular"),
                                    rs.getString("section_or_para"),
                                    rs.getString("title"),
                                    rs.getInt("chunk_index"),
                                    rs.getString("content"),
                                    rs.getInt("token_count"),
                                    null,
                                    createdAt,
                                    rs.getDouble("similarity_score"),
                                    savedAt,
                                    effectiveDate,
                                    expiresAt
                            );
                        }
                );
                if (!dbResults.isEmpty()) {
                    return dbResults;
                }
            } catch (Exception e) {
                log.debug("Database legal search skipped or deferred: {}", e.getMessage());
            }
        }

        List<LegalChunk> scored = new ArrayList<>();
        for (LegalChunk c : IN_MEMORY_LEGAL_STORE) {
            if (excludeExpired && c.isExpired()) {
                continue;
            }
            if (c.embedding() != null) {
                double score = cosineSimilarity(qvec, c.embedding());
                scored.add(c.withSimilarityScore(Math.round(score * 10000.0) / 10000.0));
            }
        }
        scored.sort((a, b) -> Double.compare(b.similarityScore(), a.similarityScore()));
        return scored.stream().limit(topK).toList();
    }

    public RagContextBundle getRagContext(UUID matterId, String query, int topEvidence, int topLegal) {
        List<EvidenceChunk> evChunks = searchEvidence(matterId, query, topEvidence);
        List<LegalChunk> legChunks = searchLegal(query, topLegal);

        int totalTokens = evChunks.stream().mapToInt(EvidenceChunk::tokenCount).sum() +
                legChunks.stream().mapToInt(LegalChunk::tokenCount).sum();

        return new RagContextBundle(evChunks, legChunks, totalTokens);
    }

    public ConfidenceAssessment evaluateCascadeConfidence(RagContextBundle ragContext) {
        if (ragContext == null) {
            return new ConfidenceAssessment(0.0, false, "NOVEL_CASE", null);
        }

        double maxScore = 0.0;
        for (LegalChunk c : ragContext.legalChunks()) {
            if (c.similarityScore() != null && c.similarityScore() > maxScore) {
                maxScore = c.similarityScore();
            }
        }
        for (EvidenceChunk c : ragContext.evidenceChunks()) {
            if (c.similarityScore() != null && c.similarityScore() > maxScore) {
                maxScore = c.similarityScore();
            }
        }

        double roundedScore = Math.round(maxScore * 10000.0) / 10000.0;

        if (maxScore >= 0.90) {
            return new ConfidenceAssessment(roundedScore, true, "EXACT_MATCH", GOLD_STANDARD_GSTR2A_TEMPLATE);
        } else if (maxScore >= 0.70) {
            return new ConfidenceAssessment(roundedScore, true, "HYBRID_MATCH", GOLD_STANDARD_GSTR2A_TEMPLATE);
        } else {
            return new ConfidenceAssessment(roundedScore, false, "NOVEL_CASE", null);
        }
    }

    /**
     * Post-Drafting Auto-Caching for Case 3: Partial Match (Known + New Issue).
     * Caches the newly discovered legal issue chunk into RAG legal_chunks for future cases.
     */
    public LegalChunk saveNewChunk(String noticeIssue, String chunkContent) {
        return saveNewChunk(noticeIssue, "", chunkContent);
    }

    public LegalChunk saveNewChunk(String noticeIssue, String issueDescription, String chunkContent) {
        log.info("Auto-caching newly discovered issue chunk into RAG legal_chunks: {}", noticeIssue);
        String embeddingText = (noticeIssue != null ? noticeIssue : "") +
                (issueDescription != null && !issueDescription.isBlank() ? " " + issueDescription : "");
        return indexLegalChunk(
                "PARTIAL_NEW_CHUNK",
                "Extracted Chunk (" + (noticeIssue != null ? noticeIssue : "New Legal Ground") + ")",
                "Legal Ground Precedent - " + noticeIssue,
                chunkContent,
                embeddingText
        );
    }

    /**
     * Post-Drafting Auto-Caching for Scenario 2: Novel cases (< 70% score).
     * Caches the newly generated draft into RAG legal_chunks for future cases.
     */
    public LegalChunk cacheNovelDraft(String noticeIssue, String draftTitle, String draftContent) {
        log.info("Auto-caching novel draft output into RAG legal_chunks: {}", draftTitle);
        return indexLegalChunk(
                "NOVEL_CACHED",
                "Cached Reply (" + (noticeIssue != null ? noticeIssue : "General Issue") + ")",
                draftTitle,
                draftContent
        );
    }

    public static void clearInMemoryStores() {
        IN_MEMORY_EVIDENCE_STORE.clear();
        IN_MEMORY_LEGAL_STORE.clear();
    }

    private double cosineSimilarity(List<Double> vecA, List<Double> vecB) {
        if (vecA == null || vecB == null || vecA.size() != vecB.size()) {
            return 0.0;
        }
        double dot = 0.0, normA = 0.0, normB = 0.0;
        for (int i = 0; i < vecA.size(); i++) {
            double a = vecA.get(i);
            double b = vecB.get(i);
            dot += a * b;
            normA += a * a;
            normB += b * b;
        }
        if (normA == 0.0 || normB == 0.0) return 0.0;
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }
}
