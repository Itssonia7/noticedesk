package com.noticedesk.api.service.matching;

import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.service.matching.NoticeObjections.Objection;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Guardrail 1 (phase A3): when a matcher issue covers an objection the code counted (synthetic text and figures). */
class ObjectionCoverageTest {

    private static final String NOTICE = """
            2. Objection 1: Excess ITC availed. An excess of Rs. 1,20,000/- is noticed.
            3. Objection 2: RCM on legal services. Tax of Rs. 18,000/- is payable.
            4. Objection 3: Penalty for late filing. A penalty of Rs. 10,000/- under Section 125 is proposed.
            """;

    private static MatchedIssue issue(int no, String kind, String amount, List<String> paras, Map<String, Object> extra) {
        Map<String, Object> facts = new LinkedHashMap<>(extra);
        if (amount != null) facts.put("amount", amount);
        return new MatchedIssue(no, "partial", kind, List.of("CARD-" + no), List.of(), "w", List.of(), facts, paras, List.of(), List.of());
    }

    private static ObjectionCoverage.Result run(List<MatchedIssue> issues) {
        return ObjectionCoverage.check(NoticeObjections.read(NOTICE), issues, NOTICE);
    }

    private static List<String> uncovered(ObjectionCoverage.Result r) {
        return r.uncovered().stream().map(Objection::label).toList();
    }

    @Test
    void paragraphsCover_andOneIssueListingSeveralParagraphsCoversThemAll() {
        assertEquals(List.of(), uncovered(run(List.of(issue(1, "demand", null, List.of("2", "3", "4"), Map.of())))));
    }

    @Test
    void aLabelReferenceCovers() {
        assertEquals(List.of("Objection 2", "Objection 3"), uncovered(run(List.of(issue(1, "demand", null, List.of("Objection 1"), Map.of())))));
    }

    @Test
    void theSameAmountCovers_butOneIssueCoversOneObjectionThatWay() {
        // issue 1 states 1,20,000 (Objection 1) and cites no paragraph; it cannot also cover Objection 2 by heading
        Map<String, Object> label = Map.of("label", "RCM on legal services");
        ObjectionCoverage.Result r = run(List.of(issue(1, "demand", "120000", List.of(), label)));
        assertEquals(List.of("Objection 2", "Objection 3"), uncovered(r));
        // a second issue with the heading covers Objection 2
        r = run(List.of(issue(1, "demand", "120000", List.of(), Map.of()), issue(2, "demand", null, List.of(), label)));
        assertEquals(List.of("Objection 3"), uncovered(r));
    }

    @Test
    void anIssueThatCoveredByParagraphsCannotAlsoCoverByAmount() {
        // issue 1 cites paragraph 2 (Objection 1) and states the 10,000 of Objection 3, without citing paragraph 4
        ObjectionCoverage.Result r = run(List.of(issue(1, "demand", "10000", List.of("2"), Map.of())));
        assertEquals(List.of("Objection 2", "Objection 3"), uncovered(r));
    }

    @Test
    void aDefectIssueNeverCoversADemandObjection() {
        ObjectionCoverage.Result r = run(List.of(issue(1, "defect", null, List.of("2", "3", "4"), Map.of())));
        assertEquals(List.of("Objection 1", "Objection 2", "Objection 3"), uncovered(r));
        assertTrue(r.issuesWithoutObjection().isEmpty(), "a defect issue is listed separately, not as an issue without an objection");
    }

    @Test
    void anIssueMappingToNothing_isReported() {
        ObjectionCoverage.Result r = run(List.of(issue(1, "demand", null, List.of("2", "3", "4"), Map.of()),
                issue(2, "demand", "777", List.of("9"), Map.of())));
        assertEquals(List.of(2), r.issuesWithoutObjection().stream().map(MatchedIssue::issueNo).toList());
    }

    @Test
    void aParagraphSharedByAllDemandClauses_doesNotCoverThemAll() {
        String clauses = """
                5. Now therefore the noticee is directed to show cause as to why:
                (a) tax of Rs. 3,00,000/- should not be demanded under Section 73(1);
                (b) penalty of Rs. 30,000/- should not be imposed under Section 73(9).
                6. Reply within thirty days.
                """;
        NoticeObjections.Reading reading = NoticeObjections.read(clauses);
        assertEquals(NoticeObjections.SOURCE_DEMAND_CLAUSE, reading.layout());
        ObjectionCoverage.Result r = ObjectionCoverage.check(reading, List.of(issue(1, "demand", "300000", List.of("5"),
                Map.of("legal_section", "Section 73(1)"))), clauses);
        assertEquals(List.of("Demand clause (b)"), uncovered(r), "the penalty clause is not covered by citing the shared paragraph 5");
        // an issue naming Section 73(9) covers the penalty clause
        r = ObjectionCoverage.check(reading, List.of(issue(1, "demand", "300000", List.of("5"), Map.of()),
                issue(2, "consequential", null, List.of("5"), Map.of("legal_section", "Section 73(9)"))), clauses);
        assertEquals(List.of(), uncovered(r));
    }
}
