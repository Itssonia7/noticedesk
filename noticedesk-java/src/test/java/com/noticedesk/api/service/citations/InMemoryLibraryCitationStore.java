package com.noticedesk.api.service.citations;

import com.noticedesk.api.model.matching.ReplyTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** {@link LibraryCitationStore} in memory for tests (same uniqueness rule as V38: template, version, key). */
public class InMemoryLibraryCitationStore implements LibraryCitationStore {

    public final Map<UUID, LibraryCitation> rows = new LinkedHashMap<>();
    public final List<ReplyTemplate> templates = new ArrayList<>();
    public int inserts;
    public int updates;

    @Override
    public List<LibraryCitation> list(String status, String refClass, String cardId, boolean includeRetired) {
        return rows.values().stream()
                .filter(c -> status == null || status.equals(c.status()))
                .filter(c -> refClass == null || refClass.equals(c.refClass()))
                .filter(c -> cardId == null || cardId.equals(c.cardId()))
                .filter(c -> includeRetired || !c.retired())
                .sorted(Comparator.comparing(LibraryCitation::cardId).thenComparing(LibraryCitation::templateId)
                        .thenComparing(LibraryCitation::templateVersion).thenComparing(LibraryCitation::citationText))
                .toList();
    }

    @Override
    public List<LibraryCitation> forTemplate(String templateId, int version) {
        return rows.values().stream().filter(c -> c.templateId().equals(templateId) && c.templateVersion() == version).toList();
    }

    @Override
    public List<LibraryCitation> byKey(String normalisedKey) {
        return rows.values().stream().filter(c -> c.normalisedKey().equals(normalisedKey)).toList();
    }

    @Override
    public Optional<LibraryCitation> byId(UUID citationId) {
        return Optional.ofNullable(rows.get(citationId));
    }

    @Override
    public void insert(LibraryCitation c) {
        for (LibraryCitation r : rows.values()) {
            if (r.templateId().equals(c.templateId()) && r.templateVersion() == c.templateVersion()
                    && r.normalisedKey().equals(c.normalisedKey())) {
                throw new IllegalStateException("duplicate key (template, version, normalised_key)");
            }
        }
        if (LibraryCitation.VERIFIED_MANUALLY.equals(c.status()) && (c.manualSource() == null || c.manualNote() == null)) {
            throw new IllegalStateException("library_citations_manual_source");
        }
        rows.put(c.citationId(), c);
        inserts++;
    }

    @Override
    public void update(LibraryCitation c) {
        if (!rows.containsKey(c.citationId())) throw new IllegalStateException("no row " + c.citationId());
        if (LibraryCitation.VERIFIED_MANUALLY.equals(c.status()) && (c.manualSource() == null || c.manualNote() == null)) {
            throw new IllegalStateException("library_citations_manual_source");
        }
        rows.put(c.citationId(), c);
        updates++;
    }

    @Override
    public List<ReplyTemplate> templates() {
        return List.copyOf(templates);
    }
}
