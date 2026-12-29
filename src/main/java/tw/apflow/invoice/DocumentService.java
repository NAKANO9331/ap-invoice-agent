package tw.apflow.invoice;

import java.security.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tw.apflow.agent.InvoiceExtractor;
import tw.apflow.job.*;

/** 保存發票影像並產生草稿。沒有模型時仍可保存影像，改由人工輸入。 */
@Service
public class DocumentService {
    public record View(UUID id, String mime, JsonNode draft, Job job) {}
    public record Content(String mime, byte[] bytes) {}

    private final JdbcClient db;
    private final JsonMapper json;
    private final JobRepository jobs;
    private final InvoiceExtractor extractor;

    public DocumentService(JdbcClient db, JsonMapper json, JobRepository jobs, InvoiceExtractor extractor) {
        this.db = db;
        this.json = json;
        this.jobs = jobs;
        this.extractor = extractor;
    }

    @Transactional
    public View store(byte[] content, String actor) {
        String mime = sniff(content).toString();
        String hash = sha256(content);
        // 同一張影像重複上傳時沿用原紀錄，也不會重複呼叫模型
        boolean created = db.sql("insert into document (id, sha256, mime, content, created_by) values (?,?,?,?,?) on conflict (sha256) do nothing")
                .params(UUID.randomUUID(), hash, mime, content, actor).update() == 1;
        UUID id = db.sql("select id from document where sha256 = ?").param(hash).query(UUID.class).single();
        if (created && extractor.enabled()) jobs.enqueue(Job.Type.EXTRACT, id, actor);
        return view(id);
    }

    public View view(UUID id) {
        return db.sql("select mime, draft::text from document where id = ?").param(id).query((rs, n) -> new View(id, rs.getString(1),
                rs.getString(2) == null ? null : json.readTree(rs.getString(2)), jobs.latest(Job.Type.EXTRACT, id).orElse(null)))
                .optional().orElseThrow(DocumentService::missing);
    }

    public Content content(UUID id) {
        return db.sql("select mime, content from document where id = ?").param(id)
                .query((rs, n) -> new Content(rs.getString(1), rs.getBytes(2))).optional().orElseThrow(DocumentService::missing);
    }

    public View retry(UUID id, String actor) {
        if (!extractor.enabled()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "尚未啟用模型", Map.of());
        if (view(id).draft() == null) jobs.enqueue(Job.Type.EXTRACT, id, actor);
        return view(id);
    }

    public Runnable extract(UUID id) {
        var c = content(id);
        if (!extractor.enabled()) throw new IllegalArgumentException("尚未啟用模型");
        String draft = json.writeValueAsString(extractor.extract(c.bytes(), MimeTypeUtils.parseMimeType(c.mime())));
        return () -> db.sql("update document set draft = ?::jsonb where id = ?").params(draft, id).update();
    }

    /** 依檔案內容判斷格式，不相信副檔名。 */
    private static MimeType sniff(byte[] b) {
        if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return MimeTypeUtils.IMAGE_JPEG;
        if (b.length > 4 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return MimeTypeUtils.IMAGE_PNG;
        throw new IllegalArgumentException("只支援 JPEG 或 PNG");
    }

    private static String sha256(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static ApiException missing() { return new ApiException(HttpStatus.NOT_FOUND, "找不到影像", Map.of()); }
}
