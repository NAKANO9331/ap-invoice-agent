package tw.apflow.agent;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Duration;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/** 調查快照與短效憑證。資料庫只存憑證雜湊；憑證只能讀取該次快照，用完即失效。 */
@Repository
public class RunRepository {
    record Run(UUID id, CaseFile caseFile) {}

    static final int MAX_TOOL_CALLS = 30;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcClient db;
    private final JsonMapper json;
    private final CaseFileRepository cases;

    RunRepository(JdbcClient db, JsonMapper json, CaseFileRepository cases) {
        this.db = db;
        this.json = json;
        this.cases = cases;
    }

    /** 重試時沿用第一次的快照。 */
    Run open(long jobId, UUID invoiceId) {
        db.sql("insert into investigation_run (id, job_id, invoice_id, case_file) values (?,?,?,?::jsonb) on conflict (job_id) do nothing")
                .params(UUID.randomUUID(), jobId, invoiceId, json.writeValueAsString(cases.build(invoiceId))).update();
        return db.sql("select id, case_file::text from investigation_run where job_id = ?").param(jobId)
                .query((rs, n) -> new Run(rs.getObject(1, UUID.class), json.readValue(rs.getString(2), CaseFile.class))).single();
    }

    String issueToken(UUID run, Duration ttl) {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        db.sql("update investigation_run set token_hash = ?, token_expires_at = now() + ? * interval '1 millisecond' where id = ?").params(hash(token), ttl.toMillis(), run).update();
        return token;
    }

    /** 只撤銷自己發出的那一把，避免晚到的舊工作撤掉接手者的憑證。 */
    void revoke(String token) { db.sql("update investigation_run set token_hash = null, token_expires_at = null where token_hash = ?").param(hash(token)).update(); }

    public Optional<UUID> authenticate(String token) {
        return db.sql("select id from investigation_run where token_hash = ? and token_expires_at > now()").param(hash(token)).query(UUID.class).optional();
    }

    CaseFile caseFile(UUID run) {
        return json.readValue(db.sql("select case_file::text from investigation_run where id = ?").param(run).query(String.class).single(), CaseFile.class);
    }

    /** 伺服器端也限制次數，不依賴 Agent 自律。 */
    boolean recordCall(UUID run, String tool, String argument) {
        return db.sql("insert into agent_tool_call (run_id, tool, argument) select ?, ?, ? where (select count(*) from agent_tool_call where run_id = ?) < ?")
                .params(Arrays.asList(run, tool, argument, run, MAX_TOOL_CALLS)).update() == 1;
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
