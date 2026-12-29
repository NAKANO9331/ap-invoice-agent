package tw.apflow.config;

import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** 缺少統編或密碼時直接啟動失敗，不提供預設密碼。 */
@Validated
@ConfigurationProperties("apflow")
public record ApflowProperties(
        @Pattern(regexp = "\\d{8}", message = "請設定 BUYER_TAX_ID（8 碼）") @NotNull String buyerTaxId,
        @Size(min = 12, message = "請設定 APP_USER_PASSWORD（至少 12 字元）") @NotNull String userPassword,
        @NotNull @PositiveOrZero BigDecimal priceTolerance,
        @NotNull @PositiveOrZero BigDecimal amountTolerance,
        @NotNull @jakarta.validation.Valid Jobs jobs, @NotNull @jakarta.validation.Valid Agent agent) {

    /** lease 必須大於一次調查可能花費的最長時間，否則任務會被重複執行（結果仍只會寫入一次）。 */
    public record Jobs(@Pattern(regexp = "rabbit|local") @NotNull String transport, @Min(1) int maxAttempts, @NotNull Duration pollInterval,
                       @NotNull Duration retryDelay, @NotNull Duration lease, @NotNull Duration redispatchAfter, @NotNull Duration outageWait, @Min(1) int workers) {}

    /** url 留空代表不用模型，調查改由規則產生。 */
    public record Agent(@NotNull String url, @NotNull String secret, @NotNull Duration timeout, boolean photos) {
        public boolean enabled() { return !url.isBlank(); }

        @AssertTrue(message = "設定 AGENT_URL 時，AGENT_SECRET 至少 32 字元")
        public boolean isSecretStrongEnough() { return !enabled() || secret.length() >= 32; }
    }
}
