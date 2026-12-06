package com.noticedesk.api.service.llm;

/**
 * A model or IndianKanoon call was refused by a strict per-draft budget ({@link NoticeCallBudget#stopOnRefusal()}):
 * the worst case of the call would take the draft's spend past its cap. A {@link LlmFatalException}, so no agent
 * retries it or turns it into a fallback; the draft run stops and the draft is marked failed. The message names the
 * cap and the amounts, never notice text.
 */
public class CostCapExceededException extends LlmFatalException {

    public CostCapExceededException(String reason) {
        super(reason);
    }
}
