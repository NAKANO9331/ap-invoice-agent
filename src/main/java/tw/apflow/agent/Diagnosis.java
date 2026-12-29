package tw.apflow.agent;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** 模型的輸出。只能選類別與引用；唯一的自由文字 hypothesis 會標成「未查證的推測」。Action 沒有核准或付款。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Diagnosis(List<Item> items, Action action, @Nullable List<Alias> aliasSuggestions) {
    public enum Action { ASK_SUPPLIER, REQUEST_CREDIT_NOTE, WAIT_FOR_RECEIPT, CONFIRM_ITEM_MAPPING, CONFIRM_UNIT, CHECK_DUPLICATE, REJECT, MANUAL_REVIEW }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Item(String issueId, List<Cause> causes, @Nullable String hypothesis) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Cause(CauseType type, List<String> evidenceRefs) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Alias(int lineSeq, String sku) {}

    public Diagnosis {
        items = items == null ? List.of() : items;
        aliasSuggestions = aliasSuggestions == null ? List.of() : aliasSuggestions;
    }
}
