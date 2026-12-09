package com.noticedesk.api.service;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.llm.ApiUsageLogService;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pre-flight check of the models a v7 draft run could use, made before the run's first model call: every model must
 * be set (no silent fall-back to {@code ANTHROPIC_MODEL}) and have a price in {@code noticedesk.pricing.models} (an
 * unpriced model would make the per-draft cost cap blind). All problems are reported in one message, so the run fails
 * at zero cost with everything that is missing listed once.
 *
 * <p>Only agents on a real provider are checked; on the stub provider there is nothing to bill.
 */
public final class V7ModelPreflight {

    private V7ModelPreflight() {}

    /** One model the run could use: what it is for, the setting that names it, its provider and resolved model. */
    public record ModelUse(String purpose, String setting, String provider, String model) {}

    /** The models a v7 run could call with these settings. */
    public static List<ModelUse> modelsInUse(AppProperties props) {
        AppProperties.Llm llm = props.getLlm();
        List<ModelUse> out = new ArrayList<>();
        out.add(use("issue matching", "LLM_MODEL_MATCHING", llm.providerForAgent("matching"), llm.getModelMatching()));
        if (props.getMatching() != null && props.getMatching().getShortlist() != null
                && props.getMatching().getShortlist().isAiRequired()) {
            String own = llm.getModelShortlist();
            out.add(use("shortlist title pass", own != null && !own.isBlank() ? "LLM_MODEL_SHORTLIST" : "LLM_MODEL_MATCHING (via LLM_MODEL_SHORTLIST)",
                    llm.providerForAgent("matching"), llm.shortlistModel()));
        }
        out.add(use("partial-drafting writer and template variables", "LLM_MODEL_PARTIAL_DRAFTING",
                llm.providerForAgent("partial_drafting"), llm.getModelPartialDrafting()));
        out.add(writer(props, "new-issue writer", "new_issue", "LLM_MODEL_NEW_ISSUE", llm.getModelNewIssue()));
        if (highStakesOn(props)) {
            out.add(writer(props, "high-stakes writer", "high_stakes", "LLM_MODEL_HIGH_STAKES", llm.getModelHighStakes()));
        }
        return out;
    }

    private static ModelUse writer(AppProperties props, String purpose, String agent, String setting, String configured) {
        String provider = props.getLlm().providerForAgent(agent);
        if ("gemini".equals(provider)) {
            // on gemini the writer's own model, else GEMINI_MODEL (documented fall-back of that provider)
            boolean own = configured != null && !configured.isBlank();
            return use(purpose, own ? setting : setting + " / GEMINI_MODEL", provider, props.writerModel(agent, configured));
        }
        return use(purpose, setting, provider, configured);
    }

    private static ModelUse use(String purpose, String setting, String provider, String model) {
        return new ModelUse(purpose, setting, provider != null ? provider.trim().toLowerCase(Locale.ROOT) : "stub",
                model != null ? model.trim() : "");
    }

    static boolean highStakesOn(AppProperties props) {
        AppProperties.Drafting.HighStakes h = props.getDrafting() != null ? props.getDrafting().getHighStakes() : null;
        if (h == null) return false;
        return Boolean.TRUE.equals(h.getSection74()) || Boolean.TRUE.equals(h.getAppealStage())
                || (h.getDemandThreshold() != null && !h.getDemandThreshold().isBlank());
    }

    /** Each problem as one phrase; empty when every model on a real provider is set and priced. */
    public static List<String> problems(AppProperties props, ApiUsageLogService pricing) {
        List<String> out = new ArrayList<>();
        for (ModelUse u : modelsInUse(props)) {
            if (u.provider().isBlank() || "stub".equals(u.provider())) continue;
            if (u.model().isBlank()) {
                out.add(u.setting() + " is empty (" + u.purpose() + ")");
            } else if (pricing != null && !pricing.hasPrice(u.model())) {
                out.add(u.setting() + " = " + u.model() + " has no price in noticedesk.pricing.models (" + u.purpose() + ")");
            }
        }
        return out;
    }

    /** The partner-facing refusal, or null when nothing is missing. */
    public static String message(AppProperties props, ApiUsageLogService pricing) {
        List<String> p = problems(props, pricing);
        if (p.isEmpty()) return null;
        return "The draft was not started because the model settings are incomplete: " + String.join("; ", p)
                + ". Set them in the backend environment and restart. No model call was made (cost INR 0).";
    }
}
