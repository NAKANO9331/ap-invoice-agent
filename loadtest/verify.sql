-- 壓測後的正確性檢查：快但算錯沒有意義。每一列的 violations 都必須是 0。
select '同一張發票有兩筆有效紀錄' as "check", count(*) violations from (select 1 from invoice where status <> 'REJECTED' group by seller_tax_id, invoice_no, period having count(*) > 1) x
union all select '採購單被超額請款', count(*) from (select 1 from po_line p join invoice_line l on l.po_line_id = p.id join invoice i on i.id = l.invoice_id where i.status in ('MATCHED','APPROVED','PAYMENT_REQUESTED') group by p.id, p.qty having sum(l.matched_qty) > p.qty) x
union all select '同一次調查寫入兩份報告', count(*) from (select 1 from investigation group by run_id having count(*) > 1) x
union all select '任務完成卻沒有報告', count(*) from job j where j.type = 'INVESTIGATE' and j.status = 'SUCCEEDED' and not exists (select 1 from investigation n where n.invoice_id = j.target_id)
union all select '卡住的任務', count(*) from job where status not in ('SUCCEEDED', 'FAILED')
union all select '發票沒有稽核紀錄', count(*) from invoice i where not exists (select 1 from audit_log a where a.invoice_id = i.id);
