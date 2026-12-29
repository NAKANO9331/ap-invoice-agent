package tw.apflow;

import static org.assertj.core.api.Assertions.assertThat;
import static tw.apflow.Support.*;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.*;
import tw.apflow.job.*;

/** 直接操作任務狀態，驗證 worker 當機、重複訊息與過期執行權。排程間隔調到極長，避免干擾。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class JobReliabilityTest {
    @DynamicPropertySource static void p(DynamicPropertyRegistry r) {
        props(r);
        r.add("apflow.jobs.poll-interval", () -> "1h");
    }
    @Autowired JobRepository jobs;
    @Autowired JdbcClient db;

    void expire(long id) { db.sql("update job set lease_until = now() - interval '1 second' where id = ?").param(id).update(); }

    @Test void duplicateMessagesRunOnce() throws Exception {
        long id = jobs.enqueue(Job.Type.REMATCH, UUID.randomUUID(), "t");
        try (var pool = Executors.newFixedThreadPool(8)) {
            var claims = new ArrayList<Optional<Job.Claim>>();
            Callable<Optional<Job.Claim>> claim = () -> jobs.claim(id);
            for (var f : pool.invokeAll(Collections.nCopies(8, claim))) claims.add(f.get());
            assertThat(claims.stream().filter(Optional::isPresent)).hasSize(1);
        }
    }

    @Test void crashedWorkerIsReplacedAndItsLateResultIsDiscarded() {
        long id = jobs.enqueue(Job.Type.INVESTIGATE, UUID.randomUUID(), "t");
        var first = jobs.claim(id).orElseThrow();
        expire(id);
        jobs.recoverExpired();
        var second = jobs.claim(id).orElseThrow();
        assertThat(jobs.complete(first)).isFalse();
        jobs.fail(first, "晚到的失敗", true); // 也不能影響新的執行者
        assertThat(jobs.complete(second)).isTrue();
    }

    @Test void repeatedCrashesEventuallyFail() {
        long id = jobs.enqueue(Job.Type.INVESTIGATE, UUID.randomUUID(), "t");
        for (int i = 0; i < 3; i++) {
            jobs.claim(id).orElseThrow();
            expire(id);
            jobs.recoverExpired();
        }
        assertThat(jobs.find(id).orElseThrow().status()).isEqualTo(Job.Status.FAILED);
    }

    @Test void doubleClickCreatesOneJob() {
        UUID target = UUID.randomUUID();
        assertThat(jobs.enqueue(Job.Type.INVESTIGATE, target, "t")).isEqualTo(jobs.enqueue(Job.Type.INVESTIGATE, target, "t"));
    }
}
