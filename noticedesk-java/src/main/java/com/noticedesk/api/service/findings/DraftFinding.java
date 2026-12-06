package com.noticedesk.api.service.findings;

import java.util.Map;

/**
 * One problem a check found in a draft.
 *
 * @param key        stable identity within the draft (the check name, plus "#" and the item for a per-item check:
 *                   "CHECK_DEMAND_LINES_ANSWERED#interest:30000"); a re-check after an edit matches findings by key
 * @param check      the check name ("CHECK_DEMAND_LINES_ANSWERED")
 * @param severity   {@link FindingSeverity#BLOCKING} or {@link FindingSeverity#WARNING}
 * @param message    plain English, for the partner
 * @param sectionNum the reply section the finding applies to, or null for the whole draft
 * @param location   where, in words ("Section 04 Issue-wise Response", "Section 12 Prayer"); null for the whole draft
 * @param details    the check's details for this item
 */
public record DraftFinding(String key, String check, String severity, String message, Integer sectionNum, String location,
                           Map<String, Object> details) {

    public boolean blocking() {
        return FindingSeverity.BLOCKING.equals(severity);
    }
}
