package tw.apflow.job;

/** 只傳任務編號。send 正常返回代表 broker 已確認收下。 */
public interface JobTransport {
    void send(long jobId);
}
