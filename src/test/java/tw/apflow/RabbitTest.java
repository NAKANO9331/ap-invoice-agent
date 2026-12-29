package tw.apflow;

import static org.assertj.core.api.Assertions.assertThat;
import static tw.apflow.Support.*;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.*;

/** 需要真的 RabbitMQ：設定 TEST_RABBITMQ_PORT 才會執行，帳號沿用 RABBITMQ_USER / RABBITMQ_PASSWORD。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfEnvironmentVariable(named = "TEST_RABBITMQ_PORT", matches = "\\d+")
class RabbitTest {
    @DynamicPropertySource static void p(DynamicPropertyRegistry r) {
        props(r);
        r.add("apflow.jobs.transport", () -> "rabbit");
        r.add("spring.rabbitmq.port", () -> System.getenv("TEST_RABBITMQ_PORT"));
    }
    @Value("${local.server.port}") int port;
    @Autowired RabbitTemplate rabbit;
    @Autowired JdbcClient db;

    @Test void jobTravelsThroughBrokerAndDuplicatesAreIgnored() {
        po(port, "PO-MQ", 10, 90, 0);
        var r = call(port, "clerk", "POST", "/api/invoices", invoice("MQ00000001", "PO-MQ", List.of(line("PAPER-A4", "包", 10, 90))));
        String path = "/api/invoices/" + r.body().get("id").asString();
        long job = call(port, "clerk", "POST", path + "/investigate", null).body().get("jobId").asLong();
        assertThat(waitJob(port, job).get("status").asString()).isEqualTo("SUCCEEDED");
        for (int i = 0; i < 5; i++) rabbit.convertAndSend("", "apflow.jobs", Long.toString(job));
        rabbit.convertAndSend("", "apflow.jobs", "不是數字"); // 壞訊息排在最後，它進死信代表前面都處理完了
        assertThat(rabbit.receiveAndConvert("apflow.jobs.dead", 10_000)).isEqualTo("不是數字");
        assertThat(db.sql("select count(*) from investigation").query(Long.class).single()).isEqualTo(1);
    }
}
