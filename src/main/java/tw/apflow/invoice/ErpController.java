package tw.apflow.invoice;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tw.apflow.job.*;

/** ERP 匯入邊界：供應商、採購單、收貨單以 ERP 為準，會計與 Agent 都不能從這裡修改。 */
@RestController
@RequestMapping("/api/erp")
@Transactional
public class ErpController {
    public record Supplier(@NotNull @Pattern(regexp = "[0-9]{8}") String taxId, @NotBlank String name, @Email String email) {}
    public record PoLine(@NotBlank String sku, @NotBlank String description, @NotBlank String unit,
                         @NotNull @Positive BigDecimal qty, @NotNull @PositiveOrZero BigDecimal unitPrice) {}
    public record Po(@NotBlank @Size(max = 20) String poNo, @NotBlank String supplierTaxId, @NotEmpty List<@Valid PoLine> lines) {}
    public record GrLine(@NotBlank String sku, @NotNull @PositiveOrZero BigDecimal accepted, @PositiveOrZero BigDecimal rejected, String note) {}
    public record Gr(@NotBlank String grNo, @NotBlank String poNo, @NotNull LocalDate receivedOn, @NotEmpty List<@Valid GrLine> lines) {}

    private final JdbcClient db;

    private final JobRepository jobs;

    public ErpController(JdbcClient db, JobRepository jobs) {
        this.db = db;
        this.jobs = jobs;
    }

    @PostMapping("/suppliers") @ResponseStatus(HttpStatus.CREATED)
    public void supplier(@RequestBody @Valid Supplier s) {
        if (!TaxId.isValid(s.taxId())) throw new IllegalArgumentException("統一編號檢查碼錯誤");
        db.sql("insert into supplier (tax_id, name, email) values (?,?,?)").params(java.util.Arrays.asList(s.taxId(), s.name(), s.email())).update();
    }

    @PostMapping("/purchase-orders") @ResponseStatus(HttpStatus.CREATED)
    public void po(@RequestBody @Valid Po p) {
        Long supplier = db.sql("select id from supplier where tax_id = ?").param(p.supplierTaxId()).query(Long.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("供應商不存在"));
        long id = db.sql("insert into purchase_order (po_no, supplier_id) values (?,?) returning id").params(p.poNo(), supplier).query(Long.class).single();
        for (var l : p.lines())
            db.sql("insert into po_line (po_id, sku, description, unit, qty, unit_price) values (?,?,?,?,?,?)")
                    .params(id, l.sku(), l.description(), l.unit(), l.qty(), l.unitPrice()).update();
    }

    @PostMapping("/goods-receipts") @ResponseStatus(HttpStatus.CREATED)
    public void gr(@RequestBody @Valid Gr g) {
        // 與發票比對使用同一把鎖
        Long po = db.sql("select id from purchase_order where po_no = ? for update").param(g.poNo()).query(Long.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("採購單不存在"));
        long id = db.sql("insert into goods_receipt (gr_no, po_id, received_on) values (?,?,?) returning id").params(g.grNo(), po, g.receivedOn()).query(Long.class).single();
        for (var l : g.lines()) {
            Long line = db.sql("select id from po_line where po_id = ? and sku = ?").params(po, l.sku()).query(Long.class).optional()
                    .orElseThrow(() -> new IllegalArgumentException("料號不在採購單內：" + l.sku()));
            db.sql("insert into goods_receipt_line (gr_id, po_line_id, qty_accepted, qty_rejected, note) values (?,?,?,?,?)")
                    .params(java.util.Arrays.asList(id, line, l.accepted(), l.rejected() == null ? BigDecimal.ZERO : l.rejected(), l.note())).update();
        }
        // 與收貨同一交易寫入，收貨成功就一定會重算
        db.sql("select id from invoice where po_no = ? and status = 'EXCEPTION'").param(g.poNo()).query(java.util.UUID.class).list()
                .forEach(invoice -> jobs.enqueue(Job.Type.REMATCH, invoice, "system"));
    }
}
