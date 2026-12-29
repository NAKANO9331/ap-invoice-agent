-- 單次模型呼叫最大的輸入，用來觀察上下文有沒有膨脹
alter table investigation add column peak_input_tokens int;
-- 找同一供應商回饋過的舊案
create index ix_feedback_created on investigation_feedback (created_at);
