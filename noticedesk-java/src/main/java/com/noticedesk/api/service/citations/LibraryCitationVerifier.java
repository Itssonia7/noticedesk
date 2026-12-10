package com.noticedesk.api.service.citations;

import com.noticedesk.api.agent.CitationVerificationAgent;
import com.noticedesk.api.agent.CitationVerificationAgent.CaseCheck;
import com.noticedesk.api.agent.IndianKanoonFatalException;
import com.noticedesk.api.agent.IndianKanoonClient.IkDoc;
import com.noticedesk.api.agent.PartialDraftingAgent.RawAiCitation;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The one-time IndianKanoon check of the library's unchecked CASE-LAW citations. It runs only when an admin calls
 * {@code POST /v1/library/citations/verify}: never on startup, on seed load or during a draft.
 *
 * <ul>
 *   <li>Dry run ({@code maxSearches} 0, the default, or {@code dryRun}): nothing is searched or written; the report gives
 *       the distinct case citations to check, the searches that would take (one to three each: the query ladder of
 *       {@link CitationVerificationAgent#searchLadder}) and the cost at the configured price per search.</li>
 *   <li>Real run: distinct normalised keys are checked in order while the next key's whole ladder still fits in
 *       {@code maxSearches} (a hard maximum per invocation); each key's result is stored on every unchecked record of the
 *       key right after its search, so the job is resumable and a key is never searched twice (a stored result is
 *       copied instead; a key whose search ended in an API error is not searched again by this job — a partner records
 *       it manually). Advance rulings are not searched (IndianKanoon coverage not established): a partner verifies them.</li>
 *   <li>HTTP 401 / 403 / 429 stop the run; what was stored stays.</li>
 * </ul>
 */
@Service
@Slf4j
public class LibraryCitationVerifier {

    private final LibraryCitationService library;
    private final CitationVerificationAgent agent;
    private final AppProperties properties;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public LibraryCitationVerifier(LibraryCitationService library, CitationVerificationAgent agent, AppProperties properties) {
        this.library = library;
        this.agent = agent;
        this.properties = properties;
    }

    /** One distinct case citation that needs a search: its key, the records and the query ladder. */
    record Pending(String key, String text, List<LibraryCitation> records, List<String> ladder) {}

    /** The work an invocation sees: keys to search, keys whose result can be copied, keys tried before. */
    record Plan(List<Pending> toSearch, Map<String, LibraryCitation> copyable, Map<String, List<LibraryCitation>> copyTargets,
                List<String> attemptedBefore, int advanceRulings) {}

    /** The configured INR price of one IndianKanoon search. */
    BigDecimal pricePerSearch() {
        double p = properties != null && properties.getCitation() != null && properties.getCitation().getIndiankanoon() != null
                ? properties.getCitation().getIndiankanoon().getCostInrPerSearch() : 0.0;
        return BigDecimal.valueOf(p).setScale(2, RoundingMode.HALF_UP);
    }

    Plan plan() {
        LibraryCitationStore store = library.store();
        Map<String, List<LibraryCitation>> byKey = new LinkedHashMap<>();
        for (LibraryCitation c : store.list(LibraryCitation.UNCHECKED, ReferenceClass.CASE_LAW.code(), null, false)) {
            byKey.computeIfAbsent(c.normalisedKey(), k -> new ArrayList<>()).add(c);
        }
        List<Pending> toSearch = new ArrayList<>();
        Map<String, LibraryCitation> copyable = new LinkedHashMap<>();
        Map<String, List<LibraryCitation>> copyTargets = new LinkedHashMap<>();
        List<String> attempted = new ArrayList<>();
        boolean filters = properties != null && properties.getCitation().getIndiankanoon().isSearchFilters();
        for (Map.Entry<String, List<LibraryCitation>> e : byKey.entrySet()) {
            LibraryCitation stored = library.storedResult(e.getKey());
            if (stored != null) {
                copyable.put(e.getKey(), stored);
                copyTargets.put(e.getKey(), e.getValue());
                continue;
            }
            boolean triedBefore = store.byKey(e.getKey()).stream().anyMatch(c -> c.searchAttempts() > 0);
            if (triedBefore) {
                attempted.add(e.getValue().get(0).citationText());
                continue;
            }
            String text = ReferenceClassifier.classify(e.getValue().get(0).citationText()).text();
            CaseCitation parsed = CaseCitation.parse(text);
            toSearch.add(new Pending(e.getKey(), text, e.getValue(),
                    CitationVerificationAgent.searchLadder(text, parsed.court(), parsed.year(), filters)));
        }
        int rulings = store.list(LibraryCitation.UNCHECKED, ReferenceClass.ADVANCE_RULING.code(), null, false).size();
        return new Plan(toSearch, copyable, copyTargets, attempted, rulings);
    }

    /**
     * Runs the check (or the dry run). {@code maxSearches} &lt;= 0 or {@code dryRun} = dry run.
     *
     * @throws AppException 409 when a run is already going, 422 when a real run has no IndianKanoon token
     */
    public Map<String, Object> run(int maxSearches, boolean dryRun) {
        if (!running.compareAndSet(false, true)) {
            throw new AppException("a citation verification run is already going", "conflict", 409, Map.of());
        }
        try {
            return dryRun || maxSearches <= 0 ? dryRun(maxSearches) : realRun(maxSearches);
        } finally {
            running.set(false);
        }
    }

    private Map<String, Object> dryRun(int maxSearches) {
        Plan plan = plan();
        int min = plan.toSearch().size();
        int max = plan.toSearch().stream().mapToInt(p -> p.ladder().size()).sum();
        BigDecimal price = pricePerSearch();
        Map<String, Object> out = header(true, maxSearches, plan, price);
        out.put("searches_needed_min", min);
        out.put("searches_needed_max", max);
        out.put("cost_inr_min", price.multiply(BigDecimal.valueOf(min)));
        out.put("cost_inr_max", price.multiply(BigDecimal.valueOf(max)));
        List<Map<String, Object>> list = new ArrayList<>();
        for (Pending p : plan.toSearch()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("citation", p.records().get(0).citationText());
            m.put("records", p.records().size());
            m.put("queries", p.ladder());
            list.add(m);
        }
        out.put("to_search", list);
        out.put("searches_made", 0);
        out.put("cost_inr", BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP));
        return out;
    }

    private Map<String, Object> realRun(int maxSearches) {
        String token = agent.indianKanoonToken();
        if (token == null) {
            throw new AppException("INDIANKANOON_API_TOKEN is not set: nothing was searched", "validation_error", 422, Map.of());
        }
        Plan plan = plan();
        BigDecimal price = pricePerSearch();
        Map<String, Object> out = header(false, maxSearches, plan, price);
        LibraryCitationStore store = library.store();
        OffsetDateTime now = library.now();

        // keys already checked elsewhere: their result is copied, no search
        int copied = 0;
        for (Map.Entry<String, LibraryCitation> e : plan.copyable().entrySet()) {
            for (LibraryCitation c : plan.copyTargets().get(e.getKey())) {
                store.update(c.withResultOf(e.getValue(), now));
                copied++;
            }
        }

        int[] calls = {0};
        Map<String, Integer> results = new LinkedHashMap<>();
        for (String s : List.of(LibraryCitation.VERIFIED, LibraryCitation.PARTIAL, LibraryCitation.NOT_FOUND, "error")) results.put(s, 0);
        int checked = 0;
        String stopped = null;
        List<Map<String, Object>> done = new ArrayList<>();
        int remaining = 0;
        for (Pending p : plan.toSearch()) {
            if (stopped != null || calls[0] + p.ladder().size() > maxSearches) {
                if (stopped == null) stopped = "maximum of " + maxSearches + " search(es) reached";
                remaining++;
                continue;
            }
            CaseCheck check;
            int before = calls[0];
            try {
                check = agent.checkCaseCitation(new RawAiCitation(p.text(), null, null, null, "library"), token, maxSearches, calls,
                        null, null);
            } catch (IndianKanoonFatalException e) {
                stopped = "IndianKanoon refused the search (HTTP " + e.status() + "); run stopped";
                remaining++;
                continue;
            }
            int searches = calls[0] - before;
            String status = switch (check.result().status()) {
                case CitationVerificationAgent.VERIFIED -> LibraryCitation.VERIFIED;
                case CitationVerificationAgent.VERIFIED_PARTIAL -> LibraryCitation.PARTIAL;
                case CitationVerificationAgent.NOT_FOUND -> LibraryCitation.NOT_FOUND;
                default -> null;   // NOT_CHECKED: an API error
            };
            OffsetDateTime at = library.now();
            for (LibraryCitation c : p.records()) {
                IkDoc m = check.match();
                store.update(status == null
                        ? c.withFailedAttempt(check.result().details(), searches, at)
                        : c.withSearchResult(status, m != null ? m.title() : null, m != null ? m.docSource() : null,
                                m != null ? m.publishDate() : null, check.result().sourceUrl(), m != null ? m.docId() : null,
                                check.result().details(), searches, at));
            }
            results.merge(status == null ? "error" : status, 1, Integer::sum);
            checked++;
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("citation", p.records().get(0).citationText());
            d.put("status", status == null ? "unchecked (API error)" : status);
            d.put("searches", searches);
            d.put("detail", check.result().details());
            done.add(d);
        }
        out.put("copied_from_stored_results", copied);
        out.put("checked", checked);
        out.put("results", results);
        out.put("searches_made", calls[0]);
        out.put("cost_inr", price.multiply(BigDecimal.valueOf(calls[0])));
        out.put("remaining", remaining);
        if (stopped != null) out.put("stopped_reason", stopped);
        out.put("done", done);
        log.info("citation library verification: {} key(s) checked, {} search(es), {} remaining{}", checked, calls[0], remaining,
                stopped != null ? " (" + stopped + ")" : "");
        return out;
    }

    private static Map<String, Object> header(boolean dry, int maxSearches, Plan plan, BigDecimal price) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dry_run", dry);
        out.put("max_searches", Math.max(0, maxSearches));
        out.put("price_inr_per_search", price);
        out.put("distinct_case_citations_to_search", plan.toSearch().size());
        out.put("case_citations_with_stored_result", plan.copyable().size());
        out.put("case_citations_tried_before_with_api_error", plan.attemptedBefore().size());
        out.put("advance_rulings_for_partner", plan.advanceRulings());
        return out;
    }
}
