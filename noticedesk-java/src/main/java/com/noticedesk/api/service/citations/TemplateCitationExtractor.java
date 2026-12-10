package com.noticedesk.api.service.citations;

import com.noticedesk.api.model.matching.ReplyTemplate;
import com.noticedesk.api.model.matching.TemplateBlock;
import com.noticedesk.api.service.matching.TemplateFillService.FilledBlock;
import com.noticedesk.api.service.matching.TemplateFillService.FilledTemplateResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The citations of a reply template: every entry of every block's {@code citations} list (the list the fill copies into
 * the filled blocks, which the draft run read before), classified ({@link ReferenceClassifier}) and de-duplicated by
 * normalised key within the template (first spelling kept). Deterministic; no model call, no search.
 */
public final class TemplateCitationExtractor {

    private TemplateCitationExtractor() {}

    /** One citation of a template: where it comes from and its classification. */
    public record TemplateCitation(String templateId, int templateVersion, String cardId, String blockId,
                                   ReferenceClassifier.Reference reference) {
        public String key() {
            return reference.key();
        }
    }

    /** The citations of a stored template (every block, whatever its "when" condition). */
    public static List<TemplateCitation> fromTemplate(ReplyTemplate t) {
        List<String[]> raw = new ArrayList<>();
        if (t != null && t.blocks() != null) {
            for (TemplateBlock b : t.blocks()) {
                if (b == null || b.citations() == null) continue;
                for (String c : b.citations()) raw.add(new String[]{b.id(), c});
            }
        }
        return t == null ? List.of() : extract(t.templateId(), t.version(), t.cardId(), raw);
    }

    /** The citations of the blocks that went into a reply (a filled template). */
    public static List<TemplateCitation> fromFilled(FilledTemplateResult ft) {
        List<String[]> raw = new ArrayList<>();
        if (ft != null && ft.blocks() != null) {
            for (FilledBlock b : ft.blocks()) {
                if (b == null || b.citations() == null) continue;
                for (String c : b.citations()) raw.add(new String[]{b.blockId(), c});
            }
        }
        return ft == null ? List.of() : extract(ft.templateId(), ft.templateVersion(), ft.cardId(), raw);
    }

    private static List<TemplateCitation> extract(String templateId, int version, String cardId, List<String[]> blockAndCitation) {
        Map<String, TemplateCitation> byKey = new LinkedHashMap<>();
        for (String[] bc : blockAndCitation) {
            String c = bc[1];
            if (c == null || c.isBlank()) continue;
            ReferenceClassifier.Reference ref = ReferenceClassifier.classify(c.trim());
            byKey.putIfAbsent(ref.key(), new TemplateCitation(templateId, version, cardId, bc[0], ref));
        }
        return new ArrayList<>(byKey.values());
    }
}
