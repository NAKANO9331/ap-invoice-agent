package tw.apflow;

import static org.assertj.core.api.Assertions.assertThat;
import static tw.apflow.match.Finding.Code.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tw.apflow.invoice.*;
import tw.apflow.match.*;

class MatchEngineTest {
    static BigDecimal n(String s) { return new BigDecimal(s); }

    static InvoiceData invoice(String qty, String price, String amount, String sales, String tax, String total, String desc) {
        return new InvoiceData("AB12345678", LocalDate.of(2026, 12, 1), "04595257", "測試供應商", "12345675", "PO-1",
                n(sales), "1", n("0.05"), n(tax), n(total), List.of(new InvoiceData.Line(desc, "包", n(qty), n(price), n(amount))));
    }

    static MatchContext ctx(String received, String invoiced, Map<String, String> aliases) {
        var line = new MatchContext.PoLine(7, "PAPER-A4", "A4 影印紙 80g", "包", n("100"), n("90"), n(received), n(invoiced));
        return new MatchContext("12345675", LocalDate.of(2026, 12, 28), BigDecimal.ZERO, BigDecimal.ONE, 1L,
                new MatchContext.Po("PO-1", 1, true, List.of(line)), aliases, Map.of("PAPER-A4|箱", n("10")), Map.of(), false, false);
    }

    static List<Finding.Code> codes(InvoiceData d, MatchContext c) { return MatchEngine.match(d, c).findings().stream().map(Finding::code).toList(); }

    @Test void cleanInvoiceMatches() {
        var r = MatchEngine.match(invoice("100", "90", "9000", "9000", "450", "9450", "Ａ４影印紙(80G)"), ctx("100", "0", Map.of()));
        assertThat(r.findings()).isEmpty();
        assertThat(r.mappings()).containsExactly(new MatchEngine.Mapping(7L, n("100")));
    }

    @Test void partialDeliveriesCannotBeBilledTwice() {
        assertThat(codes(invoice("50", "90", "4500", "4500", "225", "4725", "A4影印紙80g"), ctx("60", "40", Map.of()))).containsExactly(QTY_OVER_RECEIVED);
        assertThat(codes(invoice("20", "90", "1800", "1800", "90", "1890", "A4影印紙80g"), ctx("60", "40", Map.of()))).isEmpty();
    }

    @Test void splitLinesAreSummedBeforeQuantityCheck() {
        var one = new InvoiceData.Line("PAPER-A4", "包", n("40"), n("90"), n("3600"));
        var d = new InvoiceData("AB12345678", LocalDate.of(2026, 12, 1), "04595257", "x", "12345675", "PO-1", n("7200"), "1", n("0.05"), n("360"), n("7560"), List.of(one, one));
        assertThat(codes(d, ctx("60", "0", Map.of()))).containsExactly(QTY_OVER_RECEIVED);
    }

    @Test void priceTaxAndTotalErrorsAreCaught() {
        assertThat(codes(invoice("100", "95", "9500", "9500", "475", "9975", "PAPER-A4"), ctx("100", "0", Map.of()))).containsExactly(PRICE_OVER_PO);
        assertThat(codes(invoice("100", "90", "9000", "9000", "500", "9500", "PAPER-A4"), ctx("100", "0", Map.of()))).containsExactly(TAX_AMOUNT_MISMATCH);
        var total = MatchEngine.match(invoice("100", "90", "9000", "9000", "450", "9950", "PAPER-A4"), ctx("100", "0", Map.of()));
        assertThat(total.blocked()).isTrue();
    }

    @Test void unknownDescriptionIsNeverGuessedButConfirmedAliasWorks() {
        var d = invoice("100", "90", "9000", "9000", "450", "9450", "多功能紙");
        assertThat(codes(d, ctx("100", "0", Map.of()))).containsExactly(ITEM_UNMAPPED);
        assertThat(codes(d, ctx("100", "0", Map.of(MatchEngine.normalize("多功能紙"), "PAPER-A4")))).isEmpty();
    }

    static MatchContext credit(String qty, String amount) {
        var c = ctx("100", "0", Map.of());
        return new MatchContext(c.ownTaxId(), c.today(), c.priceTolerance(), c.amountTolerance(), c.supplierId(), c.po(), c.aliases(), c.unitFactors(),
                Map.of(1, new MatchContext.Credit(n(qty), n(amount))), false, false);
    }

    @Test void creditNoteResolvesOverpricingAndExcessQuantity() {
        var over = invoice("100", "95", "9500", "9500", "475", "9975", "PAPER-A4");
        assertThat(codes(over, credit("0", "500"))).isEmpty();
        assertThat(codes(over, credit("0", "499"))).isEmpty(); // 一元容差
        assertThat(codes(over, credit("0", "400"))).containsExactly(PRICE_OVER_PO);
        assertThat(codes(invoice("110", "90", "9900", "9900", "495", "10395", "PAPER-A4"), credit("10", "900"))).isEmpty();
    }

    @Test void confirmedUnitConversionAppliesToQuantityAndPrice() {
        var box = new InvoiceData.Line("PAPER-A4", "箱", n("3"), n("900"), n("2700"));
        var d = new InvoiceData("AB12345678", LocalDate.of(2026, 12, 1), "04595257", "x", "12345675", "PO-1", n("2700"), "1", n("0.05"), n("135"), n("2835"), List.of(box));
        assertThat(codes(d, ctx("30", "0", Map.of()))).isEmpty();
        assertThat(codes(d, ctx("29", "0", Map.of()))).containsExactly(QTY_OVER_RECEIVED);
    }

    @Test void meaningfulPunctuationIsKept() {
        assertThat(MatchEngine.normalize("1/2 吋螺絲")).isNotEqualTo(MatchEngine.normalize("12 吋螺絲"));
    }

    @ParameterizedTest
    @CsvSource({"04595257,true", "10458575,true", "12345675,true", "12345670,true", "12345678,false", "1234567,false", "1234567a,false"})
    void taxIdChecksum(String id, boolean valid) { assertThat(TaxId.isValid(id)).isEqualTo(valid); }

    @ParameterizedTest
    @CsvSource({"2026-11-01,202611", "2026-12-31,202611", "2027-01-01,202701"})
    void periodIsBimonthly(LocalDate date, int period) {
        assertThat(new InvoiceData("AB12345678", date, "", "", "", null, null, null, null, null, null, List.of()).period()).isEqualTo(period);
    }
}
