package com.noticedesk.api.controller;

import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.exception.ForbiddenException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.citations.LibraryCitation;
import com.noticedesk.api.service.citations.LibraryCitationService;
import com.noticedesk.api.service.citations.LibraryCitationVerifier;
import com.noticedesk.api.service.citations.ReferenceClass;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The citation library of the firm's reply templates, for the firm's admins only (managing partner / partner):
 * <ul>
 *   <li>{@code GET /v1/library/citations?status=&class=&card=&include_retired=}: the records;</li>
 *   <li>{@code POST /v1/library/citations/sync}: list the stored templates' citations (no search, no cost);</li>
 *   <li>{@code POST /v1/library/citations/verify} {@code {"max_searches": n, "dry_run": bool}}: the one-time IndianKanoon
 *       check of unchecked case law; {@code max_searches} 0 (the default) or {@code dry_run} true reports the searches and
 *       cost without searching;</li>
 *   <li>{@code POST /v1/library/citations/{id}/manual} {@code {"status": "verified_manually"|"not_found", "source", "note"}}:
 *       a partner's manual verification (source and note required) or confirmation that it cannot be found (note).</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/v1/library/citations")
@RequiredArgsConstructor
public class LibraryCitationController {

    /** Hard ceiling of searches one request may ask for (each search is a paid IndianKanoon call). */
    static final int MAX_SEARCHES_PER_REQUEST = 1000;

    private final LibraryCitationService library;
    private final LibraryCitationVerifier verifier;

    private static AuthClaims admin() {
        AuthClaims c = TenantContextHolder.get();
        if (c == null || !c.isAdmin()) throw new ForbiddenException("only a firm admin can manage the citation library");
        return c;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(name = "status", required = false) String status,
                                    @RequestParam(name = "class", required = false) String refClass,
                                    @RequestParam(name = "card", required = false) String card,
                                    @RequestParam(name = "include_retired", required = false, defaultValue = "false") boolean includeRetired) {
        admin();
        if (status != null && !status.isBlank() && !LibraryCitation.STATUSES.contains(status.trim())) {
            throw new AppValidationException("status must be one of " + LibraryCitation.STATUSES);
        }
        if (refClass != null && !refClass.isBlank() && ReferenceClass.ofCode(refClass) == ReferenceClass.OTHER
                && !"other".equalsIgnoreCase(refClass.trim())) {
            throw new AppValidationException("class must be a reference class such as case_law or advance_ruling");
        }
        List<LibraryCitation> rows = library.store().list(status, refClass, card, includeRetired);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", rows.size());
        out.put("citations", rows.stream().map(LibraryCitation::toMap).toList());
        return out;
    }

    @PostMapping("/sync")
    public Map<String, Object> sync() {
        AuthClaims a = admin();
        log.info("citation library: sync by admin={}", a.userId());
        return library.sync().toMap();
    }

    @PostMapping("/verify")
    public Map<String, Object> verify(@RequestBody(required = false) Map<String, Object> body) {
        AuthClaims a = admin();
        Map<String, Object> b = body != null ? body : Map.of();
        int max = intOf(b.get("max_searches"));
        if (max < 0 || max > MAX_SEARCHES_PER_REQUEST) {
            throw new AppValidationException("max_searches must be between 0 and " + MAX_SEARCHES_PER_REQUEST);
        }
        boolean dry = Boolean.TRUE.equals(b.get("dry_run")) || "true".equalsIgnoreCase(String.valueOf(b.get("dry_run"))) || max == 0;
        log.info("citation library: verify by admin={} max_searches={} dry_run={}", a.userId(), max, dry);
        return verifier.run(max, dry);
    }

    @PostMapping("/{id}/manual")
    public Map<String, Object> manual(@PathVariable UUID id, @RequestBody Map<String, Object> body) {
        AuthClaims a = admin();
        Map<String, Object> b = body != null ? body : Map.of();
        List<LibraryCitation> changed = library.recordManual(id, str(b.get("status")), str(b.get("source")), str(b.get("note")), a.userId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("updated", changed.size());
        out.put("citations", changed.stream().map(LibraryCitation::toMap).toList());
        return out;
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    private static int intOf(Object o) {
        if (o == null) return 0;
        if (o instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(o.toString().trim());
        } catch (NumberFormatException e) {
            throw new AppValidationException("max_searches must be a whole number");
        }
    }
}
