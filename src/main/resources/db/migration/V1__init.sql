create table supplier (
  id bigint generated always as identity primary key,
  tax_id char(8) not null unique, name text not null, email text);

create table purchase_order (
  id bigint generated always as identity primary key,
  po_no text not null unique,
  supplier_id bigint not null references supplier,
  status text not null default 'OPEN' check (status in ('OPEN','CLOSED')));

create table po_line (
  id bigint generated always as identity primary key,
  po_id bigint not null references purchase_order,
  sku text not null, description text not null, unit text not null,
  qty numeric(20,7) not null check (qty > 0),
  unit_price numeric(20,7) not null check (unit_price >= 0),
  unique (po_id, sku));

create table goods_receipt (
  id bigint generated always as identity primary key,
  gr_no text not null unique,
  po_id bigint not null references purchase_order,
  received_on date not null);

create table goods_receipt_line (
  id bigint generated always as identity primary key,
  gr_id bigint not null references goods_receipt,
  po_line_id bigint not null references po_line,
  qty_accepted numeric(20,7) not null check (qty_accepted >= 0),
  qty_rejected numeric(20,7) not null default 0 check (qty_rejected >= 0),
  note text);

-- 供應商品名 → 採購料號；只有人工確認後才會寫入
create table supplier_item_alias (
  supplier_id bigint not null references supplier,
  normalized_description text not null,
  sku text not null, confirmed_by text not null,
  confirmed_at timestamptz not null default now(),
  primary key (supplier_id, normalized_description));

create table invoice (
  id uuid primary key,
  seller_tax_id char(8) not null, seller_name text not null, buyer_tax_id text not null,
  invoice_no char(10) not null, invoice_date date not null,
  period int not null,               -- 雙月期別，例如 202611 代表 11-12 月
  po_no text,
  sales_amount numeric(20,2) not null, tax_type char(1) not null, tax_rate numeric(5,4) not null,
  tax_amount numeric(20,2) not null, total_amount numeric(20,2) not null,
  source text not null check (source in ('XML','IMAGE','MANUAL')),
  status text not null check (status in ('MATCHED','EXCEPTION','APPROVED','REJECTED','PAYMENT_REQUESTED')),
  version int not null default 1,
  created_by text not null, created_at timestamptz not null default now());

-- 並發下也擋得住重複入帳：由資料庫保證，不靠「先查再寫」
create unique index uq_invoice_active on invoice (seller_tax_id, invoice_no, period) where status <> 'REJECTED';
create index ix_invoice_po on invoice (po_no);

create table invoice_line (
  id bigint generated always as identity primary key,
  invoice_id uuid not null references invoice,
  seq int not null, description text not null, unit text,
  qty numeric(20,7) not null, unit_price numeric(20,7) not null, amount numeric(20,7) not null,
  po_line_id bigint references po_line,
  unique (invoice_id, seq));
create index ix_invoice_line_po_line on invoice_line (po_line_id);

create table finding (
  id bigint generated always as identity primary key,
  invoice_id uuid not null references invoice,
  line_seq int, code text not null,
  severity text not null check (severity in ('INFO','REVIEW','BLOCK')),
  message text not null, expected numeric, actual numeric);
create index ix_finding_invoice on finding (invoice_id);

create table investigation (
  id bigint generated always as identity primary key,
  invoice_id uuid not null references invoice,
  invoice_version int not null, engine text not null, fallback_reason text,
  report jsonb not null, trace jsonb not null,
  created_by text not null, created_at timestamptz not null default now());

create table payment_request (
  id bigint generated always as identity primary key,
  invoice_id uuid not null unique references invoice,   -- 一張發票最多一筆請款
  amount numeric(20,2) not null, created_by text not null, created_at timestamptz not null default now());

create table audit_log (
  id bigint generated always as identity primary key,
  at timestamptz not null default now(),
  actor text not null, action text not null, invoice_id uuid, detail jsonb not null);

create function audit_is_append_only() returns trigger language plpgsql as
$$ begin raise exception 'audit_log is append-only'; end $$;
create trigger audit_no_change before update or delete on audit_log
  for each row execute function audit_is_append_only();
create trigger audit_no_truncate before truncate on audit_log
  for each statement execute function audit_is_append_only();
