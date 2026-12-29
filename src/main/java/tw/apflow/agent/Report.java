package tw.apflow.agent;

import java.util.List;
import tw.apflow.match.Finding;

/** 給人看的報告。除了 hypothesis 與 quote，所有文字與數字都由程式產生。 */
public record Report(List<String> warnings, List<Item> items, Diagnosis.Action action, String supplierMessage, List<Alias> aliasSuggestions) {
    public record Item(String issueId, Finding.Code code, Integer lineSeq, String fact, List<Cause> causes, String hypothesis) {}
    public record Cause(CauseType type, String text, String quote, List<String> evidenceRefs) {}
    public record Alias(int lineSeq, String sku, String description) {}
}
