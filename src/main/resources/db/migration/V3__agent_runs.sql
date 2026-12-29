-- 一次調查 = 一份資料快照 + 一把短效憑證。重試沿用同一快照，Agent 才能從中斷處接續
create table investigation_run (
  id uuid primary key,
  job_id bigint not null unique references job,
  invoice_id uuid not null references invoice,
  case_file jsonb not null,            -- 保留下來供評測重放
  token_hash char(64), token_expires_at timestamptz,
  created_at timestamptz not null default now());
create unique index uq_run_token on investigation_run (token_hash) where token_hash is not null;

create table agent_tool_call (
  id bigint generated always as identity primary key,
  run_id uuid not null references investigation_run,
  tool text not null, argument text, at timestamptz not null default now());
create index ix_tool_call_run on agent_tool_call (run_id);

alter table investigation
  add column run_id uuid references investigation_run,
  add column report_version int not null default 1,   -- 舊格式報告為 1，介面只顯示 2
  add column model text, add column prompt_version text, add column llm_calls int,
  add column input_tokens int, add column output_tokens int, add column repaired boolean, add column duration_ms bigint;
alter table investigation alter column trace drop not null;  -- 改由 agent_tool_call 記錄；舊資料保留

create table investigation_feedback (
  investigation_id bigint primary key references investigation,
  helpful boolean not null, comment text, created_by text not null, created_at timestamptz not null default now());
