package com.noticedesk.api.service.citations;

import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.model.matching.ReplyTemplate;
import com.noticedesk.api.service.citations.TemplateCitationExtractor.TemplateCitation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The citation library: one record per distinct citation of each reply template version ({@code library_citations}).
 * <ul>
 *   <li>{@link #sync}: lists every citation of every stored template and inserts a record for a new one (unchecked case
 *       law / advance ruling, or not_searchable), keeping the result of an earlier record of the same normalised key;
 *       records whose citation left the template (or whose template version is gone) are retired. No search, no cost.</li>
 *   <li>{@link #lookup}: what a draft run uses for a template citation: the stored record, else a result stored for the
 *       same key under another template version, else a new unchecked record (nothing is written).</li>
 *   <li>{@link #recordManual}: a partner's manual verification ({@code verified_manually}, source and note required) or
 *       confirmation ({@code not_found}, note required), applied to every live record of the same key.</li>
 * </ul>
 * The one-time IndianKanoon check of the unchecked case law is {@link LibraryCitationVerifier}.
 */
@Service
@Slf4j
public class LibraryCitationService {

    private final LibraryCitationStore store;
    private final Clock clock;

    @Autowired
    public LibraryCitationService(LibraryCitationStore store) {
        this(store, Clock.systemUTC());
    }

    public LibraryCitationService(LibraryCitationStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public LibraryCitationStore store() {
        return store;
    }

    public OffsetDateTime now() {
        return OffsetDateTime.now(clock);
    }

    /** Counts of one sync. */
    public record SyncReport(int templates, int added, int addedWithStoredResult, int kept, int restored, int retired) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("templates", templates);
            m.put("added", added);
            m.put("added_with_stored_result", addedWithStoredResult);
            m.put("kept", kept);
            m.put("restored", restored);
            m.put("retired", retired);
            return m;
        }
    }

    /** Syncs the library with every stored template ({@link LibraryCitationStore#templates}). */
    public SyncReport sync() {
        return sync(store.templates());
    }

    /** Syncs the library with {@code templates}; a template version not in the list has its records retired. */
    public synchronized SyncReport sync(List<ReplyTemplate> templates) {
        OffsetDateTime now = now();
        int added = 0, copied = 0, kept = 0, restored = 0, retired = 0;
        Set<String> live = new HashSet<>();
        for (ReplyTemplate t : templates != null ? templates : List.<ReplyTemplate>of()) {
            if (t == null || t.templateId() == null) continue;
            live.add(t.templateId() + "#" + t.version());
            Map<String, LibraryCitation> existing = new HashMap<>();
            for (LibraryCitation c : store.forTemplate(t.templateId(), t.version())) existing.put(c.normalisedKey(), c);
            Set<String> present = new HashSet<>();
            for (TemplateCitation tc : TemplateCitationExtractor.fromTemplate(t)) {
                present.add(tc.key());
                LibraryCitation rec = existing.get(tc.key());
                if (rec == null) {
                    LibraryCitation fresh = LibraryCitation.fresh(t.templateId(), t.version(), t.cardId(), tc.reference(), now);
                    LibraryCitation prior = LibraryCitation.UNCHECKED.equals(fresh.status()) ? storedResult(tc.key()) : null;
                    if (prior != null) {
                        fresh = fresh.withResultOf(prior, now);
                        copied++;
                    }
                    store.insert(fresh);
                    added++;
                } else if (rec.retired()) {
                    store.update(rec.withRetiredAt(null));
                    restored++;
                } else {
                    kept++;
                }
            }
            for (LibraryCitation rec : existing.values()) {
                if (!rec.retired() && !present.contains(rec.normalisedKey())) {
                    store.update(rec.withRetiredAt(now));
                    retired++;
                }
            }
        }
        // a template version no longer stored (or retired): its records are retired, results kept
        for (LibraryCitation rec : store.list(null, null, null, false)) {
            if (!live.contains(rec.templateId() + "#" + rec.templateVersion())) {
                store.update(rec.withRetiredAt(now));
                retired++;
            }
        }
        SyncReport r = new SyncReport(live.size(), added, copied, kept, restored, retired);
        log.info("citation library sync: {}", r);
        return r;
    }

    /**
     * The best stored result for a key, retired records included: a manual verification first, then a search result,
     * the latest first; null when the key was never checked.
     */
    LibraryCitation storedResult(String key) {
        return store.byKey(key).stream()
                .filter(c -> LibraryCitation.RESULTS.contains(c.status()))
                .min(Comparator.comparing((LibraryCitation c) -> LibraryCitation.VERIFIED_MANUALLY.equals(c.status()) ? 0 : 1)
                        .thenComparing(c -> c.checkedAt() != null ? c.checkedAt() : OffsetDateTime.MIN, Comparator.reverseOrder()))
                .orElse(null);
    }

    /**
     * The library record a draft run uses for one template citation: the template version's own live record, else a
     * result stored for the same key (another version), else a new record not written anywhere (unchecked case law /
     * advance ruling, or not_searchable). A store error reads as "no record" (the draft says "not yet verified").
     */
    public LibraryCitation lookup(TemplateCitation tc) {
        LibraryCitation fresh = LibraryCitation.fresh(tc.templateId(), tc.templateVersion(),
                tc.cardId() != null ? tc.cardId() : "", tc.reference(), now());
        try {
            for (LibraryCitation c : store.forTemplate(tc.templateId(), tc.templateVersion())) {
                if (c.normalisedKey().equals(tc.key()) && !c.retired()) return c;
            }
            if (!LibraryCitation.NOT_SEARCHABLE.equals(fresh.status())) {
                LibraryCitation prior = storedResult(tc.key());
                if (prior != null) return fresh.withResultOf(prior, prior.checkedAt());
            }
        } catch (RuntimeException e) {
            log.warn("citation library lookup failed ({}); template citation treated as not yet verified", e.getClass().getSimpleName());
        }
        return fresh;
    }

    /**
     * Records a partner's manual verification ({@code verified_manually}: {@code source} and {@code note} required) or
     * confirmation that the citation cannot be found ({@code not_found}: {@code note} required) on the record and on every
     * other live record with the same normalised key. Returns the records changed.
     */
    public synchronized List<LibraryCitation> recordManual(UUID citationId, String status, String source, String note, String by) {
        String st = status == null ? "" : status.trim().toLowerCase(java.util.Locale.ROOT);
        if (!LibraryCitation.VERIFIED_MANUALLY.equals(st) && !LibraryCitation.NOT_FOUND.equals(st)) {
            throw new AppValidationException("status must be verified_manually or not_found");
        }
        if (note == null || note.isBlank()) throw new AppValidationException("a note is required");
        if (LibraryCitation.VERIFIED_MANUALLY.equals(st) && (source == null || source.isBlank())) {
            throw new AppValidationException("a source is required for a manual verification");
        }
        if (note.length() > 4000 || (source != null && source.length() > 2000)) {
            throw new AppValidationException("source or note too long");
        }
        LibraryCitation target = store.byId(citationId).orElseThrow(() -> new NotFoundException("citation not found"));
        OffsetDateTime now = now();
        List<LibraryCitation> changed = new ArrayList<>();
        for (LibraryCitation c : store.byKey(target.normalisedKey())) {
            if (c.retired() && !c.citationId().equals(target.citationId())) continue;
            LibraryCitation updated = c.withManual(st, by, source != null ? source.trim() : null, note.trim(), now);
            store.update(updated);
            changed.add(updated);
        }
        log.info("citation library: manual {} by {} on {} record(s)", st, by, changed.size());
        return changed;
    }
}
