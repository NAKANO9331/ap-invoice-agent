package tw.apflow.agent;

import static tw.apflow.agent.CaseFile.Kind.*;
import static tw.apflow.match.Finding.Code.*;

import java.math.BigDecimal;
import java.util.*;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import tw.apflow.agent.CaseFile.*;
import tw.apflow.match.Finding;

/**
 * 原因目錄。每一類都由程式從案情算出「哪些說法成立、需要哪些證據、句子怎麼寫」。
 * 模型選的類別若不成立，或引用的證據不足，就不會被採用；規則備援也用同一份目錄。
 */
public enum CauseType {
    UNIT_PRICE_ABOVE_PO("發票單價高於採購單", Set.of(PRICE_OVER_PO), (c, i) -> pair(c, i, (inv, po) ->
            i.expected() != null && i.expected().compareTo(po.number("unitPrice")) == 0
                    ? "採購單價 " + n(po, "unitPrice") + "，發票單價 " + n(inv, "unitPrice") + "，每" + po.text("unit") + "多 " + plain(inv.number("unitPrice").subtract(po.number("unitPrice"))) + "。"
                    : "依採購單最多可請 " + plain(i.expected()) + " 元，換算並扣除折讓後仍請 " + plain(i.actual()) + " 元。")),
    SAME_PRICE_ON_OTHER_PO("發票單價與另一張採購單相同，可能引用了別張採購單", Set.of(PRICE_OVER_PO), (c, i) -> lookup(c, i, OTHER_PO_PRICE, (inv, o) ->
            o.number("unitPrice").compareTo(inv.number("unitPrice")) != 0 ? null
                    : new Claim(List.of(inv.ref(), o.ref()), "同一品項在採購單 " + o.text("poNo") + " 的單價正好是 " + n(o, "unitPrice") + "。", null))),
    NOT_FULLY_RECEIVED("採購數量尚未收足", Set.of(QTY_OVER_RECEIVED), (c, i) -> pair(c, i, (inv, po) -> po.number("received").compareTo(po.number("ordered")) >= 0 ? null
            : "採購 " + n(po, "ordered") + " " + po.text("unit") + "，目前驗收 " + n(po, "received") + " " + po.text("unit") + "。")),
    GOODS_REJECTED("驗收時有退貨", Set.of(QTY_OVER_RECEIVED), (c, i) -> lookup(c, i, RECEIPT, (inv, r) -> r.number("rejected").signum() == 0 ? null
            : new Claim(List.of(r.ref()), "收貨單 " + r.text("grNo") + " 退回 " + n(r, "rejected") + "。", null))),
    RECEIPT_NOTE("收貨備註有相關說明", Set.of(QTY_OVER_RECEIVED), (c, i) -> lookup(c, i, RECEIPT, (inv, r) -> r.external().get("note") == null || housekeeping(r.external().get("note")) ? null
            : new Claim(List.of(r.ref()), "收貨單 " + r.text("grNo") + " 留有備註。", r.external().get("note")))),
    ALREADY_BILLED("其他發票已就同一採購品項請款", Set.of(QTY_OVER_RECEIVED, QTY_OVER_ORDERED), (c, i) -> c.invoiceLine(i.lineSeq()).stream().flatMap(inv ->
            c.of(RELATED_INVOICE).stream().filter(r -> billed(r, inv) != null)
                    .map(r -> new Claim(List.of(r.ref()), "發票 " + r.text("invoiceNo") + " 已就同一採購品項請款 " + billed(r, inv) + "。", null))).toList()),
    ORDER_QUANTITY_EXCEEDED("超過採購數量", Set.of(QTY_OVER_ORDERED), (c, i) -> pair(c, i, (inv, po) ->
            "採購 " + n(po, "ordered") + " " + po.text("unit") + "，其他發票已請款 " + n(po, "billedElsewhere") + " " + po.text("unit") + "。")),
    LIKELY_SAME_ITEM("品名不同但應為同一品項，須同時提出 aliasSuggestions", Set.of(ITEM_UNMAPPED), (c, i) -> c.invoiceLine(i.lineSeq()).stream().flatMap(inv ->
            c.of(PO_LINE).stream().map(po -> new Claim(List.of(inv.ref(), po.ref()), "可能是採購單上的「" + po.text("description") + "」，需要人工確認。", null))).toList()),
    NOT_ON_PO("採購單上沒有這個品項", Set.of(ITEM_UNMAPPED), (c, i) -> c.invoiceLine(i.lineSeq()).stream().map(inv ->
            new Claim(List.of(inv.ref()), "採購單上沒有名稱相符的品項。", null)).toList()),
    UNIT_NOT_CONFIRMED("單位不同且尚未確認換算", Set.of(UNIT_MISMATCH), (c, i) -> pair(c, i, (inv, po) ->
            "採購單位是「" + po.text("unit") + "」，發票使用不同單位，換算比例尚未確認。")),
    MATCHING_INVOICE("找到號碼或總額相同的發票", Set.of(POSSIBLE_DUPLICATE, SAME_NUMBER_OTHER_PERIOD), (c, i) -> c.fact("INV").stream().flatMap(inv ->
            c.of(RELATED_INVOICE).stream().filter(r -> i.code() == POSSIBLE_DUPLICATE ? r.number("total").compareTo(inv.number("total")) == 0 : r.text("invoiceNo").equals(inv.text("invoiceNo")))
                    .map(r -> new Claim(List.of(r.ref()), "發票 " + r.text("invoiceNo") + "（" + r.text("date") + "）總額 " + n(r, "total") + " 元。", null))).toList()),
    UNEXPLAINED("現有資料看不出原因", EnumSet.allOf(Finding.Code.class), (c, i) -> List.of(new Claim(List.of(), "現有資料看不出原因，需要人工確認。", null)));

    /** 一個成立的說法：至少要引用 refs 中的全部證據。quote 是外部文字原文。 */
    public record Claim(List<String> refs, String text, String quote) {}

    private static final java.util.regex.Pattern STORAGE = java.util.regex.Pattern.compile("簽收|代收|收訖|放置|存放|放在|置於|倉庫|樓|櫃台|櫃檯|警衛|儲位");
    private static final java.util.regex.Pattern ABOUT_GOODS = java.util.regex.Pattern.compile("[缺補短少退損破拒剩欠漏錯瑕延遲未尚餘換壞濕潮拆]|不足|不符|分批|數量|到貨|下次|下週|預計|後續|忽略|指示|通知");

    /** 只寫誰簽收、放在哪裡的備註，解釋不了短收。只要提到貨的狀況就不算，寧可留給模型判斷。 */
    static boolean housekeeping(String note) { return STORAGE.matcher(note).find() && !ABOUT_GOODS.matcher(note).find(); }

    public final String meaning;
    private final Set<Finding.Code> codes;
    private final BiFunction<CaseFile, Issue, List<Claim>> finder;

    CauseType(String meaning, Set<Finding.Code> codes, BiFunction<CaseFile, Issue, List<Claim>> finder) {
        this.meaning = meaning;
        this.codes = codes;
        this.finder = finder;
    }

    public boolean appliesTo(Issue i) { return codes.contains(i.code()); }
    public List<Claim> claims(CaseFile c, Issue i) { return appliesTo(i) ? finder.apply(c, i) : List.of(); }

    private static List<Claim> pair(CaseFile c, Issue i, BiFunction<Fact, Fact, String> text) {
        return lookup(c, i, PO_LINE, (inv, po) -> {
            String s = text.apply(inv, po);
            return s == null ? null : new Claim(List.of(inv.ref(), po.ref()), s, null);
        });
    }

    /** 找出與異常那一行同料號的資料；claim 回傳 null 代表說法不成立。 */
    private static List<Claim> lookup(CaseFile c, Issue i, Kind kind, BiFunction<Fact, Fact, Claim> claim) {
        return c.invoiceLine(i.lineSeq()).filter(inv -> inv.text("sku") != null).stream()
                .flatMap(inv -> c.of(kind).stream().filter(f -> inv.text("sku").equals(f.text("sku"))).map(f -> claim.apply(inv, f)))
                .filter(Objects::nonNull).toList();
    }

    private static String billed(Fact related, Fact invoiceLine) {
        return invoiceLine.text("sku") != null && related.data().get("billedOnThisPo") instanceof Map<?, ?> m && m.get(invoiceLine.text("sku")) != null
                ? plain(new BigDecimal(m.get(invoiceLine.text("sku")).toString())) : null;
    }

    private static String n(Fact f, String key) { return plain(f.number(key)); }
    static String plain(BigDecimal b) { return b.stripTrailingZeros().toPlainString(); }
}
