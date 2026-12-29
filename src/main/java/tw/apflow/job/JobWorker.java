package tw.apflow.job;

import io.micrometer.observation.*;
import org.slf4j.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tw.apflow.agent.*;
import tw.apflow.invoice.*;

@Component
public class JobWorker {
    private static final Logger log = LoggerFactory.getLogger(JobWorker.class);
    private final JobRepository jobs;
    private final InvestigationService investigations;
    private final DocumentService documents;
    private final InvoiceService invoices;
    private final TransactionTemplate tx;
    private final ObservationRegistry observations;

    public JobWorker(JobRepository jobs, InvestigationService investigations, DocumentService documents, InvoiceService invoices, TransactionTemplate tx, ObservationRegistry observations) {
        this.jobs = jobs;
        this.investigations = investigations;
        this.documents = documents;
        this.invoices = invoices;
        this.tx = tx;
        this.observations = observations;
    }

    public void handle(long jobId) {
        var claim = jobs.claim(jobId).orElse(null);
        if (claim == null) return; // 重複訊息、已完成，或尚在退避時間內
        Observation.createNotStarted("job", observations).contextualName("job " + claim.type()).lowCardinalityKeyValue("job.type", claim.type().name())
                .highCardinalityKeyValue("job.id", "" + jobId).highCardinalityKeyValue("job.attempt", "" + claim.attempt()).observe(() -> run(jobId, claim));
    }

    private void run(long jobId, Job.Claim claim) {
        try {
            // 慢的部分（呼叫模型）在交易外執行，只回傳「要寫入什麼」
            Runnable save = switch (claim.type()) {
                case EXTRACT -> documents.extract(claim.targetId());
                case INVESTIGATE -> investigations.investigate(claim.id(), claim.targetId(), claim.actor(), claim.lastAttempt());
                case REMATCH -> { invoices.autoRematch(claim.targetId()); yield () -> {}; }
            };
            tx.executeWithoutResult(s -> {
                // 結果與完成狀態同一交易；執行權已被接手時整批放棄，避免舊結果覆蓋新結果
                if (jobs.complete(claim)) save.run();
                else log.warn("任務 {} 的執行權已失效，捨棄結果", jobId);
            });
        } catch (ApiException | IllegalArgumentException e) {
            jobs.fail(claim, e.getMessage(), true); // 重試也不會變好
        } catch (AgentUnavailableException e) {
            if (jobs.defer(claim, e.getMessage())) log.info("任務 {} 等待 Agent 恢復", jobId);
            else jobs.fail(claim, e.getMessage(), false);
        } catch (RuntimeException e) {
            log.warn("任務 {} 第 {} 次執行失敗", jobId, claim.attempt(), e);
            jobs.fail(claim, "執行失敗：" + e.getClass().getSimpleName(), false);
        }
    }
}
