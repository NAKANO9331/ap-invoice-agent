package tw.apflow.agent;

import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Component;
import org.springframework.util.MimeType;
import tw.apflow.invoice.TaxId;

/** 從照片擷取草稿。讀不到的欄位必須為 null，並由程式找出可疑處，交給人核對。 */
@Component
public class InvoiceExtractor {
    public record Line(String description, String unit, BigDecimal qty, BigDecimal unitPrice, BigDecimal amount) {}
    public record Fields(String invoiceNo, String invoiceDate, String sellerTaxId, String sellerName, String buyerTaxId, String poNo,
                         BigDecimal salesAmount, String taxType, BigDecimal taxRate, BigDecimal taxAmount, BigDecimal totalAmount, List<Line> lines) {}
    public record Draft(Fields fields, List<String> warnings) {}

    private final AgentClient agent;

    InvoiceExtractor(AgentClient agent) { this.agent = agent; }

    public boolean enabled() { return agent.readsPhotos(); }

    public Draft extract(byte[] image, MimeType type) {
        Fields f = agent.extract(image, type.toString());
        return new Draft(f, warnings(f));
    }

    static List<String> warnings(Fields f) {
        if (f == null) return List.of("模型沒有回傳內容");
        var w = new ArrayList<String>();
        if (f.invoiceNo() == null || !f.invoiceNo().matches("[A-Z]{2}[0-9]{8}")) w.add("發票號碼缺漏或格式錯誤");
        if (f.invoiceDate() == null) w.add("缺少發票日期");
        if (!TaxId.isValid(f.sellerTaxId())) w.add("賣方統編檢查碼錯誤，可能看錯數字");
        if (!TaxId.isValid(f.buyerTaxId())) w.add("買方統編檢查碼錯誤，可能看錯數字");
        if (f.salesAmount() == null || f.taxAmount() == null || f.totalAmount() == null) w.add("金額不完整");
        else if (f.salesAmount().add(f.taxAmount()).compareTo(f.totalAmount()) != 0) w.add("銷售額 + 稅額 ≠ 總計，可能看錯數字");
        if (f.lines() == null || f.lines().isEmpty()) w.add("沒有讀到明細");
        else for (int i = 0; i < f.lines().size(); i++) {
            var l = f.lines().get(i);
            if (l.qty() == null || l.unitPrice() == null || l.amount() == null) w.add("第 " + (i + 1) + " 行不完整");
            else if (l.qty().multiply(l.unitPrice()).subtract(l.amount()).abs().compareTo(BigDecimal.ONE) > 0) w.add("第 " + (i + 1) + " 行數量 × 單價 ≠ 金額");
        }
        return w;
    }
}
