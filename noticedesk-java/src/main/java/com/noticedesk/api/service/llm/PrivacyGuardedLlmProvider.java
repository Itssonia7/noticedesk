package com.noticedesk.api.service.llm;

import com.noticedesk.api.service.privacy.PromptPrivacyGuard;

/**
 * A provider that checks every outgoing prompt (system prompt, cached prefix, user prompt) against the draft run's
 * {@link PromptPrivacyGuard} before the call: a prompt holding a real client identifier is refused with
 * {@link PromptPrivacyException} and the call is never made. {@link LlmFactory} hands out this wrapper while a draft
 * run with a guard is open on the thread ({@link DraftRunContext}).
 */
public final class PrivacyGuardedLlmProvider implements LlmProvider {

    private final LlmProvider delegate;
    private final PromptPrivacyGuard guard;

    public PrivacyGuardedLlmProvider(LlmProvider delegate, PromptPrivacyGuard guard) {
        this.delegate = delegate;
        this.guard = guard;
    }

    /** Refused: an outgoing prompt still held a real identifier. The message names its kind only. */
    public static class PromptPrivacyException extends LlmFatalException {
        public PromptPrivacyException(String kind) {
            super("privacy check refused a model call: the prompt contained a client identifier (" + kind
                    + ") that should have been anonymised; no call was made");
        }
    }

    private void check(String... texts) {
        String kind = guard.violation(texts);
        if (kind != null) throw new PromptPrivacyException(kind);
    }

    @Override
    public String getName() {
        return delegate.getName();
    }

    @Override
    public String getModel() {
        return delegate.getModel();
    }

    @Override
    public LlmResponse generateText(String system, String user, int maxOutputTokens, double temperature) {
        check(system, user);
        return delegate.generateText(system, user, maxOutputTokens, temperature);
    }

    @Override
    public LlmResponse generateText(String system, String user) {
        check(system, user);
        return delegate.generateText(system, user);
    }

    @Override
    public LlmResponse generateWithPromptCaching(String systemPrompt, String userPrompt, String model, int maxTokens,
                                                 double temperature, boolean cacheSystemPrompt) {
        check(systemPrompt, userPrompt);
        return delegate.generateWithPromptCaching(systemPrompt, userPrompt, model, maxTokens, temperature, cacheSystemPrompt);
    }

    @Override
    public LlmProvider withTemperature(double temperature) {
        LlmProvider fixed = delegate.withTemperature(temperature);
        return fixed == delegate ? this : new PrivacyGuardedLlmProvider(fixed, guard);
    }

    @Override
    public LlmResponse generateWithEffort(String systemPrompt, String userPrompt, String model, int maxTokens,
                                          String effort, boolean cacheSystemPrompt) {
        check(systemPrompt, userPrompt);
        return delegate.generateWithEffort(systemPrompt, userPrompt, model, maxTokens, effort, cacheSystemPrompt);
    }

    @Override
    public LlmResponse generateWithEffort(String systemPrompt, String cachedUserPrefix, String userPrompt, String model,
                                          int maxTokens, String effort, boolean cacheSystemPrompt) {
        check(systemPrompt, cachedUserPrefix, userPrompt);
        return delegate.generateWithEffort(systemPrompt, cachedUserPrefix, userPrompt, model, maxTokens, effort, cacheSystemPrompt);
    }
}
