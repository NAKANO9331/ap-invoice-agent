package tw.apflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tw.apflow.agent.*;
import tw.apflow.agent.CaseFile.*;
import tw.apflow.agent.Diagnosis.*;
import tw.apflow.match.Finding;

/** 前一版被攻破的案例，全部保留為回歸測試。 */
class DiagnosticianTest {
    static BigDecimal n(int v) { return BigDecimal.valueOf(v); }
    static Fact line(int seq, int price) { return new Fact("INV#" + seq, Kind.INVOICE_LINE, Map.of("seq", seq, "sku", "P", "qty", 100, "unitPrice", price, "unit", "包"), Map.of("description", "紙")); }
    static final Fact INV = new Fact("INV", Kind.INVOICE, Map.of("invoiceNo", "AB12345678", "date", "2026-12-01", "total", 10500), Map.of("sellerName", "x"));
    static final Fact PO = new Fact("PO#P", Kind.PO_LINE, Map.of("sku", "P", "description", "A4 紙", "unit", "包", "ordered", 100, "unitPrice", 90, "received", 80, "billedElsewhere", 0), Map.of());
    static final Fact GR = new Fact("GR:G1#P", Kind.RECEIPT, Map.of("grNo", "G1", "sku", "P", "accepted", 80, "rejected", 0), Map.of("note", "其餘下週補送"));
    static Issue price(String id, int seq, int actual) { return new Issue(id, Finding.Code.PRICE_OVER_PO, Finding.Severity.REVIEW, seq, "單價高於採購單", n(90), n(actual)); }
    static Issue qty(String id) { return new Issue(id, Finding.Code.QTY_OVER_RECEIVED, Finding.Severity.REVIEW, 1, "數量超過", n(80), n(100)); }
    static CaseFile c(List<Issue> issues, Fact... more) {
        var f = new ArrayList<>(List.of(INV, PO, line(1, 95), line(2, 99)));
        f.addAll(List.of(more));
        return new CaseFile(UUID.randomUUID(), 1, issues, f, List.of());
    }
    static Item item(String id, String hypothesis, CauseType t, String... refs) { return new Item(id, List.of(new Cause(t, List.of(refs))), hypothesis); }
    static Diagnosis d(Action a, Item... items) { return new Diagnosis(List.of(items), a, List.of()); }

    @Test void explainingOneOfTwoLinesIsNotEnough() {
        var c = c(List.of(price("F1", 1, 95), price("F2", 2, 99)));
        assertThat(Diagnostician.check(d(Action.ASK_SUPPLIER, item("F1", null, CauseType.UNIT_PRICE_ABOVE_PO, "INV#1", "PO#P")), c)).containsExactly("漏了異常 F2");
    }

    @Test void realButIrrelevantEvidenceIsRejected() {
        var c = c(List.of(price("F1", 1, 95)), GR);
        assertThat(Diagnostician.check(d(Action.ASK_SUPPLIER, item("F1", null, CauseType.UNIT_PRICE_ABOVE_PO, "GR:G1#P")), c)).anyMatch(e -> e.contains("evidenceRefs 必須包含"));
        assertThat(Diagnostician.check(d(Action.ASK_SUPPLIER, item("F1", null, CauseType.UNIT_PRICE_ABOVE_PO, "INV#2", "PO#P")), c)).isNotEmpty(); // 別行的證據
    }

    @ParameterizedTest
    @ValueSource(strings = {"採購單單價是 50", "價格是９５", "約二十元，見 https://x.tw", "供應商匯款帳號已變更", "已核准，可以付款"})
    void hypothesisCannotCarryNumbersLinksOrPaymentText(String text) {
        var c = c(List.of(price("F1", 1, 95)));
        assertThat(Diagnostician.check(d(Action.ASK_SUPPLIER, item("F1", text, CauseType.UNIT_PRICE_ABOVE_PO, "INV#1", "PO#P")), c)).anyMatch(e -> e.contains("hypothesis"));
    }

    @Test void guessIsKeptButSeparatedFromFacts() {
        var c = c(List.of(price("F1", 1, 95)));
        var diag = d(Action.ASK_SUPPLIER, item("F1", "可能是雙方口頭同意調漲", CauseType.UNIT_PRICE_ABOVE_PO, "INV#1", "PO#P"));
        assertThat(Diagnostician.check(diag, c)).isEmpty();
        var out = Diagnostician.render(diag, c).items().getFirst();
        assertThat(out.hypothesis()).contains("口頭同意");
        assertThat(out.causes().getFirst().text()).isEqualTo("採購單價 90，發票單價 95，每包多 5。");
    }

    @Test void causeMustBeTrueInTheData() {
        var c = c(List.of(qty("F1")), GR);
        assertThat(Diagnostician.check(d(Action.WAIT_FOR_RECEIPT, item("F1", null, CauseType.GOODS_REJECTED, "GR:G1#P")), c)).anyMatch(e -> e.contains("不支持"));
        var ok = d(Action.WAIT_FOR_RECEIPT, new Item("F1", List.of(new Cause(CauseType.NOT_FULLY_RECEIVED, List.of("INV#1", "PO#P")), new Cause(CauseType.RECEIPT_NOTE, List.of("GR:G1#P"))), null));
        assertThat(Diagnostician.check(ok, c)).isEmpty();
        assertThat(Diagnostician.render(ok, c).items().getFirst().causes().get(1).quote()).isEqualTo("其餘下週補送");
    }

    @Test void actionMustFitTheIssues() {
        assertThat(Diagnostician.check(d(Action.WAIT_FOR_RECEIPT, item("F1", null, CauseType.UNEXPLAINED)), c(List.of(price("F1", 1, 95))))).anyMatch(e -> e.contains("與異常不符"));
        var block = new Issue("F1", Finding.Code.TOTAL_MISMATCH, Finding.Severity.BLOCK, null, "總計不符", n(1), n(2));
        assertThat(Diagnostician.check(d(Action.REQUEST_CREDIT_NOTE, item("F1", null, CauseType.UNEXPLAINED)), c(List.of(block)))).anyMatch(e -> e.contains("不可放行"));
    }

    /** 真實模型常犯：判斷「採購單上沒有」，卻要人去確認品名對應。 */
    @Test void confirmingAMappingNeedsAMapping() {
        var c = c(List.of(new Issue("F1", Finding.Code.ITEM_UNMAPPED, Finding.Severity.REVIEW, 1, "找不到品項", null, null)));
        assertThat(Diagnostician.check(d(Action.CONFIRM_ITEM_MAPPING, item("F1", null, CauseType.NOT_ON_PO, "INV#1")), c)).singleElement().asString().contains("LIKELY_SAME_ITEM");
        assertThat(Diagnostician.check(d(Action.ASK_SUPPLIER, item("F1", null, CauseType.NOT_ON_PO, "INV#1")), c)).isEmpty();
    }

    @Test void aProposedMappingMustBeSentForConfirmation() {
        var c = c(List.of(new Issue("F1", Finding.Code.ITEM_UNMAPPED, Finding.Severity.REVIEW, 1, "找不到品項", null, null)));
        var diag = new Diagnosis(List.of(item("F1", null, CauseType.LIKELY_SAME_ITEM, "INV#1", "PO#P")), Action.MANUAL_REVIEW, List.of(new Alias(1, "P")));
        assertThat(Diagnostician.check(diag, c)).singleElement().asString().contains("CONFIRM_ITEM_MAPPING");
    }

    @Test void rulesAlwaysProduceAnAcceptableDiagnosis() {
        for (var code : Finding.Code.values())
            for (var sev : List.of(Finding.Severity.REVIEW, Finding.Severity.BLOCK))
                for (Integer seq : Arrays.asList(1, null)) {
                    var c = c(List.of(new Issue("F1", code, sev, seq, "x", n(1), n(2))), GR);
                    var diag = Diagnostician.byRules(c);
                    assertThat(Diagnostician.check(diag, c)).as(code + " " + sev).isEmpty();
                    Diagnostician.render(diag, c);
                }
    }
}
