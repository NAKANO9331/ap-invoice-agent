package tw.apflow.job;

import java.util.concurrent.TimeUnit;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "apflow.jobs.transport", havingValue = "rabbit")
class RabbitTransport implements JobTransport {
    static final String QUEUE = "apflow.jobs", DLQ = "apflow.jobs.dead";
    private final RabbitTemplate rabbit;
    private final JobWorker worker;

    RabbitTransport(RabbitTemplate rabbit, JobWorker worker) {
        this.rabbit = rabbit;
        this.worker = worker;
    }

    @Override public void send(long jobId) {
        var confirm = new CorrelationData(Long.toString(jobId));
        rabbit.convertAndSend("", QUEUE, Long.toString(jobId), confirm);
        try {
            var result = confirm.getFuture().get(5, TimeUnit.SECONDS);
            // 佇列不存在時 broker 仍會回 ack，必須另外檢查退回的訊息
            if (!result.ack() || confirm.getReturned() != null) throw new IllegalStateException("broker 未收下任務 " + jobId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException("等不到 broker 確認", e);
        }
    }

    /** 業務失敗由 worker 記在 job 表；會拋到這裡的只有壞訊息或資料庫故障，前者進死信佇列，後者靠重新派送恢復。 */
    @RabbitListener(queues = QUEUE)
    void receive(String body) { worker.handle(Long.parseLong(body)); }

    @Configuration
    @ConditionalOnProperty(name = "apflow.jobs.transport", havingValue = "rabbit")
    static class Topology {
        @Bean Queue jobs() { return QueueBuilder.durable(QUEUE).quorum().deadLetterExchange("").deadLetterRoutingKey(DLQ).build(); }
        @Bean Queue deadJobs() { return QueueBuilder.durable(DLQ).quorum().build(); }
    }
}
