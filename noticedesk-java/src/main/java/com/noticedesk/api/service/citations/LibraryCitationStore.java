package com.noticedesk.api.service.citations;

import com.noticedesk.api.model.matching.ReplyTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Storage of the template citation records ({@code library_citations}) and the templates they are read from. */
public interface LibraryCitationStore {

    /** Records filtered by status, class and card (null = any); retired ones only when asked. Ordered by card, template, text. */
    List<LibraryCitation> list(String status, String refClass, String cardId, boolean includeRetired);

    /** Every record of one template version, retired ones included. */
    List<LibraryCitation> forTemplate(String templateId, int version);

    /** Every record with this normalised key, retired ones included. */
    List<LibraryCitation> byKey(String normalisedKey);

    Optional<LibraryCitation> byId(UUID citationId);

    void insert(LibraryCitation c);

    /** Writes every field of the record with this id. */
    void update(LibraryCitation c);

    /** The reply templates whose citations the library lists (every stored version that is not retired). */
    List<ReplyTemplate> templates();
}
