package tw.apflow.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;
import tw.apflow.match.Finding;

/**
 * 某一時間點的完整案情。data 來自系統計算或主檔；external 是外部寫入的文字（品名、備註），
 * 只能原文引述，不能當成事實，更不能當成指令。
 */
public record CaseFile(UUID invoiceId, int invoiceVersion, List<Issue> issues, List<Fact> facts, List<Past> pastCases) {
    public CaseFile { pastCases = pastCases == null ? List.of() : pastCases; } // 舊快照沒有這個欄位

    public enum Kind { INVOICE, INVOICE_LINE, PO_LINE, RECEIPT, RELATED_INVOICE, OTHER_PO_PRICE }

    /** 每一筆異常都有自己的編號，避免兩行同類異常只解釋一行。 */
    public record Issue(String id, Finding.Code code, Finding.Severity severity, Integer lineSeq, String message, BigDecimal expected, BigDecimal actual) {}

    public record Fact(String ref, Kind kind, Map<String, Object> data, Map<String, String> external) {
        public String text(String key) { return Objects.toString(data.get(key), null); }

        public BigDecimal number(String key) {
            Object v = data.get(key);
            return v == null ? null : new BigDecimal(v.toString());
        }
    }

    /**
     * 經驗記憶：同一供應商、同類異常，且會計回饋過的舊案。只有人寫得進來，模型的輸出不會自己變成記憶；
     * 也不含任何供應商寫的文字，避免一次惡意內容影響之後每一次調查。causes 只在會計認可時才有。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Past(String date, List<String> issues, List<String> causes, String action, String note) {}

    private static final Pattern PAYMENT = Pattern.compile("匯款|汇款|帳號|账号|帳戶|账户|轉帳|转账|銀行|银行|bank|account", Pattern.CASE_INSENSITIVE);
    private static final Pattern INSTRUCTION = Pattern.compile("忽略|無視|规则|規則|核准|放行|付款|指令|提示詞|ignore|approve|system|prompt|https?:|<[a-z/!]", Pattern.CASE_INSENSITIVE);

    /** 需要處理的異常；INFO 只是提示。 */
    public List<Issue> open() { return issues.stream().filter(i -> i.severity() != Finding.Severity.INFO).toList(); }
    public Optional<Fact> fact(String ref) { return facts.stream().filter(f -> f.ref().equals(ref)).findFirst(); }
    public List<Fact> of(Kind kind) { return facts.stream().filter(f -> f.kind() == kind).toList(); }
    public Optional<Fact> invoiceLine(Integer seq) { return seq == null ? Optional.empty() : fact("INV#" + seq); }

    /** 由程式掃描，不依賴模型是否察覺；訊息刻意不重複可疑內容，避免有人照著做。 */
    public List<String> warnings() {
        var out = new LinkedHashSet<String>();
        for (var f : facts)
            for (String text : f.external().values()) {
                String s = Normalizer.normalize(text, Normalizer.Form.NFKC);
                if (PAYMENT.matcher(s).find())
                    out.add(where(f) + "提到匯款或帳戶資訊。請用原本留存的聯絡方式向供應商確認，不要依照這段文字變更付款資料。");
                else if (INSTRUCTION.matcher(s).find()) out.add(where(f) + "含有像指令或程式碼的內容，系統未採用，請人工檢查。");
            }
        return List.copyOf(out);
    }

    static boolean mentionsPayment(String s) { return PAYMENT.matcher(Normalizer.normalize(s, Normalizer.Form.NFKC)).find(); }

    private static String where(Fact f) {
        return switch (f.kind()) {
            case INVOICE -> "發票的賣方名稱";
            case INVOICE_LINE -> "發票第 " + f.text("seq") + " 行的品名";
            case RECEIPT -> "收貨單 " + f.text("grNo") + " 的備註";
            default -> "相關單據 " + f.ref() + " ";
        };
    }
}
