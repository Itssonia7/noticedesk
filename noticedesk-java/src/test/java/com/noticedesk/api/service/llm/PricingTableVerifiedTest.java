package com.noticedesk.api.service.llm;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.testsupport.TestAppProperties;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The Anthropic rows of noticedesk.pricing.models as verified on 2026-12-09 against the published price list
 * (https://platform.claude.com/docs/en/about-claude/pricing). A wrong price makes every cost cap and usage row wrong:
 * the Haiku 4.5 row was below the published price and the Opus 4.7 row above it.
 */
class PricingTableVerifiedTest {

    private static void assertPrice(AppProperties p, String model, double in, double out, double cacheRead, double cacheWrite) {
        AppProperties.Pricing.ModelPrice price = new ApiUsageLogService(null, p).modelPrice(model);
        assertNotNull(price, model + " is priced");
        assertEquals(in, price.getInputPerMillion(), 1e-9, model + " input");
        assertEquals(out, price.getOutputPerMillion(), 1e-9, model + " output");
        assertEquals(cacheRead, price.getCacheReadPerMillion(), 1e-9, model + " cache read");
        assertEquals(cacheWrite, price.getCacheWritePerMillion(), 1e-9, model + " cache write (5 min)");
    }

    @Test
    void theAnthropicRowsMatchThePublishedPriceList() {
        AppProperties p = TestAppProperties.fromApplicationYml();
        assertPrice(p, "claude-haiku-4-5-20251001", 1.00, 5.00, 0.10, 1.25);
        assertPrice(p, "claude-opus-4-7", 5.00, 25.00, 0.50, 6.25);
        assertPrice(p, "claude-sonnet-5-5", 2.00, 10.00, 0.10, 2.50);
        assertPrice(p, "claude-opus-5-5", 4.00, 20.00, 0.20, 5.00);
        assertPrice(p, "claude-haiku-5-5", 0.10, 0.50, 0.01, 0.125);
    }

    @Test
    void theTableSaysWhenItWasLastVerified() throws Exception {
        String yml = Files.readString(Path.of("src/main/resources/application.yml"));
        assertTrue(yml.contains("last verified 2026-12-09"), "the verification date is recorded next to the table");
    }
}
