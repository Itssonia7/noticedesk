package com.noticedesk.api.controller;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.exception.ForbiddenException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.security.TenantContextHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

@Slf4j
@RestController
@RequestMapping("/v1")
@RequiredArgsConstructor
public class RoutingController {

    private static final Pattern PAN_PATTERN = Pattern.compile("^[A-Z]{5}[0-9]{4}[A-Z]$");
    private static final Pattern GSTIN_PATTERN = Pattern.compile("^[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][1-9A-Z]Z[0-9A-Z]$");

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService auditService;
    private final AppProperties properties;

    @GetMapping("/inbox/{id}/parsed")
    @Transactional
    public Map<String, Object> getParsedInbox(@PathVariable UUID id) {
        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        var rows = jdbc.queryForList(
                """
                SELECT inbox_id, original_filename AS filename, ocr_text,
                       ocr_layout_json AS parsed_json, routing_status, routing_error,
                       parsed_to_notice_id AS routed_notice_id, uploaded_at AS created_at
                FROM documents_inbox WHERE inbox_id = :id
                """,
                Map.of("id", id));

        if (rows.isEmpty()) {
            throw new NotFoundException("Inbox item not found: " + id);
        }

        return new HashMap<>(rows.get(0));
    }

    @PostMapping("/inbox/{id}/route_manually")
    @Transactional
    public Map<String, Object> routeManually(
            @PathVariable UUID id,
            @RequestBody Map<String, Object> body) {

        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        // Verify inbox item exists
        var rows = jdbc.queryForList(
                "SELECT inbox_id, routing_status FROM documents_inbox WHERE inbox_id = :id",
                Map.of("id", id));
        if (rows.isEmpty()) {
            throw new NotFoundException("Inbox item not found: " + id);
        }

        UUID noticeId = uuidField(body, "notice_id");
        UUID clientId = uuidField(body, "client_id");
        UUID registrationId = uuidField(body, "registration_id");

        // If notice_id not supplied but client+registration are, create notice from inbox data
        if (noticeId == null && clientId != null && registrationId != null) {

            // Verify client exists
            var clientRows = jdbc.queryForList(
                    "SELECT client_id FROM clients WHERE client_id = :cid AND deleted_at IS NULL",
                    Map.of("cid", clientId));
            if (clientRows.isEmpty()) {
                throw new NotFoundException("Client not found: " + clientId);
            }

            // Find or create matter (law from the registration; another client's registration is a 404)
            UUID matterId = NoticeController.findOrCreateMatter(jdbc, tenantId, clientId, registrationId);

            // Create notice from inbox document data
            var inboxData = jdbc.queryForList(
                    "SELECT ocr_text, ingest_channel FROM documents_inbox WHERE inbox_id = :id",
                    Map.of("id", id));
            String ingestChannel = inboxData.isEmpty() ? "manual" : (String) inboxData.get(0).get("ingest_channel");

            noticeId = jdbc.queryForObject(
                    """
                    INSERT INTO notices
                        (tenant_id, matter_id, client_id, registration_id, law, ingest_channel, lifecycle_status,
                         source_inbox_id)
                    SELECT CAST(:tid AS UUID), :mid, :cid, :rid, m.law, :channel, 'issued', :inbox
                    FROM matters m WHERE m.matter_id = :mid
                    RETURNING notice_id
                    """,
                    Map.of("tid", tenantId, "mid", matterId, "cid", clientId,
                            "rid", registrationId, "channel", ingestChannel != null ? ingestChannel : NoticeController.DEFAULT_INGEST_CHANNEL, "inbox", id),
                    UUID.class);

            log.info("Notice auto-created during manual routing: notice_id={} matter_id={} inbox_id={}", noticeId, matterId, id);
        }

        if (noticeId == null) {
            throw new AppValidationException("Provide either notice_id or both client_id and registration_id");
        }

        Map<String, Object> updateParams = new HashMap<>();
        updateParams.put("id", id);
        updateParams.put("nid", noticeId);
        jdbc.update(
                "UPDATE documents_inbox SET routing_status = 'manual_assignment', parsed_to_notice_id = :nid WHERE inbox_id = :id",
                updateParams);

        log.info("Inbox item manually routed: inbox_id={} notice_id={} tenant={}", id, noticeId, tenantId);

        return Map.of("inbox_id", id, "routing_status", "manual_assignment", "notice_id", noticeId);
    }

    /** An optional id field of a JSON body: absent or null -> null; not a UUID -> 422 (was a 500). */
    static UUID uuidField(Map<String, Object> body, String field) {
        Object v = body != null ? body.get(field) : null;
        if (v == null || v.toString().isBlank()) return null;
        try {
            return UUID.fromString(v.toString().trim());
        } catch (IllegalArgumentException e) {
            throw new AppValidationException(field + " is not a valid id");
        }
    }

    @PostMapping("/inbox/{id}/reject")
    @Transactional
    public Map<String, Object> rejectInbox(
            @PathVariable UUID id,
            @RequestBody(required = false) Map<String, Object> body) {

        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        var rows = jdbc.queryForList(
                "SELECT inbox_id FROM documents_inbox WHERE inbox_id = :id",
                Map.of("id", id));
        if (rows.isEmpty()) {
            throw new NotFoundException("Inbox item not found: " + id);
        }

        String reason = (body != null && body.containsKey("reason")) ? (String) body.get("reason") : null;

        jdbc.update(
                "UPDATE documents_inbox SET routing_status = 'rejected', routing_error = :reason WHERE inbox_id = :id",
                Map.of("id", id, "reason", reason != null ? reason : "manually rejected"));

        log.info("Inbox item rejected: inbox_id={} tenant={}", id, tenantId);

        return Map.of("inbox_id", id, "routing_status", "rejected");
    }

    @PostMapping("/clients")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String, Object> createClient(@RequestBody CreateClientRequest request) {
        String tenantId = TenantContextHolder.getTenantId();
        String userId = TenantContextHolder.getUserId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        if (request.pan() == null || !PAN_PATTERN.matcher(request.pan().toUpperCase()).matches()) {
            throw new AppValidationException("Invalid PAN format. Expected pattern: ABCDE1234F");
        }

        String pan = request.pan().toUpperCase();
        String legalName = request.legalName() != null ? request.legalName() : "";

        // Idempotent: return existing client if PAN already exists for this tenant
        var existing = jdbc.queryForList(
                "SELECT client_id FROM clients WHERE tenant_id = CAST(:tid AS UUID) AND pan = :pan AND deleted_at IS NULL",
                Map.of("tid", tenantId, "pan", pan));
        if (!existing.isEmpty()) {
            UUID existingId = (UUID) existing.get(0).get("client_id");
            log.info("Client already exists for PAN={} tenant={} client_id={}", pan, tenantId, existingId);
            return Map.of("client_id", existingId, "pan", pan, "legal_name", legalName, "created", false);
        }

        Map<String, Object> insertParams = new HashMap<>();
        insertParams.put("tid", tenantId);
        insertParams.put("pan", pan);
        insertParams.put("legal", legalName);
        insertParams.put("trade", request.tradeName() != null ? request.tradeName() : "");
        insertParams.put("entity", request.entityType() != null ? request.entityType() : "");
        insertParams.put("industry", request.industry() != null ? request.industry() : "");
        insertParams.put("email", request.email());
        insertParams.put("phone", request.phone());

        UUID clientId = jdbc.queryForObject(
                """
                INSERT INTO clients (tenant_id, pan, legal_name, trade_name, entity_type, industry, email, phone)
                VALUES (CAST(:tid AS UUID), :pan, :legal, :trade, :entity, :industry, :email, :phone)
                RETURNING client_id
                """,
                insertParams,
                UUID.class);

        // Auto-create IT registration for the new client
        jdbc.update(
                """
                INSERT INTO client_registrations (tenant_id, client_id, registration_type, identifier_value)
                VALUES (CAST(:tid AS UUID), :cid, 'IT', :pan)
                """,
                Map.of("tid", tenantId, "cid", clientId, "pan", pan));

        auditService.emit(tenantId, userId, "client.created", "clients", clientId.toString(),
                null, Map.of("pan", pan, "legal_name", legalName), 1);

        log.info("Client created: client_id={} pan={} tenant={}", clientId, pan, tenantId);

        return Map.of("client_id", clientId, "pan", pan, "legal_name", legalName, "created", true);
    }

    @PostMapping("/clients/{id}/registrations")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String, Object> addRegistration(
            @PathVariable UUID id,
            @RequestBody AddRegistrationRequest request) {

        String tenantId = TenantContextHolder.getTenantId();
        String userId = TenantContextHolder.getUserId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        // Verify client exists
        var clientRows = jdbc.queryForList(
                "SELECT client_id, pan FROM clients WHERE client_id = :cid AND deleted_at IS NULL",
                Map.of("cid", id));
        if (clientRows.isEmpty()) {
            throw new NotFoundException("Client not found: " + id);
        }
        String clientPan = (String) clientRows.get(0).get("pan");

        if (request.registrationType() == null) {
            throw new AppValidationException("registrationType is required (GST or IT)");
        }

        String rtype = request.registrationType().toUpperCase();

        // Validate identifier based on type
        if ("IT".equals(rtype)) {
            if (request.identifierValue() == null || !PAN_PATTERN.matcher(request.identifierValue().toUpperCase()).matches()) {
                throw new AppValidationException("Invalid PAN format for IT registration");
            }
        } else if ("GST".equals(rtype)) {
            if (request.identifierValue() == null || !GSTIN_PATTERN.matcher(request.identifierValue().toUpperCase()).matches()) {
                throw new AppValidationException("Invalid GSTIN format for GST registration");
            }
            // Check PAN-GSTIN consistency: characters 3-12 of GSTIN should match PAN
            String gstinPanPart = request.identifierValue().substring(2, 12).toUpperCase();
            if (!gstinPanPart.equals(clientPan.toUpperCase())) {
                throw new AppValidationException(
                        "GSTIN PAN segment does not match client PAN. GSTIN[2:12]=" + gstinPanPart + " expected=" + clientPan);
            }
        } else {
            throw new AppValidationException("registrationType must be GST or IT");
        }

        // the firm already holds this GSTIN / PAN (unique per firm): 409, not a database error
        if (!jdbc.queryForList(
                "SELECT registration_id FROM client_registrations WHERE tenant_id = CAST(:tid AS uuid) AND identifier_value = :identifier",
                Map.of("tid", tenantId, "identifier", request.identifierValue().toUpperCase())).isEmpty()) {
            throw new com.noticedesk.api.exception.AppException(
                    "a registration with this identifier already exists", "registration_exists", 409);
        }

        UUID registrationId = jdbc.queryForObject(
                """
                INSERT INTO client_registrations
                    (tenant_id, client_id, registration_type, identifier_value, state_code, state_name, jurisdiction_office)
                VALUES (CAST(:tid AS uuid), :cid, :rtype, :identifier, :sc, :sn, :jo)
                RETURNING registration_id
                """,
                Map.of(
                        "tid", tenantId,
                        "cid", id,
                        "rtype", rtype,
                        "identifier", request.identifierValue().toUpperCase(),
                        "sc", request.stateCode() != null ? request.stateCode() : "",
                        "sn", request.stateName() != null ? request.stateName() : "",
                        "jo", request.jurisdictionOffice() != null ? request.jurisdictionOffice() : ""),
                UUID.class);

        auditService.emit(tenantId, userId, "registration.created", "client_registrations",
                registrationId.toString(),
                null, Map.of("client_id", id.toString(), "type", rtype), 1);

        log.info("Registration added: reg_id={} client_id={} type={} tenant={}", registrationId, id, rtype, tenantId);

        return Map.of(
                "registration_id", registrationId,
                "client_id", id,
                "registration_type", rtype,
                "identifier_value", request.identifierValue().toUpperCase());
    }

    // ---- Request records ----

    public record CreateClientRequest(
            String pan,
            @JsonProperty("legal_name") @JsonAlias("legalName") String legalName,
            @JsonProperty("trade_name") @JsonAlias("tradeName") String tradeName,
            @JsonProperty("entity_type") @JsonAlias("entityType") String entityType,
            String industry,
            String email,
            String phone) {}

    public record AddRegistrationRequest(
            @JsonProperty("registration_type") @JsonAlias("registrationType") String registrationType,
            @JsonProperty("identifier_value") @JsonAlias("identifierValue") String identifierValue,
            @JsonProperty("state_code") @JsonAlias("stateCode") String stateCode,
            @JsonProperty("state_name") @JsonAlias("stateName") String stateName,
            @JsonProperty("jurisdiction_office") @JsonAlias("jurisdictionOffice") String jurisdictionOffice) {}
}
