package tw.apflow.invoice;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** 折讓單。數量使用發票單位；只調整價格時數量填 0。金額皆為未稅。 */
public record CreditNote(@NotBlank @Size(max = 16) String allowanceNo, @NotNull LocalDate issuedOn,
                         @NotNull @PositiveOrZero @Digits(integer = 13, fraction = 0) BigDecimal taxAmount,
                         @NotEmpty List<@Valid @NotNull Line> lines) {
    public record Line(@Positive int lineSeq, @NotNull @PositiveOrZero @Digits(integer = 13, fraction = 7) BigDecimal qty,
                       @NotNull @Positive @Digits(integer = 13, fraction = 0) BigDecimal amount) {}
}
