package tw.apflow.job;

import java.util.UUID;

public record Job(long id, Type type, UUID targetId, Status status, int attempts, String error) {
    public enum Type { EXTRACT, INVESTIGATE, REMATCH }
    public enum Status { QUEUED, RUNNING, SUCCEEDED, FAILED }

    /** 取得執行權後的憑證；token 過期或被別人接手時，complete 會失敗。 */
    public record Claim(long id, Type type, UUID targetId, String actor, int attempt, boolean lastAttempt, UUID token) {}
}
