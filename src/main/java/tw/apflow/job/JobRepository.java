package tw.apflow.job;

import java.time.Duration;
import java.util.*;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tw.apflow.config.ApflowProperties;

@Repository
public class JobRepository {
    private static final RowMapper<Job> MAPPER = (rs, n) -> new Job(rs.getLong("id"), Job.Type.valueOf(rs.getString("type")),
            rs.getObject("target_id", UUID.class), Job.Status.valueOf(rs.getString("status")), rs.getInt("attempts"), rs.getString("error"));
    private final JdbcClient db;
    private final ApflowProperties.Jobs cfg;

    public JobRepository(JdbcClient db, ApflowProperties props) {
        this.db = db;
        this.cfg = props.jobs();
    }

    /** 已有相同任務進行中時，回傳既有任務。呼叫端若在交易內，任務會與業務資料一起提交或回滾。 */
    public long enqueue(Job.Type type, UUID target, String actor) {
        for (int i = 0; i < 3; i++) {
            var id = db.sql("""
                    insert into job (type, target_id, created_by) values (?,?,?)
                    on conflict (type, target_id) where status in ('QUEUED','RUNNING') and type <> 'REMATCH' do nothing returning id""")
                    .params(type.name(), target, actor).query(Long.class).optional();
            if (id.isPresent()) return id.get();
            var existing = db.sql("select id from job where type = ? and target_id = ? and status in ('QUEUED','RUNNING')")
                    .params(type.name(), target).query(Long.class).optional();
            if (existing.isPresent()) return existing.get(); // 否則剛好在這一瞬間完成，重試一次
        }
        throw new IllegalStateException("無法建立任務");
    }

    public Optional<Job> find(long id) { return db.sql("select * from job where id = ?").param(id).query(MAPPER).optional(); }

    public Optional<Job> latest(Job.Type type, UUID target) {
        return db.sql("select * from job where type = ? and target_id = ? order by id desc limit 1").params(type.name(), target).query(MAPPER).optional();
    }

    /** 執行權過期代表 worker 當機或逾時：還有次數就重新排隊，否則標記失敗。 */
    public void recoverExpired() {
        db.sql("""
                update job set status = case when attempts >= ? then 'FAILED' else 'QUEUED' end,
                  finished_at = case when attempts >= ? then now() end,
                  error = '執行逾時或中斷', dispatched_at = null, lease_token = null, lease_until = null
                where status = 'RUNNING' and lease_until < now()""").params(cfg.maxAttempts(), cfg.maxAttempts()).update();
    }

    /** 需在交易內呼叫。skip locked 讓多個應用程式實例可同時派送而不互卡。 */
    public List<Long> lockDispatchable() {
        return db.sql("""
                select id from job where status = 'QUEUED' and available_at <= now()
                  and (dispatched_at is null or dispatched_at < now() - ? * interval '1 millisecond')
                order by id limit 50 for update skip locked""").param(cfg.redispatchAfter().toMillis()).query(Long.class).list();
    }

    public void markDispatched(long id) { db.sql("update job set dispatched_at = now() where id = ?").param(id).update(); }

    /** 重複的訊息在這裡被擋下：只有一個 worker 能把 QUEUED 改成 RUNNING。 */
    public Optional<Job.Claim> claim(long id) {
        UUID token = UUID.randomUUID();
        return db.sql("""
                update job set status = 'RUNNING', attempts = attempts + 1, lease_token = ?, lease_until = now() + ? * interval '1 millisecond'
                where id = ? and status = 'QUEUED' and available_at <= now()
                returning type, target_id, created_by, attempts""").params(token, cfg.lease().toMillis(), id)
                .query((rs, n) -> new Job.Claim(id, Job.Type.valueOf(rs.getString(1)), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getInt(4), rs.getInt(4) >= cfg.maxAttempts(), token)).optional();
    }

    public boolean complete(Job.Claim c) {
        return db.sql("update job set status = 'SUCCEEDED', finished_at = now(), error = null, lease_until = null where id = ? and lease_token = ? and status = 'RUNNING'")
                .params(c.id(), c.token()).update() == 1;
    }

    /** 連不上 Agent：請求沒有送達，退回這次的次數，稍後再試。調查等太久時 InvestigationService 會自己改用規則；其他任務回傳 false 代表已經等太久。 */
    public boolean defer(Job.Claim c, String reason) {
        return db.sql("""
                update job set status = 'QUEUED', attempts = attempts - 1, error = ?, available_at = now() + ? * interval '1 millisecond', dispatched_at = null, lease_token = null, lease_until = null
                where id = ? and lease_token = ? and status = 'RUNNING' and (type = 'INVESTIGATE' or created_at > now() - ? * interval '1 millisecond')""")
                .params(reason, cfg.retryDelay().toMillis(), c.id(), c.token(), cfg.outageWait().toMillis()).update() == 1;
    }

    public void fail(Job.Claim c, String error, boolean permanent) {
        boolean stop = permanent || c.lastAttempt();
        Duration delay = cfg.retryDelay().multipliedBy((long) Math.pow(3, c.attempt() - 1));
        db.sql("""
                update job set status = ?, error = ?, available_at = now() + ? * interval '1 millisecond', dispatched_at = null,
                  lease_token = null, lease_until = null, finished_at = case when ? then now() end
                where id = ? and lease_token = ? and status = 'RUNNING'""")
                .params(stop ? "FAILED" : "QUEUED", error, delay.toMillis(), stop, c.id(), c.token()).update();
    }
}
