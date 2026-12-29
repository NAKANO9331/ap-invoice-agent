package tw.apflow.agent;

import java.math.BigDecimal;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import tw.apflow.agent.CaseFile.*;
import tw.apflow.invoice.*;

@Repository
class CaseFileRepository {
    /** 採購單必須屬於同一供應商，否則不能把別家的資料交給模型。 */
    private static final String PO = " from invoice i join supplier s on s.tax_id = i.seller_tax_id join purchase_order o on o.po_no = i.po_no and o.supplier_id = s.id ";
    private final JdbcClient db;
    private final InvoiceRepository invoices;
    private final TransactionTemplate snapshot;

    CaseFileRepository(JdbcClient db, InvoiceRepository invoices, PlatformTransactionManager tm) {
        this.db = db;
        this.invoices = invoices;
        this.snapshot = new TransactionTemplate(tm);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ); // 所有查詢看到同一時間點
        snapshot.setReadOnly(true);
    }

    CaseFile build(UUID id) {
        return snapshot.execute(s -> {
            var inv = invoices.find(id, false).orElseThrow(ApiException::notFound);
            var issues = new ArrayList<Issue>();
            for (var f : invoices.findings(id)) issues.add(new Issue("F" + (issues.size() + 1), f.code(), f.severity(), f.lineSeq(), f.message(), f.expected(), f.actual()));
            var facts = new ArrayList<Fact>();
            var d = inv.data();
            facts.add(new Fact("INV", Kind.INVOICE, data("invoiceNo", d.invoiceNo(), "date", d.invoiceDate().toString(), "poNo", d.poNo(), "total", d.totalAmount(), "tax", d.taxAmount()), Map.of("sellerName", d.sellerName())));
            add(facts, id, Kind.INVOICE_LINE, "description", """
                    select 'INV#' || l.seq ref, l.seq, p.sku, l.unit, trim_scale(l.qty) qty, trim_scale(l.unit_price) "unitPrice", trim_scale(l.amount) amount, l.description
                    from invoice_line l left join po_line p on p.id = l.po_line_id where l.invoice_id = :id order by l.seq""");
            add(facts, id, Kind.PO_LINE, null, """
                    select 'PO#' || l.sku ref, l.sku, l.description, l.unit, trim_scale(l.qty) ordered, trim_scale(l.unit_price) "unitPrice",
                      trim_scale(coalesce((select sum(g.qty_accepted) from goods_receipt_line g where g.po_line_id = l.id), 0)) received,
                      trim_scale(coalesce((select sum(x.matched_qty) from invoice_line x join invoice y on y.id = x.invoice_id
                                where x.po_line_id = l.id and y.status <> 'REJECTED' and y.id <> i.id), 0)) "billedElsewhere"
                    """ + PO + "join po_line l on l.po_id = o.id where i.id = :id order by l.id");
            add(facts, id, Kind.RECEIPT, "note", """
                    select 'GR:' || g.gr_no || '#' || l.sku ref, g.gr_no "grNo", g.received_on::text "date", l.sku, trim_scale(gl.qty_accepted) accepted, trim_scale(gl.qty_rejected) rejected, gl.note
                    """ + PO + "join goods_receipt g on g.po_id = o.id join goods_receipt_line gl on gl.gr_id = g.id join po_line l on l.id = gl.po_line_id where i.id = :id order by g.received_on, g.id, l.id");
            related(facts, id);
            add(facts, id, Kind.OTHER_PO_PRICE, null, """
                    select 'OLDPO:' || o.po_no || '#' || l.sku ref, o.po_no "poNo", l.sku, l.unit, trim_scale(l.unit_price) "unitPrice"
                    from invoice i join supplier s on s.tax_id = i.seller_tax_id join purchase_order o on o.supplier_id = s.id and o.po_no is distinct from i.po_no
                    join po_line l on l.po_id = o.id where i.id = :id
                      and l.sku in (select p.sku from invoice_line x join po_line p on p.id = x.po_line_id where x.invoice_id = i.id)
                    order by o.id desc limit 30""");
            return new CaseFile(id, inv.version(), List.copyOf(issues), List.copyOf(facts), past(id));
        });
    }

    /** 最多二十張，優先放入與本案最相關的：同號碼、同採購單、同總額。 */
    private void related(List<Fact> facts, UUID id) {
        for (var r : db.sql("""
                select o.id, o.invoice_no, o.invoice_date::text d, o.po_no, o.total_amount, o.status
                from invoice i join invoice o on o.seller_tax_id = i.seller_tax_id and o.id <> i.id and o.status <> 'REJECTED' where i.id = ?
                order by (o.invoice_no = i.invoice_no) desc, (o.po_no is not distinct from i.po_no) desc, (o.total_amount = i.total_amount) desc, o.created_at desc limit 20""")
                .param(id).query().listOfRows()) {
            var billed = new LinkedHashMap<String, Object>();
            db.sql("""
                    select p.sku, trim_scale(sum(l.matched_qty)) from invoice_line l join po_line p on p.id = l.po_line_id join purchase_order o on o.id = p.po_id
                    where l.invoice_id = ? and o.po_no = (select po_no from invoice where id = ?) group by p.sku""")
                    .params(r.get("id"), id).query((rs, n) -> billed.put(rs.getString(1), rs.getBigDecimal(2))).list();
            facts.add(new Fact("REL:" + r.get("invoice_no") + "@" + r.get("d"), Kind.RELATED_INVOICE, data("invoiceNo", r.get("invoice_no"), "date", r.get("d"),
                    "poNo", r.get("po_no"), "total", r.get("total_amount"), "status", r.get("status"), "billedOnThisPo", billed), Map.of()));
        }
    }

    /** 最多三筆、一年內。沒有認可也沒有寫說明的回饋沒有資訊，不取。 */
    private List<Past> past(UUID id) {
        return db.sql("""
                select b.created_at::date::text d, b.helpful, b.comment, n.report->>'action' action,
                  array(select distinct x->>'code' from jsonb_array_elements(n.report->'items') x) codes,
                  array(select distinct y->>'type' from jsonb_array_elements(n.report->'items') x, jsonb_array_elements(x->'causes') y) causes
                from invoice i join invoice o on o.seller_tax_id = i.seller_tax_id and o.id <> i.id
                  join investigation n on n.invoice_id = o.id and n.report_version = 2 join investigation_feedback b on b.investigation_id = n.id
                where i.id = ? and b.created_at > now() - interval '1 year' and (b.helpful or b.comment is not null)
                  and exists (select 1 from jsonb_array_elements(n.report->'items') x join finding f on f.invoice_id = i.id and f.code = x->>'code' and f.severity <> 'INFO')
                order by b.created_at desc, n.id desc limit 3""").param(id).query((rs, n) -> {
            boolean ok = rs.getBoolean("helpful");
            String note = rs.getString("comment");
            // 付款資訊一律不進入模型；會計若貼了帳號，整段不採用
            if (note != null) note = note.isBlank() || CaseFile.mentionsPayment(note) ? null : note.strip().substring(0, Math.min(200, note.strip().length()));
            return new Past(rs.getString("d"), List.of((String[]) rs.getArray("codes").getArray()), ok ? List.of((String[]) rs.getArray("causes").getArray()) : null, ok ? rs.getString("action") : null, note);
        }).list().stream().filter(p -> p.causes() != null || p.note() != null).toList();
    }

    private void add(List<Fact> facts, UUID id, Kind kind, String externalColumn, String sql) {
        for (var row : db.sql(sql).param("id", id).query().listOfRows()) {
            String ref = (String) row.remove("ref");
            Object text = externalColumn == null ? null : row.remove(externalColumn);
            var pairs = new ArrayList<Object>();
            row.forEach((k, v) -> Collections.addAll(pairs, k, v));
            facts.add(new Fact(ref, kind, data(pairs.toArray()), text == null || text.toString().isBlank() ? Map.of() : Map.of(externalColumn, text.toString())));
        }
    }

    private static Map<String, Object> data(Object... pairs) {
        var m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2)
            if (pairs[i + 1] != null) m.put((String) pairs[i], pairs[i + 1] instanceof BigDecimal b ? new BigDecimal(CauseType.plain(b)) : pairs[i + 1]);
        return m;
    }
}
