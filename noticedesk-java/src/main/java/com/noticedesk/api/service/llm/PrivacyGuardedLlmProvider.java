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
    /** Set on a provider handed out on a web request with no privacy scope open: every call is refused. */
    private final String refusal;

    public PrivacyGuardedLlmProvider(LlmProvider delegate, PromptPrivacyGuard guard) {
        this(delegate, guard, null);
    }

    private PrivacyGuardedLlmProvider(LlmProvider delegate, PromptPrivacyGuard guard, String refusal) {
        this.delegate = delegate;
        this.guard = guard;
        this.refusal = refusal;
    }

    /**
     * A provider that refuses every call: handed out on a website request with no privacy scope open
     * ({@link DraftRunContext#openPrivacyScope}), so a model call site added without anonymisation fails closed
     * instead of sending real client data.
     */
    public static PrivacyGuardedLlmProvider refusingUnscoped(LlmProvider delegate) {
        return new PrivacyGuardedLlmProvider(delegate, null,
                "privacy check refused a model call: it was made on a website request with no anonymisation scope "
                        + "open, so the prompt may contain client identifiers; no call was made");
    }

    /** Refused: an outgoing prompt still held a real identifier. The message names its kind only. */
    public static class PromptPrivacyException extends LlmFatalException {
        public PromptPrivacyException(String kind) {
            super("privacy check refused a model call: the prompt contained a client identifier (" + kind
                    + ") that should have been anonymised; no call was made");
        }

        private PromptPrivacyException(String message, boolean whole) {
            super(message);
        }

        static PromptPrivacyException withMessage(String message) {
            return new PromptPrivacyException(message, true);
        }
    }

    private void check(String... texts) {
        if (refusal != null) throw PromptPrivacyException.withMessage(refusal);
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
        return fixed == delegate ? this : new PrivacyGuardedLlmProvider(fixed, guard, refusal);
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
