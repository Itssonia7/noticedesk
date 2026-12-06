package com.noticedesk.api.service.rag;

import com.noticedesk.api.model.rag.EvidenceChunk;
import com.noticedesk.api.service.embedding.EmbeddingProvider;
import com.noticedesk.api.service.embedding.EmbeddingService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Evidence indexing (the inbox worker, for documents that came in through the website upload or e-mail intake)
 * embeds anonymised chunks; the stored chunk text keeps the real values. Synthetic notice; the embedding client is a
 * recording fake.
 */
class EvidenceEmbeddingPrivacyTest {

    static final String GSTIN = "27ZZZZZ9999Z1Z9";
    static final String PAN = "ZZZZZ9999Z";
    static final String OFFICER = "Suresh Narayan Iyer";

    static final List<String> SEEDED = List.of("zeta alloys", GSTIN, PAN, OFFICER, "plot no. 12", "midc industrial");

    @AfterEach
    void clear() {
        RagStoreService.clearInMemoryStores();
    }

    static String notice() {
        StringBuilder sb = new StringBuilder(String.join("\n", List.of(
                "FORM GST DRC-01",
                "To,",
                "M/s ZETA ALLOYS PRIVATE LIMITED",
                "Plot No. 12, MIDC Industrial Area, Andheri (East),",
                "Mumbai, Maharashtra - 400093",
                "GSTIN: " + GSTIN,
                "PAN: " + PAN,
                "Sub: Show cause notice under Section 73 for FY 2019-20")));
        sb.append('\n');
        for (int i = 1; sb.length() < 6_000; i++) {
            sb.append(i).append(". M/s ZETA ALLOYS PRIVATE LIMITED (GSTIN ").append(GSTIN)
              .append(") availed ITC on hire charges which is proposed to be denied under Section 17(5) of the Act\n");
        }
        sb.append("(").append(OFFICER).append(")\nAssistant Commissioner of State Tax\n");
        return sb.toString();
    }

    static final class Recording implements EmbeddingProvider {
        final List<String> sent = new ArrayList<>();

        public List<Double> embedQuery(String text) {
            sent.add(text);
            return List.of(1.0, 0.0);
        }

        public List<List<Double>> embedDocuments(List<String> texts) {
            sent.addAll(texts);
            List<List<Double>> out = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) out.add(List.of(1.0, 0.0));
            return out;
        }
    }

    @Test
    void theEmbeddingModelSeesNoSeededIdentifierAndTheStoredChunksAreReal() {
        Recording embed = new Recording();
        RagStoreService rag = new RagStoreService(null, new EmbeddingService(), embed);

        List<EvidenceChunk> chunks = rag.indexEvidenceDocument(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "notice.pdf", notice(), "DRC-01");

        assertTrue(chunks.size() > 1, "several chunks: " + chunks.size());
        assertEquals(chunks.size(), embed.sent.size());
        for (String s : embed.sent) {
            String lower = s.toLowerCase(Locale.ROOT);
            for (String v : SEEDED) assertFalse(lower.contains(v.toLowerCase(Locale.ROOT)), "embedded text holds " + v);
        }
        assertTrue(embed.sent.get(0).contains("Section 73"), "facts are embedded");
        assertTrue(chunks.get(0).content().contains(GSTIN), "the stored chunk keeps the real values");
    }

    /** A value the document pass found is masked in a chunk that has none of its layout context. */
    @Test
    void aValueFoundInTheDocumentIsMaskedInAChunkWithoutItsContext() {
        String content = "To,\nM/s ZETA ALLOYS PRIVATE LIMITED\nGSTIN: " + GSTIN + "\nThe matter is listed.";
        List<String> masked = RagStoreService.maskedForEmbedding(content, List.of("zeta alloys private limited replied late"));
        assertFalse(masked.get(0).toLowerCase(Locale.ROOT).contains("zeta"), masked.get(0));
        assertTrue(masked.get(0).endsWith("replied late"), masked.get(0));
    }
}
