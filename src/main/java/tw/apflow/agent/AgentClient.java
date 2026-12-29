package tw.apflow.agent;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tw.apflow.config.ApflowProperties;

/** 呼叫 Python Agent 服務。回傳內容一律視為不可信。 */
@Component
class AgentClient {
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Usage(String model, String promptVersion, Integer llmCalls, Integer inputTokens, Integer outputTokens, Integer peakInputTokens, Boolean repaired) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Reply(Diagnosis diagnosis, String stopReason, Usage usage) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Extraction(InvoiceExtractor.Fields fields) {}

    private final RestClient http;
    private final boolean photos;

    AgentClient(ApflowProperties props, RestClient.Builder builder) {
        var cfg = props.agent();
        photos = cfg.enabled() && cfg.photos();
        if (!cfg.enabled()) {
            http = null;
            return;
        }
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(cfg.timeout());
        http = builder.baseUrl(cfg.url()).requestFactory(factory).defaultHeader("X-Agent-Secret", cfg.secret()).build();
    }

    boolean enabled() { return http != null; }

    boolean readsPhotos() { return photos; }

    InvoiceExtractor.Fields extract(byte[] image, String mime) {
        return AgentUnavailableException.guard(() -> http.post().uri("/extractions").contentType(MediaType.APPLICATION_JSON).body(Map.of("mime", mime, "image", Base64.getEncoder().encodeToString(image)))
                .retrieve().body(Extraction.class)).fields();
    }

    Reply investigate(UUID run, String token) {
        return AgentUnavailableException.guard(() -> http.post().uri("/investigations").contentType(MediaType.APPLICATION_JSON).body(Map.of("runId", run, "token", token)).retrieve().body(Reply.class));
    }
}
