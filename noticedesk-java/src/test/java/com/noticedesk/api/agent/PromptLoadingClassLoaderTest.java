package com.noticedesk.api.agent;

import com.noticedesk.api.testsupport.CapturingLlmFactory;
import org.junit.jupiter.api.Test;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The upload's parse runs on a background thread (the common ForkJoin pool). In the packaged jar those threads' context
 * class loader is the system loader, which cannot see the application's classpath files: the parse failed with
 * "prompt version 'v1' not found" (found in the website rehearsal). The prompts are now read through the agent's own
 * class loader. Reproduced here with a thread whose context class loader sees nothing.
 */
class PromptLoadingClassLoaderTest {

    @Test
    void theParsePromptLoadsOnAThreadWhoseContextClassLoaderCannotSeeTheApp() throws Exception {
        CapturingLlmFactory models = new CapturingLlmFactory(CapturingLlmFactory.props(), DocumentParsingPrivacyTest::echo);
        DocumentParsingAgent agent = DocumentParsingPrivacyTest.agent(models);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<DocumentParsingAgent.ParsedDocument> result = new AtomicReference<>();
        try (URLClassLoader blind = new URLClassLoader(new URL[0], null)) {
            assertNull(blind.getResource("prompts/document_parsing_v1.md"), "the blind loader really cannot see the prompt");
            Thread t = new Thread(() -> {
                try {
                    result.set(agent.parseDocument(DocumentParsingPrivacyTest.input()));
                } catch (Throwable e) {
                    failure.set(e);
                }
            });
            t.setContextClassLoader(blind);
            t.start();
            t.join(30_000);
        }
        assertNull(failure.get(), () -> "parse failed: " + failure.get());
        assertNotNull(result.get());
        assertEquals(1, models.sent.size());
    }

    @Test
    void theUploadBackgroundWorkRunsWithTheAppClassLoader() throws Exception {
        AtomicReference<ClassLoader> seen = new AtomicReference<>();
        try (URLClassLoader blind = new URLClassLoader(new URL[0], null)) {
            Thread t = new Thread(com.noticedesk.api.controller.DocumentControllerTestAccess.wrap(
                    () -> seen.set(Thread.currentThread().getContextClassLoader())));
            t.setContextClassLoader(blind);
            t.start();
            t.join(10_000);
        }
        assertSame(com.noticedesk.api.controller.DocumentController.class.getClassLoader(), seen.get());
    }
}
