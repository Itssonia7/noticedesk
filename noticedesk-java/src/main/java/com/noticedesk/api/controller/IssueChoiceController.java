package com.noticedesk.api.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.IssueChoiceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Phase A4: a CA resolves an issue the system was unsure about, through the API (no screen yet).
 *
 * <p>{@code POST /v1/drafts/{id}/issues/{issue_no}/choose} with {@code {"card_id": "...", "note": "..."}} or
 * {@code {"new_issue": true, "note": "..."}}. Any signed-in member of the firm may call it (a CA or senior article
 * confirms; partners do the final review). It records who, when and the note on the issue_matches row and marks the issue
 * {@code chosen} or {@code chosen_new}; it accepts only a card among the issue's candidates or the entries shown for that
 * draft, and refuses one whose ready draft is not valid for the notice. Nothing is regenerated and no model is called: the
 * answer says what a regeneration would need. 404 for a draft of another firm.
 */
@Slf4j
@RestController
@RequestMapping("/v1")
@RequiredArgsConstructor
public class IssueChoiceController {

    private final NamedParameterJdbcTemplate jdbc;
    private final IssueChoiceService choiceService;
    private final AuditService auditService;

    public record ChooseRequest(@JsonProperty("card_id") String cardId, @JsonProperty("new_issue") Boolean newIssue,
                                @JsonProperty("note") String note) {}

    @PostMapping("/drafts/{id}/issues/{issueNo}/choose")
    @Transactional
    public Map<String, Object> choose(@PathVariable UUID id, @PathVariable int issueNo, @RequestBody(required = false) ChooseRequest request) {
        AuthClaims caller = TenantContextHolder.get();
        if (caller == null || caller.tenantId() == null) throw new AppException("sign in to choose an entry", "unauthorized", 401);
        String tenantId = caller.tenantId();
        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)", Map.of("tid", tenantId), String.class);
        ChooseRequest r = request != null ? request : new ChooseRequest(null, null, null);
        Map<String, Object> out = choiceService.choose(UUID.fromString(tenantId), id, issueNo, caller.userId(),
                new IssueChoiceService.Choice(r.cardId(), r.newIssue(), r.note()));
        if (auditService != null) {
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("issue_no", issueNo);
            after.put("status", out.get("status"));
            after.put("chosen_card_id", out.get("chosen_card_id"));
            after.put("note", out.get("note"));
            auditService.emit(tenantId, caller.userId(), "draft.issue_chosen", "drafts", id.toString(), after);
        }
        log.info("Unsure issue resolved: draft_id={} issue={} status={} by={} tenant={}", id, issueNo, out.get("status"),
                caller.userId(), tenantId);
        return out;
    }
}
