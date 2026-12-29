-- 任務狀態以資料庫為準；RabbitMQ 只負責通知。這張表同時扮演 outbox：任務與業務資料在同一交易寫入。
create table job (
  id bigint generated always as identity primary key,
  type text not null check (type in ('EXTRACT','INVESTIGATE','REMATCH')),
  target_id uuid not null,
  status text not null default 'QUEUED' check (status in ('QUEUED','RUNNING','SUCCEEDED','FAILED')),
  attempts int not null default 0,
  available_at timestamptz not null default now(),  -- 重試退避：在此之前不執行
  dispatched_at timestamptz,                        -- 最近一次送進 RabbitMQ 的時間
  lease_until timestamptz, lease_token uuid,        -- 執行權；過期後其他 worker 可接手，舊 worker 的結果會被拒收
  error text, created_by text not null,
  created_at timestamptz not null default now(), finished_at timestamptz);
create index ix_job_pending on job (available_at) where status in ('QUEUED','RUNNING');
-- 重複點擊不會產生兩個模型呼叫。REMATCH 不限制：執行中若又有新收貨，必須再算一次
create unique index uq_job_active on job (type, target_id) where status in ('QUEUED','RUNNING') and type <> 'REMATCH';

create table document (
  id uuid primary key,
  sha256 char(64) not null unique, mime text not null, content bytea not null,
  draft jsonb, created_by text not null, created_at timestamptz not null default now());
alter table invoice add column document_id uuid references document;

-- 換算並扣除折讓後、以採購單位計的數量；計算「已占用數量」時使用
alter table invoice_line add column matched_qty numeric(20,7);
update invoice_line set matched_qty = qty where po_line_id is not null;

create table supplier_unit_conversion (
  supplier_id bigint not null references supplier,
  sku text not null, from_unit text not null,
  factor numeric(20,7) not null check (factor > 0),  -- 1 發票單位 = factor 採購單位
  confirmed_by text not null, confirmed_at timestamptz not null default now(),
  primary key (supplier_id, sku, from_unit));

create table credit_note (
  id bigint generated always as identity primary key,
  invoice_id uuid not null references invoice,
  allowance_no text not null, issued_on date not null,
  amount numeric(20,2) not null check (amount > 0), tax_amount numeric(20,2) not null check (tax_amount >= 0),
  created_by text not null, created_at timestamptz not null default now(),
  unique (invoice_id, allowance_no));
create table credit_note_line (
  credit_note_id bigint not null references credit_note, line_seq int not null,
  qty numeric(20,7) not null check (qty >= 0), amount numeric(20,2) not null check (amount > 0),
  primary key (credit_note_id, line_seq));
create index ix_investigation_invoice on investigation (invoice_id, id desc);
