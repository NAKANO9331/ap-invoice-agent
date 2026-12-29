package tw.apflow.job;

import org.slf4j.*;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** 把已提交的任務送進佇列。送出後、標記前當機只會造成重複訊息，而重複訊息會被 claim 擋下。 */
@Component
@EnableScheduling
class JobDispatcher {
    private static final Logger log = LoggerFactory.getLogger(JobDispatcher.class);
    private final JobRepository jobs;
    private final JobTransport transport;
    private final TransactionTemplate tx;

    JobDispatcher(JobRepository jobs, JobTransport transport, TransactionTemplate tx) {
        this.jobs = jobs;
        this.transport = transport;
        this.tx = tx;
    }

    @Scheduled(fixedDelayString = "${apflow.jobs.poll-interval}")
    void dispatch() {
        jobs.recoverExpired();
        tx.executeWithoutResult(s -> {
            for (long id : jobs.lockDispatchable()) {
                try {
                    transport.send(id);
                    jobs.markDispatched(id);
                } catch (RuntimeException e) {
                    log.warn("佇列暫時無法使用，任務 {} 保留在資料庫稍後重送：{}", id, e.toString());
                    return;
                }
            }
        });
    }
}
