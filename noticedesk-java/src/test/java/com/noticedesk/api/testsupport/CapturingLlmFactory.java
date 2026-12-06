package com.noticedesk.api.testsupport;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmProvider;
import com.noticedesk.api.service.llm.LlmResponse;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * The production {@link LlmFactory} with the provider client replaced by a fake that records every prompt that
 * reaches it (system prompt and user prompt) and answers with {@code answer}. Only the client is replaced: the
 * factory's own privacy wrapping ({@link LlmFactory#guarded}) runs as in production, so a prompt the guard refuses is
 * never recorded. No network, no paid call.
 */
public class CapturingLlmFactory extends LlmFactory {

    /** Every text that reached the fake, one entry per call (system + "\n" + user). */
    public final List<String> sent = Collections.synchronizedList(new ArrayList<>());
    /** The provider name each call was built for ("gemini", "anthropic", ...). */
    public final List<String> providers = Collections.synchronizedList(new ArrayList<>());
    private final Function<String, String> answer;

    public CapturingLlmFactory(AppProperties props, Function<String, String> answer) {
        super(props);
        this.answer = answer;
    }

    /** Properties with every agent on a real provider name ("anthropic") and a model set, so nothing is a stub. */
    public static AppProperties props() {
        AppProperties p = new AppProperties();
        p.getLlm().setProviderPrimary("anthropic");
        p.getLlm().getAnthropic().setModel("fake-model");
        p.getLlm().getGemini().setModel("fake-model");
        return p;
    }

    @Override
    protected LlmProvider build(String providerName, String model) {
        return new LlmProvider() {
            public String getName() { return providerName; }
            public String getModel() { return "fake-model"; }
            public LlmResponse generateText(String system, String user, int maxOutputTokens, double temperature) {
                sent.add((system != null ? system : "") + "\n" + (user != null ? user : ""));
                providers.add(providerName);
                return new LlmResponse(answer.apply(user), "fake-model", providerName, 100, 50, "end_turn", 0, 0, null);
            }
        };
    }

    /** The seeded values (lower-cased) found in any recorded prompt; empty when none reached the fake. */
    public List<String> leaked(List<String> seeded) {
        List<String> out = new ArrayList<>();
        synchronized (sent) {
            for (String s : sent) {
                String lower = s.toLowerCase(Locale.ROOT);
                for (String v : seeded) if (lower.contains(v.toLowerCase(Locale.ROOT)) && !out.contains(v)) out.add(v);
            }
        }
        return out;
    }
}
