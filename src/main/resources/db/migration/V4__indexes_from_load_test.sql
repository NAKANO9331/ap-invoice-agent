-- 壓測發現這些查詢會掃描整張表，資料越多越慢
create index ix_invoice_status_recent on invoice (status, created_at desc);      -- 待辦清單
create index ix_invoice_recent on invoice (created_at desc);                     -- 全部清單
create index ix_invoice_seller_total on invoice (seller_tax_id, total_amount);   -- 疑似重複請款，每次建檔都查
create index ix_audit_invoice on audit_log (invoice_id, id);
create index ix_receipt_line_po_line on goods_receipt_line (po_line_id);         -- 累計驗收數量，每次比對都查
create index ix_receipt_po on goods_receipt (po_id);
create index ix_job_target on job (type, target_id, id desc);
