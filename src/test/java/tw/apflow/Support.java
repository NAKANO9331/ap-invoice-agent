package tw.apflow;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.test.context.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 真實 PostgreSQL + 真實 HTTP；只有模型端點是替身。 */
final class Support {
    static final String PASSWORD = UUID.randomUUID().toString();
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final HttpClient HTTP = HttpClient.newHttpClient();

    record Reply(int status, JsonNode body) {}

    static void props(DynamicPropertyRegistry r) {
        try {
            var pg = EmbeddedPostgres.start();
            r.add("spring.datasource.url", () -> pg.getJdbcUrl("postgres", "postgres"));
            r.add("spring.datasource.username", () -> "postgres");
            r.add("apflow.buyer-tax-id", () -> "12345675");
            r.add("apflow.user-password", () -> PASSWORD);
            r.add("apflow.jobs.transport", () -> "local");
            r.add("apflow.jobs.poll-interval", () -> "50ms");
            r.add("apflow.jobs.retry-delay", () -> "50ms");
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static Reply call(int port, String user, String method, String path, Object body) {
        try {
            var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("Content-Type", "application/json");
            if (user != null) b.header("Authorization", "Basic " + Base64.getEncoder().encodeToString((user + ":" + PASSWORD).getBytes()));
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body instanceof String s ? s : JSON.writeValueAsString(body)));
            var res = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(res.statusCode(), res.body().isBlank() ? null : JSON.readTree(res.body()));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static Map<String, Object> line(String desc, String unit, int qty, int price) {
        return Map.of("description", desc, "unit", unit, "qty", qty, "unitPrice", price, "amount", qty * price);
    }

    static Map<String, Object> invoice(String no, String po, List<Map<String, Object>> lines) {
        int sales = lines.stream().mapToInt(l -> (int) l.get("amount")).sum(), tax = (int) Math.round(sales * 0.05);
        var m = new HashMap<String, Object>(Map.of("invoiceNo", no, "invoiceDate", "2026-12-01", "sellerTaxId", "04595257", "sellerName", "測試文具行",
                "buyerTaxId", "12345675", "salesAmount", sales, "taxType", "1", "taxRate", 0.05, "taxAmount", tax, "totalAmount", sales + tax));
        m.put("poNo", po);
        m.put("lines", lines);
        return Map.of("invoice", m);
    }

    static void po(int port, String poNo, int qty, int price, int received) {
        call(port, "erp", "POST", "/api/erp/suppliers", Map.of("taxId", "04595257", "name", "測試文具行")); // 已存在時回 409，可忽略
        must(call(port, "erp", "POST", "/api/erp/purchase-orders", Map.of("poNo", poNo, "supplierTaxId", "04595257",
                "lines", List.of(Map.of("sku", "PAPER-A4", "description", "A4 影印紙 80g", "unit", "包", "qty", qty, "unitPrice", price)))));
        if (received > 0) receive(port, poNo, received);
    }

    static void receive(int port, String poNo, int qty) {
        must(call(port, "erp", "POST", "/api/erp/goods-receipts", Map.of("grNo", "GR-" + UUID.randomUUID(), "poNo", poNo, "receivedOn", "2026-12-01",
                "lines", List.of(Map.of("sku", "PAPER-A4", "accepted", qty)))));
    }

    static JsonNode waitFor(java.util.function.Supplier<JsonNode> read, java.util.function.Predicate<JsonNode> done) {
        JsonNode last = null;
        for (long end = System.currentTimeMillis() + 15_000; System.currentTimeMillis() < end; ) {
            last = read.get();
            if (last != null && done.test(last)) return last;
            try { Thread.sleep(30); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        }
        throw new AssertionError("逾時：" + last);
    }

    static JsonNode waitJob(int port, long id) {
        return waitFor(() -> call(port, "clerk", "GET", "/api/jobs/" + id, null).body(), j -> Set.of("SUCCEEDED", "FAILED").contains(j.get("status").asString()));
    }

    static void must(Reply r) { if (r.status() != 201) throw new AssertionError(r.toString()); }

    /** OpenAI 相容端點替身：依序回傳預先排定的回應，並保留收到的請求。 */
}
