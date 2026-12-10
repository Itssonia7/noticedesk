package com.noticedesk.api.service.matching;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The header facts read by code from a notice text ({@link NoticeHeaderReader}); synthetic snippets only. */
class NoticeHeaderReaderTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Section under which the notice is issued: Section 74(1)       | Section 74  | true",
            "Section under which SCN is issued : 73                         | Section 73  | true",
            "SHOW CAUSE NOTICE UNDER SECTION 74 OF THE CGST ACT, 2017       | Section 74  | true",
            "Show Cause Notice under Section 74A of the CGST Act            | Section 74A | true",
            "Order under Section 129 of the Act                             | Section 129 | true",
            "Notice issued under Section 73(1) read with Rule 142           | Section 73  | true",
            "the demand is proposed under Section 73 of the Act             | Section 73  | false",
    })
    void section(String text, String expected, boolean strong) {
        NoticeHeaderReader.Section s = NoticeHeaderReader.section(text);
        assertEquals(expected, s.value());
        assertEquals(strong, s.strong());
    }

    @Test
    void aHeadingSectionWinsOverAnEarlierPassingMention() {
        NoticeHeaderReader.Section s = NoticeHeaderReader.section(
                "Scrutiny under Section 61 was done.\nShow Cause Notice under Section 74 of the Act");
        assertEquals("Section 74", s.value());
        assertTrue(s.strong());
        assertNull(NoticeHeaderReader.section("no provision here"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Reference No.: SCN/74/SYN/2024-25/0117   Dated: 18.11.2024 | SCN/74/SYN/2024-25/0117 | 18-11-2024",
            "Ref. No. GST/ADJ/12/2023 \\nDate: 5-6-2023                   | GST/ADJ/12/2023         | 05-06-2023",
            "SCN No: 0042/2024 \\nDate of issue: 01/02/2024               | 0042/2024               | 01-02-2024",
            "DIN: [___]\\nC.No. IV/16/118/2024-25 Adjn.\\nDate: 29-11-2024 | IV/16/118/2024-25 Adjn.  | 29-11-2024",
    })
    void numberAndDate(String text, String number, String date) {
        String t = text.replace("\\n", "\n");
        assertEquals(number, NoticeHeaderReader.noticeNumber(t));
        assertEquals(date, NoticeHeaderReader.issueDate(t));
    }

    @Test
    void placeholdersAndDueDatesAreNotValues() {
        assertNull(NoticeHeaderReader.noticeNumber("Reference No.: [____________]      Dated: 24.05.2024"));
        assertNull(NoticeHeaderReader.issueDate("Reply by Due Date: 05-06-2023\n"));
    }

    @Test
    void periodYearAuthorityAndDueDate() {
        String t = "Tax Period: April 2019 to March 2020\nOFFICE OF THE DEPUTY COMMISSIONER OF STATE TAX, SYNTHETIC WARD-3\n"
                + "10. The noticee is required to submit the reply within 30 days from the date of service of this notice.";
        NoticeHeaderReader.Reading r = NoticeHeaderReader.read(t);
        assertEquals("April 2019 to March 2020", r.taxPeriod());
        assertEquals("2019-20", r.financialYear(), "derived from the tax period when no FY is stated");
        assertEquals("Deputy Commissioner of State Tax, Synthetic Ward-3", r.authority());
        assertEquals("30 days from the date of service", r.replyDueDate());
        assertEquals("15-12-2024", NoticeHeaderReader.replyDueDate("Last date for submission of reply: 15.12.2024"));
        assertEquals("DRC-01", NoticeHeaderReader.formName("FORM GST DRC-01\nSummary of Show Cause Notice"));
        assertEquals("DRC-01A", NoticeHeaderReader.formName("FORM GST DRC 1A\nIntimation"));
    }

    @Test
    void theTextWinsOverTheStoredParseAndTheDisagreementIsWorded() {
        String t = "FORM GST DRC-01\nReference No.: SCN/1/2024   Dated: 18.11.2024\nSHOW CAUSE NOTICE UNDER SECTION 74 OF THE CGST ACT";
        NoticeHeaderReader.Resolved r = NoticeHeaderReader.resolve(t, new NoticeHeaderReader.Stored("DRC-01", null, "OTHER/9",
                "2024-11-01", "2019-20", null, "Superintendent", null));
        assertEquals("Section 74", r.section().value());
        assertTrue(r.section().fromText());
        assertEquals("scn_74", r.stage());
        assertEquals("SCN/1/2024", r.noticeNumber().value());
        assertEquals("18-11-2024", r.issueDate().value());
        assertEquals("Superintendent", r.authority().value(), "the stored parse fills what the text does not give");
        assertEquals(NoticeHeaderReader.SOURCE_STORED, r.authority().source());
        assertEquals(1, r.disagreements().size());
        assertTrue(r.disagreements().get(0).contains("classified this document as DRC-01 with no section"), r.disagreements().get(0));

        NoticeHeaderReader.Resolved s = NoticeHeaderReader.resolve(t, new NoticeHeaderReader.Stored("scn_73", "Section 73",
                null, null, null, null, null, null));
        assertEquals("scn_74", s.stage());
        assertEquals(2, s.disagreements().size(), s.disagreements().toString());
        assertTrue(s.disagreements().get(0).contains("gave the notice's section as Section 73; the notice text says Section 74"));

        NoticeHeaderReader.Resolved none = NoticeHeaderReader.resolve("no header", new NoticeHeaderReader.Stored("DRC-01",
                null, null, null, null, null, null, null));
        assertNull(none.section().value());
        assertTrue(none.disagreements().isEmpty(), "no text reading, nothing to disagree with");
        assertEquals("drc-01", none.stage());
    }

    @Test
    void theLiveRunsSyntheticNoticeReadsAsSection74() {
        // the synthetic notice of the website live runs (DRC-01 summary, no stated section in the upload parse)
        String t = com.noticedesk.api.testsupport.SyntheticS74Notice.text();
        NoticeHeaderReader.Resolved r = NoticeHeaderReader.resolve(t, new NoticeHeaderReader.Stored("DRC-01", null, null,
                "2024-11-29", "2019-20", null, null, null));
        assertEquals("Section 74", r.section().value());
        assertTrue(r.sectionStrong());
        assertEquals("scn_74", r.stage());
        assertEquals("IV/16/118/2024-25 Adjn.", r.noticeNumber().value());
        assertEquals("29-11-2024", r.issueDate().value());
        assertEquals("Joint Commissioner of Central Tax", r.authority().value());
        assertEquals("2019-20", r.financialYear().value());
        assertEquals(1, r.disagreements().size());
    }
}
