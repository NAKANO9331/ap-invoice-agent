package tw.apflow.invoice;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** 已結構化的發票內容。長度與精度對齊財政部 MIG 4.0 的欄位定義。 */
public record InvoiceData(
        @NotNull @Pattern(regexp = "[A-Z]{2}[0-9]{8}", message = "須為 2 碼大寫英文 + 8 碼數字") String invoiceNo,
        @NotNull LocalDate invoiceDate,
        @NotNull @Pattern(regexp = "[0-9]{8}") String sellerTaxId,
        @NotBlank @Size(max = 60) String sellerName,
        @NotNull @Pattern(regexp = "[0-9]{8,10}") String buyerTaxId,
        @Size(max = 20) String poNo,
        @NotNull @PositiveOrZero @Digits(integer = 13, fraction = 0) BigDecimal salesAmount,
        @NotNull @Pattern(regexp = "[1-49]") String taxType,
        @NotNull @DecimalMin("0") @DecimalMax("1") @Digits(integer = 1, fraction = 4) BigDecimal taxRate,
        @NotNull @PositiveOrZero @Digits(integer = 13, fraction = 0) BigDecimal taxAmount,
        @NotNull @PositiveOrZero @Digits(integer = 13, fraction = 0) BigDecimal totalAmount,
        @NotEmpty @Size(max = 9999) List<@Valid @NotNull Line> lines) {

    public record Line(
            @NotBlank @Size(max = 500) String description,
            @Size(max = 6) String unit,
            @NotNull @Digits(integer = 13, fraction = 7) BigDecimal qty,
            @NotNull @Digits(integer = 13, fraction = 7) BigDecimal unitPrice,
            @NotNull @Digits(integer = 13, fraction = 7) BigDecimal amount) {}

    /** 發票字軌以雙月為一期，回傳該期第一個月，例如 202611。 */
    public int period() {
        int m = invoiceDate.getMonthValue();
        return invoiceDate.getYear() * 100 + (m % 2 == 0 ? m - 1 : m);
    }
}
