package tw.apflow.match;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/** 比對所需的全部外部狀態。引擎是純函式，不碰資料庫，所以能大量單元測試。 */
public record MatchContext(String ownTaxId, LocalDate today, BigDecimal priceTolerance, BigDecimal amountTolerance,
                           Long supplierId, Po po, Map<String, String> aliases,
                           Map<String, BigDecimal> unitFactors, Map<Integer, Credit> credits,
                           boolean sameNumberInOtherPeriod, boolean sameTotalSameSeller) {
    /** 某明細累計折讓的數量（發票單位）與未稅金額。 */
    public record Credit(BigDecimal qty, BigDecimal amount) {
        public static final Credit NONE = new Credit(BigDecimal.ZERO, BigDecimal.ZERO);
    }

    /** 1 個發票單位等於幾個採購單位；沒有經人工確認的換算時回傳 null。 */
    public BigDecimal unitFactor(PoLine line, String invoiceUnit) {
        if (invoiceUnit == null) return null;
        String unit = MatchEngine.normalize(invoiceUnit);
        return unit.equals(MatchEngine.normalize(line.unit())) ? BigDecimal.ONE : unitFactors.get(line.sku() + "|" + unit);
    }

    public record Po(String poNo, long supplierId, boolean open, List<PoLine> lines) {}

    /** invoiced：其他「未退件」發票已占用的數量（採購單位、已扣折讓），部分交貨、分批開票時必須扣除。 */
    public record PoLine(long id, String sku, String description, String unit, BigDecimal ordered, BigDecimal unitPrice,
                         BigDecimal received, BigDecimal invoiced) {}
}
