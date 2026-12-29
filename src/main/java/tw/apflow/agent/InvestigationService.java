package tw.apflow.agent;

import java.util.*;
import org.slf4j.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import tw.apflow.config.ApflowProperties;
import tw.apflow.invoice.ApiException;

/** 調查異常。模型的診斷要通過 Diagnostician 才會採用，否則改用規則；兩者都只寫入 investigation。 */
@Service
public class InvestigationService {
    private static final Logger log = LoggerFactory.getLogger(InvestigationService.class);
    private final JdbcClient db;
    private final JsonMapper json;
    private final RunRepository runs;
    private final AgentClient agent;
    private final ApflowProperties props;

    InvestigationService(JdbcClient db, JsonMapper json, RunRepository runs, AgentClient agent, ApflowProperties props) {
        this.db = db;
        this.json = json;
        this.runs = runs;
        this.agent = agent;
        this.props = props;
    }

    /** 任務建立後的一小段時間內，連不上 Agent 就等它回來；等太久才改用規則，免得會計一直沒有結果。 */
    private boolean waiting(long jobId) {
        return db.sql("select created_at > now() - ? * interval '1 millisecond' from job where id = ?").params(props.jobs().outageWait().toMillis(), jobId).query(Boolean.class).single();
    }

    /** Agent 暫時故障時往外拋，由任務佇列重試；最後一次仍失敗才改用規則。 */
    public Runnable investigate(long jobId, UUID invoiceId, String actor, boolean lastAttempt) {
        long start = System.nanoTime();
        var run = runs.open(jobId, invoiceId);
        var c = run.caseFile();
        Diagnosis diagnosis = null;
        var usage = new AgentClient.Usage(null, null, null, null, null, null, null);
        String fallback = null;
        if (c.open().isEmpty()) fallback = "沒有異常，不需要模型";
        else if (!agent.enabled()) fallback = "未啟用 Agent";
        else {
            String token = runs.issueToken(run.id(), props.agent().timeout().plusSeconds(30));
            try {
                var reply = agent.investigate(run.id(), token);
                if (reply.usage() != null) usage = reply.usage();
                // Agent 自己查過也不算數，這裡一定重新查核
                var errors = reply.diagnosis() == null ? List.of(Objects.toString(reply.stopReason(), "沒有回傳診斷")) : Diagnostician.check(reply.diagnosis(), c);
                var fixed = errors.isEmpty() ? reply.diagnosis() : Diagnostician.repair(reply.diagnosis(), c);
                if (errors.isEmpty() || fixed != null && Diagnostician.check(fixed, c).isEmpty()) diagnosis = fixed;
                else fallback = "模型診斷未採用：" + String.join("；", errors);
            } catch (RuntimeException e) {
                if (e instanceof AgentUnavailableException ? waiting(jobId) : !lastAttempt) throw e;
                log.warn("Agent 呼叫失敗，改用規則：{}", invoiceId, e);
                fallback = "Agent 呼叫失敗：" + e.getClass().getSimpleName();
            } finally {
                runs.revoke(token);
            }
        }
        var report = Diagnostician.render(diagnosis == null ? Diagnostician.byRules(c) : diagnosis, c);
        var row = Arrays.asList(invoiceId, c.invoiceVersion(), diagnosis == null ? "RULES" : "LLM", fallback, json.writeValueAsString(report), actor, run.id(),
                usage.model(), usage.promptVersion(), usage.llmCalls(), usage.inputTokens(), usage.outputTokens(), usage.peakInputTokens(), usage.repaired(), (System.nanoTime() - start) / 1_000_000);
        return () -> db.sql("""
                insert into investigation (invoice_id, invoice_version, engine, fallback_reason, report, created_by, run_id, report_version,
                  model, prompt_version, llm_calls, input_tokens, output_tokens, peak_input_tokens, repaired, duration_ms)
                values (?,?,?,?,?::jsonb,?,?,2,?,?,?,?,?,?,?,?)""").params(row).update();
    }

    public Optional<Map<String, Object>> latest(UUID invoiceId) {
        return db.sql("""
                select n.id, n.engine, n.fallback_reason "fallbackReason", n.invoice_version <> i.version stale, n.report::text report, n.model, n.llm_calls "llmCalls",
                       n.input_tokens + n.output_tokens tokens, n.input_tokens "inputTokens", n.output_tokens "outputTokens", n.peak_input_tokens "peakInputTokens", n.repaired, n.duration_ms "durationMs", b.helpful, b.comment,
                       (select coalesce(r.case_file->'pastCases', '[]')::text from investigation_run r where r.id = n.run_id) "pastCases",
                       (select string_agg(t.tool || coalesce(' ' || t.argument, ''), '、' order by t.id) from agent_tool_call t where t.run_id = n.run_id) tools
                from investigation n join invoice i on i.id = n.invoice_id left join investigation_feedback b on b.investigation_id = n.id
                where n.invoice_id = ? and n.report_version = 2 order by n.id desc limit 1""").param(invoiceId).query().listOfRows().stream().findFirst()
                .map(m -> { m.put("report", json.readTree((String) m.get("report"))); m.put("pastCases", json.readTree(Objects.toString(m.get("pastCases"), "[]"))); return m; });
    }

    public void feedback(UUID invoiceId, long investigationId, boolean helpful, String comment, String actor) {
        int n = db.sql("""
                insert into investigation_feedback (investigation_id, helpful, comment, created_by)
                select id, ?, ?, ? from investigation where id = ? and invoice_id = ?
                on conflict (investigation_id) do update set helpful = excluded.helpful, comment = excluded.comment, created_by = excluded.created_by, created_at = now()""")
                .params(Arrays.asList(helpful, comment, actor, investigationId, invoiceId)).update();
        if (n == 0) throw ApiException.notFound();
    }
}
