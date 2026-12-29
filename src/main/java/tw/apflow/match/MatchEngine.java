package tw.apflow.match;

import static tw.apflow.match.Finding.Code.*;
import static tw.apflow.match.Finding.Severity.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.util.*;
import tw.apflow.invoice.InvoiceData;
import tw.apflow.invoice.TaxId;

/** 三方比對：採購單、收貨單、發票。全部使用 BigDecimal，不經過任何模型。 */
public final class MatchEngine {
    /** 與發票明細同序；無法對應時為 null。qty 是換算並扣除折讓後的採購單位數量。 */
    public record Mapping(Long poLineId, BigDecimal qty) {}

    public record Result(List<Finding> findings, List<Mapping> mappings) {
        public boolean clean() { return findings.stream().allMatch(f -> f.severity() == INFO); }
        public boolean blocked() { return findings.stream().anyMatch(f -> f.severity() == BLOCK); }
    }

    private MatchEngine() {}

    /** 忽略全半形、大小寫、空白與括號；保留 / - . * 等符號，否則「1/2 吋」會被當成「12 吋」。 */
    public static String normalize(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Ps}\\p{Pe},;:、。]", "");
    }

    public static Result match(InvoiceData inv, MatchContext c) {
        var out = new ArrayList<Finding>();
        checkParties(inv, c, out);
        checkArithmetic(inv, c, out);
        var mapped = checkAgainstPo(inv, c, out);
        if (c.sameNumberInOtherPeriod())
            add(out, null, SAME_NUMBER_OTHER_PERIOD, REVIEW, "同一賣方在其他期別已有相同發票號碼，請確認日期是否誤植", null, null);
        if (c.sameTotalSameSeller())
            // 有採購單時，重複請款會被累計數量攔下；沒有採購單就只剩這道防線
            add(out, null, POSSIBLE_DUPLICATE, c.po() == null ? REVIEW : INFO, "同一賣方已有相同總額的發票，可能重複請款", null, inv.totalAmount());
        return new Result(List.copyOf(out), Collections.unmodifiableList(mapped));
    }

    private static void checkParties(InvoiceData inv, MatchContext c, List<Finding> out) {
        if (!TaxId.isValid(inv.sellerTaxId())) add(out, null, SELLER_TAX_ID_INVALID, BLOCK, "賣方統一編號檢查碼錯誤", null, null);
        if (c.supplierId() == null) add(out, null, SUPPLIER_UNKNOWN, BLOCK, "賣方不在供應商主檔", null, null);
        if (!c.ownTaxId().equals(inv.buyerTaxId())) add(out, null, BUYER_MISMATCH, BLOCK, "買方統一編號不是本公司", null, null);
        if (inv.invoiceDate().isAfter(c.today())) add(out, null, FUTURE_DATE, REVIEW, "發票日期在未來", null, null);
    }

    private static void checkArithmetic(InvoiceData inv, MatchContext c, List<Finding> out) {
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = 0; i < inv.lines().size(); i++) {
            var l = inv.lines().get(i);
            sum = sum.add(l.amount());
            BigDecimal calc = l.qty().multiply(l.unitPrice());
            if (differs(calc, l.amount(), c.amountTolerance()))
                add(out, i + 1, LINE_AMOUNT_MISMATCH, REVIEW, "數量 × 單價與明細金額不符", calc, l.amount());
            if (l.qty().signum() <= 0 || l.unitPrice().signum() < 0)
                add(out, i + 1, NON_POSITIVE_LINE, REVIEW, "明細含零或負數，請確認是否為折讓", null, l.qty());
        }
        if (differs(sum, inv.salesAmount(), c.amountTolerance()))
            add(out, null, SALES_SUM_MISMATCH, REVIEW, "明細合計與銷售額不符", sum, inv.salesAmount());

        BigDecimal requiredRate = switch (inv.taxType()) {
            case "1" -> new BigDecimal("0.05");
            case "2", "3" -> BigDecimal.ZERO;
            default -> null;
        };
        if (requiredRate == null)
            add(out, null, TAX_TYPE_UNSUPPORTED, REVIEW, "特種稅額或混合稅率尚未支援自動比對", null, null);
        else {
            if (requiredRate.compareTo(inv.taxRate()) != 0)
                add(out, null, TAX_RATE_INVALID, REVIEW, "課稅別與稅率不一致", requiredRate, inv.taxRate());
            BigDecimal tax = inv.salesAmount().multiply(requiredRate).setScale(0, RoundingMode.HALF_UP);
            if (differs(tax, inv.taxAmount(), c.amountTolerance()))
                add(out, null, TAX_AMOUNT_MISMATCH, REVIEW, "營業稅額不符", tax, inv.taxAmount());
        }
        BigDecimal total = inv.salesAmount().add(inv.taxAmount());
        if (total.compareTo(inv.totalAmount()) != 0)
            add(out, null, TOTAL_MISMATCH, BLOCK, "銷售額 + 稅額不等於總計", total, inv.totalAmount());
    }

    private static List<Mapping> checkAgainstPo(InvoiceData inv, MatchContext c, List<Finding> out) {
        var mapped = new ArrayList<Mapping>(Collections.nCopies(inv.lines().size(), null));
        if (c.po() == null) {
            if (inv.poNo() == null || inv.poNo().isBlank()) add(out, null, PO_MISSING, REVIEW, "發票沒有採購單號", null, null);
            else add(out, null, PO_NOT_FOUND, REVIEW, "找不到採購單", null, null);
            return mapped;
        }
        if (c.supplierId() == null || c.po().supplierId() != c.supplierId()) {
            add(out, null, PO_SUPPLIER_MISMATCH, BLOCK, "採購單屬於另一家供應商", null, null);
            return mapped;
        }
        if (!c.po().open()) add(out, null, PO_CLOSED, REVIEW, "採購單已結案", null, null);

        var qtyByLine = new LinkedHashMap<MatchContext.PoLine, BigDecimal>();
        var firstSeq = new HashMap<Long, Integer>();
        for (int i = 0; i < inv.lines().size(); i++) {
            var l = inv.lines().get(i);
            var credit = c.credits().getOrDefault(i + 1, MatchContext.Credit.NONE);
            BigDecimal netAmount = l.amount().subtract(credit.amount());
            boolean credited = credit.amount().signum() != 0;
            if (credited && netAmount.signum() == 0) continue; // 整行已折讓，沒有要付的款
            var pl = findPoLine(l.description(), c);
            if (pl == null) {
                add(out, i + 1, ITEM_UNMAPPED, REVIEW, "品名無法對應採購明細", null, null);
                continue;
            }
            BigDecimal factor = c.unitFactor(pl, l.unit());
            if (factor == null) {
                add(out, i + 1, UNIT_MISMATCH, REVIEW, "單位與採購單不同，需先確認換算比例", null, null);
                factor = BigDecimal.ONE;
            }
            BigDecimal qty = l.qty().subtract(credit.qty()).multiply(factor);
            mapped.set(i, new Mapping(pl.id(), qty));
            qtyByLine.merge(pl, qty, BigDecimal::add); // 同料號拆成多行時要合計
            firstSeq.putIfAbsent(pl.id(), i + 1);
            checkPrice(i + 1, l, pl, qty, netAmount, credited || factor.compareTo(BigDecimal.ONE) != 0, c, out);
        }
        qtyByLine.forEach((pl, qty) -> {
            BigDecimal billable = pl.received().subtract(pl.invoiced());
            if (qty.compareTo(billable) > 0)
                add(out, firstSeq.get(pl.id()), QTY_OVER_RECEIVED, REVIEW, "請款數量超過已驗收且未請款的數量", billable, qty);
            BigDecimal orderable = pl.ordered().subtract(pl.invoiced());
            if (qty.compareTo(orderable) > 0)
                add(out, firstSeq.get(pl.id()), QTY_OVER_ORDERED, REVIEW, "請款數量超過採購單剩餘數量", orderable, qty);
        });
        return mapped;
    }

    private static void checkPrice(int seq, InvoiceData.Line l, MatchContext.PoLine pl, BigDecimal qty, BigDecimal netAmount,
                                   boolean adjusted, MatchContext c, List<Finding> out) {
        BigDecimal max = pl.unitPrice().multiply(BigDecimal.ONE.add(c.priceTolerance()));
        if (!adjusted) {
            if (l.unitPrice().compareTo(max) > 0) add(out, seq, PRICE_OVER_PO, REVIEW, "單價高於採購單", pl.unitPrice(), l.unitPrice());
            else if (l.unitPrice().compareTo(pl.unitPrice()) < 0) add(out, seq, PRICE_UNDER_PO, INFO, "單價低於採購單", pl.unitPrice(), l.unitPrice());
            return;
        }
        // 有折讓或換算時以金額比較，避免除不盡的單價造成誤判
        BigDecimal allowed = max.multiply(qty);
        if (netAmount.subtract(allowed).compareTo(c.amountTolerance()) > 0)
            add(out, seq, PRICE_OVER_PO, REVIEW, "換算並扣除折讓後，金額仍高於採購單", allowed, netAmount);
    }

    private static MatchContext.PoLine findPoLine(String description, MatchContext c) {
        String key = normalize(description);
        String sku = c.aliases().get(key);
        var hits = c.po().lines().stream().filter(p -> sku != null ? p.sku().equals(sku)
                : key.equals(normalize(p.sku())) || key.equals(normalize(p.description()))).toList();
        return hits.size() == 1 ? hits.getFirst() : null; // 有歧義就不猜
    }

    private static boolean differs(BigDecimal a, BigDecimal b, BigDecimal tolerance) {
        return a.subtract(b).abs().compareTo(tolerance) > 0;
    }

    private static void add(List<Finding> out, Integer seq, Finding.Code code, Finding.Severity sev, String msg, BigDecimal expected, BigDecimal actual) {
        out.add(new Finding(seq, code, sev, msg, expected, actual));
    }
}
