package tw.apflow.invoice;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;
import tw.apflow.config.ApflowProperties;
import tw.apflow.match.*;

@Repository
public class InvoiceRepository {
    public enum Status { MATCHED, EXCEPTION, APPROVED, REJECTED, PAYMENT_REQUESTED }

    public record Stored(UUID id, Status status, int version, String createdBy, String source, UUID documentId, InvoiceData data) {}

    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private final JdbcClient db;
    private final JsonMapper json;
    private final ApflowProperties props;

    public InvoiceRepository(JdbcClient db, JsonMapper json, ApflowProperties props) {
        this.db = db;
        this.json = json;
        this.props = props;
    }

    /** 同一採購單的入帳、重算與核准必須排隊，否則兩張發票會同時看到相同的「剩餘數量」。 */
    public void lockPo(String poNo) {
        if (poNo != null) db.sql("select id from purchase_order where po_no = ? for update").param(poNo).query(Long.class).optional();
    }

    public Optional<Stored> find(UUID id, boolean lock) {
        return db.sql("select * from invoice where id = ?" + (lock ? " for update" : "")).param(id).query((rs, n) -> {
            var lines = db.sql("select * from invoice_line where invoice_id = ? order by seq").param(id)
                    .query((l, i) -> new InvoiceData.Line(l.getString("description"), l.getString("unit"),
                            strip(l.getBigDecimal("qty")), strip(l.getBigDecimal("unit_price")),
                            strip(l.getBigDecimal("amount")))).list();
            return new Stored(id, Status.valueOf(rs.getString("status")), rs.getInt("version"), rs.getString("created_by"),
                    rs.getString("source"), rs.getObject("document_id", UUID.class),
                    new InvoiceData(rs.getString("invoice_no"), rs.getObject("invoice_date", LocalDate.class),
                            rs.getString("seller_tax_id"), rs.getString("seller_name"), rs.getString("buyer_tax_id"),
                            rs.getString("po_no"), rs.getBigDecimal("sales_amount"), rs.getString("tax_type"),
                            rs.getBigDecimal("tax_rate"), rs.getBigDecimal("tax_amount"), rs.getBigDecimal("total_amount"), lines));
        }).optional();
    }

    public Optional<UUID> findActiveDuplicate(InvoiceData d) {
        return db.sql("select id from invoice where seller_tax_id = ? and invoice_no = ? and period = ? and status <> 'REJECTED'")
                .params(d.sellerTaxId(), d.invoiceNo(), d.period()).query(UUID.class).optional();
    }

    public MatchContext context(InvoiceData d, UUID self) {
        UUID me = self == null ? new UUID(0, 0) : self;
        Long supplierId = db.sql("select id from supplier where tax_id = ?").param(d.sellerTaxId()).query(Long.class).optional().orElse(null);
        var aliases = new HashMap<String, String>();
        if (supplierId != null)
            db.sql("select normalized_description, sku from supplier_item_alias where supplier_id = ?").param(supplierId)
                    .query((rs, n) -> aliases.put(rs.getString(1), rs.getString(2))).list();
        var units = new HashMap<String, BigDecimal>();
        if (supplierId != null)
            db.sql("select sku, from_unit, factor from supplier_unit_conversion where supplier_id = ?").param(supplierId)
                    .query((rs, n) -> units.put(rs.getString(1) + "|" + rs.getString(2), rs.getBigDecimal(3))).list();
        var credits = new HashMap<Integer, MatchContext.Credit>();
        db.sql("select l.line_seq, sum(l.qty), sum(l.amount) from credit_note c join credit_note_line l on l.credit_note_id = c.id where c.invoice_id = ? group by 1")
                .param(me).query((rs, n) -> credits.put(rs.getInt(1), new MatchContext.Credit(rs.getBigDecimal(2), rs.getBigDecimal(3)))).list();
        MatchContext.Po po = d.poNo() == null ? null : db.sql("select * from purchase_order where po_no = ?").param(d.poNo())
                .query((rs, n) -> new MatchContext.Po(d.poNo(), rs.getLong("supplier_id"), "OPEN".equals(rs.getString("status")),
                        poLines(rs.getLong("id"), me))).optional().orElse(null);
        boolean otherPeriod = exists("select exists(select 1 from invoice where seller_tax_id = ? and invoice_no = ? and period <> ? and id <> ? and status <> 'REJECTED')",
                d.sellerTaxId(), d.invoiceNo(), d.period(), me);
        boolean sameTotal = exists("select exists(select 1 from invoice where seller_tax_id = ? and total_amount = ? and invoice_no <> ? and id <> ? and status <> 'REJECTED')",
                d.sellerTaxId(), d.totalAmount(), d.invoiceNo(), me);
        return new MatchContext(props.buyerTaxId(), LocalDate.now(TAIPEI), props.priceTolerance(), props.amountTolerance(),
                supplierId, po, aliases, units, credits, otherPeriod, sameTotal);
    }

    private List<MatchContext.PoLine> poLines(long poId, UUID excludeInvoice) {
        return db.sql("""
                select pl.*,
                  coalesce((select sum(g.qty_accepted) from goods_receipt_line g where g.po_line_id = pl.id), 0) received,
                  coalesce((select sum(il.matched_qty) from invoice_line il join invoice i on i.id = il.invoice_id
                            where il.po_line_id = pl.id and i.status <> 'REJECTED' and i.id <> ?), 0) invoiced
                from po_line pl where pl.po_id = ? order by pl.id""").params(excludeInvoice, poId)
                .query((rs, n) -> new MatchContext.PoLine(rs.getLong("id"), rs.getString("sku"), rs.getString("description"),
                        rs.getString("unit"), rs.getBigDecimal("qty"), rs.getBigDecimal("unit_price"),
                        rs.getBigDecimal("received"), rs.getBigDecimal("invoiced"))).list();
    }

    private boolean exists(String sql, Object... params) {
        return Boolean.TRUE.equals(db.sql(sql).params(params).query(Boolean.class).single());
    }

    public void insert(UUID id, InvoiceData d, String source, UUID documentId, Status status, String actor) {
        db.sql("""
                insert into invoice (id, seller_tax_id, seller_name, buyer_tax_id, invoice_no, invoice_date, period, po_no,
                  sales_amount, tax_type, tax_rate, tax_amount, total_amount, source, document_id, status, created_by)
                values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""")
                .params(Arrays.asList(id, d.sellerTaxId(), d.sellerName(), d.buyerTaxId(), d.invoiceNo(), d.invoiceDate(), d.period(), d.poNo(),
                        d.salesAmount(), d.taxType(), d.taxRate(), d.taxAmount(), d.totalAmount(), source, documentId, status.name(), actor)).update();
        for (int i = 0; i < d.lines().size(); i++) {
            var l = d.lines().get(i);
            db.sql("insert into invoice_line (invoice_id, seq, description, unit, qty, unit_price, amount) values (?,?,?,?,?,?,?)")
                    .params(id, i + 1, l.description(), l.unit(), l.qty(), l.unitPrice(), l.amount()).update();
        }
    }

    public void saveMatch(UUID id, MatchEngine.Result r) {
        for (int i = 0; i < r.mappings().size(); i++) {
            var m = r.mappings().get(i);
            db.sql("update invoice_line set po_line_id = ?, matched_qty = ? where invoice_id = ? and seq = ?")
                    .params(Arrays.asList(m == null ? null : m.poLineId(), m == null ? null : m.qty(), id, i + 1)).update();
        }
        db.sql("delete from finding where invoice_id = ?").param(id).update();
        for (var f : r.findings())
            db.sql("insert into finding (invoice_id, line_seq, code, severity, message, expected, actual) values (?,?,?,?,?,?,?)")
                    .params(Arrays.asList(id, f.lineSeq(), f.code().name(), f.severity().name(), f.message(), f.expected(), f.actual())).update();
    }

    public List<Finding> findings(UUID id) {
        return db.sql("select * from finding where invoice_id = ? order by id").param(id).query((rs, n) -> new Finding(
                rs.getObject("line_seq", Integer.class), Finding.Code.valueOf(rs.getString("code")),
                Finding.Severity.valueOf(rs.getString("severity")), rs.getString("message"),
                strip(rs.getBigDecimal("expected")), strip(rs.getBigDecimal("actual")))).list();
    }

    /** 每次狀態變更都會提高版本；核准者看到的版本過期時，操作會被拒絕。 */
    public void setStatus(UUID id, Status s) {
        db.sql("update invoice set status = ?, version = version + 1 where id = ?").params(s.name(), id).update();
    }

    public boolean insertPaymentRequest(UUID id, BigDecimal amount, String actor) {
        return db.sql("insert into payment_request (invoice_id, amount, created_by) values (?,?,?) on conflict (invoice_id) do nothing")
                .params(id, amount, actor).update() == 1;
    }

    public Map<String, Object> paymentRequest(UUID id) {
        return db.sql("select id, amount, created_by, created_at from payment_request where invoice_id = ?").param(id).query().singleRow();
    }

    public void saveAlias(long supplierId, String description, String sku, String actor) {
        db.sql("""
                insert into supplier_item_alias (supplier_id, normalized_description, sku, confirmed_by) values (?,?,?,?)
                on conflict (supplier_id, normalized_description)
                do update set sku = excluded.sku, confirmed_by = excluded.confirmed_by, confirmed_at = now()""")
                .params(supplierId, MatchEngine.normalize(description), sku, actor).update();
    }

    /** 最近一次調查對這一行的建議料號，用來統計建議是否被採用。 */
    public String suggestedSku(UUID id, int lineSeq) {
        return db.sql("""
                select a->>'sku' from (select report from investigation where invoice_id = ? and report_version = 2 order by id desc limit 1) n,
                  jsonb_array_elements(n.report->'aliasSuggestions') a where (a->>'lineSeq')::int = ?""")
                .params(id, lineSeq).query(String.class).optional().orElse(null);
    }

    public void saveUnitFactor(long supplierId, String sku, String unit, BigDecimal factor, String actor) {
        db.sql("""
                insert into supplier_unit_conversion (supplier_id, sku, from_unit, factor, confirmed_by) values (?,?,?,?,?)
                on conflict (supplier_id, sku, from_unit)
                do update set factor = excluded.factor, confirmed_by = excluded.confirmed_by, confirmed_at = now()""")
                .params(supplierId, sku, MatchEngine.normalize(unit), factor, actor).update();
    }

    public void insertCreditNote(UUID id, CreditNote c, BigDecimal amount, String actor) {
        long noteId = db.sql("insert into credit_note (invoice_id, allowance_no, issued_on, amount, tax_amount, created_by) values (?,?,?,?,?,?) returning id")
                .params(id, c.allowanceNo(), c.issuedOn(), amount, c.taxAmount(), actor).query(Long.class).single();
        for (var l : c.lines())
            db.sql("insert into credit_note_line (credit_note_id, line_seq, qty, amount) values (?,?,?,?)").params(noteId, l.lineSeq(), l.qty(), l.amount()).update();
    }

    public List<Map<String, Object>> creditNotes(UUID id) {
        return db.sql("select allowance_no, issued_on::text issued_on, amount, tax_amount from credit_note where invoice_id = ? order by id").param(id).query().listOfRows();
    }

    public BigDecimal creditedTax(UUID id) {
        return db.sql("select coalesce(sum(tax_amount), 0) from credit_note where invoice_id = ?").param(id).query(BigDecimal.class).single();
    }

    /** 應付金額 = 發票總計 − 折讓（含稅）。 */
    public BigDecimal payable(UUID id) {
        return db.sql("select total_amount - coalesce((select sum(amount + tax_amount) from credit_note where invoice_id = invoice.id), 0) from invoice where id = ?")
                .param(id).query(BigDecimal.class).single();
    }

    public List<Map<String, Object>> lineMatches(UUID id) {
        return db.sql("select seq, po_line_id, trim_scale(matched_qty) matched_qty from invoice_line where invoice_id = ? order by seq").param(id).query().listOfRows();
    }

    public void audit(String actor, String action, UUID id, Map<String, ?> detail) {
        db.sql("insert into audit_log (actor, action, invoice_id, detail) values (?,?,?,?::jsonb)")
                .params(actor, action, id, json.writeValueAsString(detail)).update();
    }

    public List<Map<String, Object>> auditTrail(UUID id) {
        return db.sql("select at, actor, action, detail::text detail from audit_log where invoice_id = ? order by id").param(id).query().listOfRows();
    }

    public List<Map<String, Object>> list(Status status) {
        return db.sql("""
                select id, invoice_no, invoice_date::text invoice_date, seller_name, po_no, total_amount, status, version from invoice
                where ?::text is null or status = ? order by created_at desc limit 100""")
                .params(Arrays.asList(status == null ? null : status.name(), status == null ? null : status.name())).query().listOfRows();
    }

    private static BigDecimal strip(BigDecimal b) { return b == null ? null : new BigDecimal(b.stripTrailingZeros().toPlainString()); }
}
