package tw.apflow.job;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 不想啟動 RabbitMQ 時的單機模式；可靠性仍由 job 表保證。 */
@Component
@ConditionalOnProperty(name = "apflow.jobs.transport", havingValue = "local")
class LocalTransport implements JobTransport {
    private final ExecutorService pool;
    private final JobWorker worker;

    LocalTransport(JobWorker worker, tw.apflow.config.ApflowProperties props) {
        this.worker = worker;
        this.pool = Executors.newFixedThreadPool(props.jobs().workers());
    }

    @Override public void send(long jobId) { pool.submit(() -> worker.handle(jobId)); }

    @PreDestroy void stop() { pool.shutdownNow(); }
}
