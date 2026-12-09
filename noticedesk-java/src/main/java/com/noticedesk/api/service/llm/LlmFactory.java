package com.noticedesk.api.service.llm;

import com.noticedesk.api.config.AppProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Builds and caches {@link LlmProvider} instances keyed by
 * {@code "providerName:model"}.
 *
 * <p>Use {@link #getLlmForAgent(String)} (preferred) to get the provider for a
 * named agent — it applies per-agent model overrides from
 * {@code noticedesk.llm.model.*} so cost-tier splits (Opus for drafting,
 * Sonnet for parsing/triage) happen automatically.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LlmFactory {

    private final AppProperties properties;

    /** Cache key: "providerName:model" */
    private final Map<String, LlmProvider> cache = new ConcurrentHashMap<>();

    // -----------------------------------------------------------------------
    // Public API
    // -----------------------------------------------------------------------

    /**
     * Returns the provider for {@code agentName} with its model resolved: the primary provider, or the agent's own
     * provider when one is set ({@code llm.provider-new-issue} / {@code llm.provider-high-stakes}, see
     * {@link AppProperties.Llm#providerForAgent}).
     *
     * @param agentName  one of {@code "drafting"}, {@code "triage"}, {@code "parsing"}, {@code "new_issue"}, ...
     */
    public LlmProvider getLlmForAgent(String agentName) {
        String providerName = properties.getLlm().providerForAgent(agentName);
        if ("matching".equals(agentName) && !"stub".equals(providerName)) {
            String matchingModel = properties.getLlm().getModelMatching();
            if (matchingModel == null || matchingModel.isBlank()) {
                throw new LlmException("LLM_MODEL_MATCHING environment variable or noticedesk.llm.model-matching property is empty");
            }
        }
        String writerSetting = writerModelSetting(agentName);
        if (writerSetting != null && providerName != null && !"stub".equals(providerName) && !"gemini".equals(providerName)) {
            String configured = switch (agentName) {
                case "new_issue" -> properties.getLlm().getModelNewIssue();
                case "high_stakes" -> properties.getLlm().getModelHighStakes();
                default -> properties.getLlm().getModelPartialDrafting();
            };
            if (configured == null || configured.isBlank()) {
                // never a silent fall-back to ANTHROPIC_MODEL for a v7 writer
                throw new LlmException(writerSetting + " environment variable is empty: the " + agentName
                        + " writer has no model; no call was made");
            }
        }
        String model = properties.modelForAgent(agentName, providerName);
        if ("matching".equals(agentName) && !"stub".equals(providerName) && (model == null || model.isBlank())) {
            throw new LlmException("LLM_MODEL_MATCHING environment variable or noticedesk.llm.model-matching property is empty");
        }
        return getOrCreate(providerName, model);
    }

    /** The setting that names a v7 writer's model, or null for any other agent. */
    static String writerModelSetting(String agentName) {
        return switch (agentName != null ? agentName : "") {
            case "partial_drafting", AppProperties.Llm.TEMPLATE_VARIABLES -> "LLM_MODEL_PARTIAL_DRAFTING";
            case "new_issue" -> "LLM_MODEL_NEW_ISSUE";
            case "high_stakes" -> "LLM_MODEL_HIGH_STAKES";
            default -> null;
        };
    }

    /**
     * Returns the Gemini provider with its model resolved for {@code agentName}.
     */
    public LlmProvider getGeminiProviderForAgent(String agentName) {
        String model = properties.modelForAgent(agentName, "gemini");
        return getOrCreate("gemini", model);
    }

    /**
     * Returns a dedicated Claude Opus provider for unmatched template generation.
     */
    public LlmProvider getOpusProvider() {
        String apiKey = properties.getLlm().getAnthropic().getApiKey();
        if (apiKey != null && !apiKey.isBlank()) {
            String opusModel = properties.getLlm().getModelOpus();
            if (opusModel == null || opusModel.isBlank()) {
                opusModel = properties.getLlm().getAnthropic().getModel();
            }
            return getOrCreate("anthropic", opusModel);
        }
        return getLlmForAgent("formatting");
    }

    /**
     * Returns the secondary LLM provider, or empty if none is configured or it
     * equals the primary.
     */
    public Optional<LlmProvider> getSecondaryLlmForAgent(String agentName) {
        AppProperties.Llm llm = properties.getLlm();
        String secondary = llm.getProviderSecondary();
        if (secondary == null || secondary.isBlank()
                || secondary.equals(llm.getProviderPrimary())) {
            return Optional.empty();
        }
        String model = properties.modelForAgent(agentName, secondary);
        return Optional.of(getOrCreate(secondary, model));
    }

    // -----------------------------------------------------------------------
    // Internal helpers
    // -----------------------------------------------------------------------

    private LlmProvider getOrCreate(String providerName, String model) {
        String key = providerName + ":" + model;
        LlmProvider provider = cache.computeIfAbsent(key, k -> {
            LlmProvider p = build(providerName, model);
            log.info("llm_provider_created provider={} model={}", p.getName(), p.getModel());
            return p;
        });
        return guarded(provider);
    }

    /**
     * {@code provider} wrapped in the outgoing-prompt privacy check of the draft run or privacy scope open on this
     * thread ({@link DraftRunContext#privacy()}). With none open: on a website request thread a provider that sends
     * anywhere (not the stub) is handed out refusing every call ({@link PrivacyGuardedLlmProvider#refusingUnscoped}),
     * so a model call added to a route without anonymisation fails closed; elsewhere (scheduled jobs, offline runners,
     * tests) the provider itself.
     */
    public static LlmProvider guarded(LlmProvider provider) {
        if (provider == null || provider instanceof PrivacyGuardedLlmProvider) return provider;
        DraftRunContext run = DraftRunContext.current();
        if (run != null && run.privacy() != null) return new PrivacyGuardedLlmProvider(provider, run.privacy());
        if ((onWebRequest() || onPrivacyStrictThread()) && !(provider instanceof StubLlmProvider)) {
            return PrivacyGuardedLlmProvider.refusingUnscoped(provider);
        }
        return provider;
    }

    /** True on a thread serving a website request (Spring binds the request attributes to it). */
    static boolean onWebRequest() {
        return org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() != null;
    }

    private static final ThreadLocal<Boolean> PRIVACY_STRICT = new ThreadLocal<>();

    /**
     * True on a thread doing website work off the request thread (the background draft run): there, as on a request
     * thread, a model call with no privacy scope open is refused.
     */
    public static boolean onPrivacyStrictThread() {
        return Boolean.TRUE.equals(PRIVACY_STRICT.get());
    }

    /**
     * Runs {@code work} with this thread marked privacy-strict (see {@link #guarded}); the mark is removed afterwards.
     * The background draft executor wraps every task in this.
     */
    public static void runPrivacyStrict(Runnable work) {
        Boolean before = PRIVACY_STRICT.get();
        PRIVACY_STRICT.set(Boolean.TRUE);
        try {
            work.run();
        } finally {
            if (before == null) PRIVACY_STRICT.remove();
            else PRIVACY_STRICT.set(before);
        }
    }

    /** Builds the provider client; tests override it with a fake (the guard wrapping above still applies). */
    protected LlmProvider build(String providerName, String model) {
        String name = providerName != null ? providerName : "stub";
        return switch (name) {
            case "anthropic" -> {
                AppProperties.Llm.Anthropic cfg = properties.getLlm().getAnthropic();
                if (cfg.getApiKey() == null || cfg.getApiKey().isBlank()) {
                    throw new LlmException(
                            "noticedesk.llm.anthropic.api-key must be set for anthropic provider (set ANTHROPIC_API_KEY)");
                }
                String resolvedModel = (model != null && !model.isBlank()) ? model : cfg.getModel();
                if (resolvedModel == null || resolvedModel.isBlank()) {
                    throw new LlmException(
                            "Anthropic model name must not be empty. Please set ANTHROPIC_MODEL or LLM_MODEL_* env var");
                }
                yield new AnthropicLlmProvider(cfg.getApiKey(), resolvedModel, cfg.getTimeoutSeconds(), cfg.getWorkspaceId(),
                        cfg.getEffortModels(), cfg.getMaxTokensCeiling() != null ? cfg.getMaxTokensCeiling() : 0);
            }
            case "openai" -> {
                AppProperties.Llm.OpenAi cfg = properties.getLlm().getOpenai();
                if (cfg.getApiKey() == null || cfg.getApiKey().isBlank()) {
                    throw new LlmException(
                            "noticedesk.llm.openai.api-key must be set for openai provider (set OPENAI_API_KEY)");
                }
                String resolvedModel = (model != null && !model.isBlank()) ? model : cfg.getModel();
                if (resolvedModel == null || resolvedModel.isBlank()) {
                    throw new LlmException(
                            "OpenAI model name must not be empty. Please set OPENAI_MODEL env var");
                }
                yield new OpenAiLlmProvider(cfg.getApiKey(), resolvedModel,
                        cfg.getTimeoutSeconds(), cfg.getBaseUrl());
            }
            case "gemini" -> {
                AppProperties.Llm.Gemini cfg = properties.getLlm().getGemini();
                String resolvedModel = (model != null && !model.isBlank()) ? model : cfg.getModel();
                if (resolvedModel == null || resolvedModel.isBlank()) {
                    throw new LlmException(
                            "Gemini model name must not be empty. Please set GEMINI_MODEL env var");
                }
                yield new GeminiLlmProvider(cfg.getApiKey(), resolvedModel, cfg.getTimeoutSeconds());
            }
            case "stub" -> new StubLlmProvider(properties.getLlm().getStubDefaultCanned());
            default -> throw new LlmException(
                    "Unknown LLM provider: '" + name + "' (valid: anthropic, openai, gemini, stub)");
        };
    }
}
