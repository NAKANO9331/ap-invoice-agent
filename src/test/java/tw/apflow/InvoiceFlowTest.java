package tw.apflow;

import static org.assertj.core.api.Assertions.*;
import static tw.apflow.Support.*;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class InvoiceFlowTest {
    @DynamicPropertySource static void p(DynamicPropertyRegistry r) { props(r); }
    @Value("${local.server.port}") int port;
    @Autowired JdbcClient db;

    Reply submit(String no, String po, int qty, int price) { return call(port, "clerk", "POST", "/api/invoices", invoice(no, po, List.of(line("A4影印紙80g", "包", qty, price)))); }
    String path(Reply r, String action) { return "/api/invoices/" + r.body().get("id").asString() + action; }
    List<String> codes(Reply r) { return r.body().get("findings").valueStream().filter(f -> !f.get("severity").asString().equals("INFO")).map(f -> f.get("code").asString()).toList(); }
    List<Reply> together(List<Callable<Reply>> jobs) throws Exception {
        try (var pool = Executors.newFixedThreadPool(jobs.size())) {
            var out = new ArrayList<Reply>();
            for (var f : pool.invokeAll(jobs)) out.add(f.get());
            return out;
        }
    }

    @Test void happyPathAndRepeatedPaymentRequest() throws Exception {
        po(port, "PO-H", 100, 90, 100);
        var r = submit("HA00000001", "PO-H", 100, 90);
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.body().get("status").asString()).isEqualTo("MATCHED");
        assertThat(call(port, "treasury", "POST", path(r, "/payment-request"), null).status()).isEqualTo(409); // 尚未核准
        assertThat(call(port, "approver", "POST", path(r, "/approve"), Map.of("version", 1)).status()).isEqualTo(200);
        Callable<Reply> pay = () -> call(port, "treasury", "POST", path(r, "/payment-request"), null);
        var pays = together(Collections.nCopies(8, pay));
        assertThat(pays).allMatch(x -> x.status() == 200);
        assertThat(pays.stream().map(x -> x.body().get("id").asLong()).distinct()).hasSize(1);
        assertThat(db.sql("select count(*) from audit_log where action = 'PAYMENT_REQUESTED' and invoice_id = ?::uuid").param(r.body().get("id").asString()).query(Long.class).single()).isEqualTo(1);
    }

    @Test void concurrentDuplicateIsStoredOnce() throws Exception {
        po(port, "PO-D", 100, 90, 100);
        Callable<Reply> s = () -> submit("DA00000001", "PO-D", 10, 90);
        var rs = together(Collections.nCopies(8, s));
        assertThat(rs.stream().filter(r -> r.status() == 201)).hasSize(1);
        assertThat(rs.stream().filter(r -> r.status() == 409)).hasSize(7).allMatch(r -> r.body().has("existingId"));
    }

    @Test void concurrentInvoicesCannotShareTheSameReceivedQuantity() throws Exception {
        po(port, "PO-C", 100, 90, 100);
        var jobs = new ArrayList<Callable<Reply>>();
        for (int i = 0; i < 6; i++) { String no = "CA0000000" + i; jobs.add(() -> submit(no, "PO-C", 60, 90)); }
        var rs = together(jobs);
        assertThat(rs.stream().filter(r -> r.body().get("status").asString().equals("MATCHED"))).hasSize(1);
        assertThat(rs.stream().filter(r -> codes(r).contains("QTY_OVER_RECEIVED"))).hasSize(5);
    }

    @Test void lateReceiptRematchesAutomatically() {
        po(port, "PO-G", 10, 90, 0);
        var r = submit("GA00000001", "PO-G", 10, 90);
        assertThat(codes(r)).containsExactly("QTY_OVER_RECEIVED");
        receive(port, "PO-G", 10);
        waitFor(() -> call(port, "clerk", "GET", path(r, ""), null).body(), v -> v.get("status").asString().equals("MATCHED"));
    }

    @Test void creditNoteReducesPayable() {
        po(port, "PO-CR", 100, 90, 100);
        var r = submit("CR00000001", "PO-CR", 100, 95);
        assertThat(codes(r)).containsExactly("PRICE_OVER_PO");
        var tooMuch = Map.of("allowanceNo", "A1", "issuedOn", "2026-12-05", "taxAmount", 480, "lines", List.of(Map.of("lineSeq", 1, "qty", 0, "amount", 9600)));
        assertThat(call(port, "clerk", "POST", path(r, "/credit-notes"), tooMuch).status()).isEqualTo(422);
        var note = Map.of("allowanceNo", "A1", "issuedOn", "2026-12-05", "taxAmount", 25, "lines", List.of(Map.of("lineSeq", 1, "qty", 0, "amount", 500)));
        var credited = call(port, "clerk", "POST", path(r, "/credit-notes"), note);
        assertThat(credited.body().get("status").asString()).isEqualTo("MATCHED");
        assertThat(credited.body().get("payable").asInt()).isEqualTo(9450);
        assertThat(call(port, "clerk", "POST", path(r, "/credit-notes"), note).status()).isEqualTo(409); // 同一張折讓單不能算兩次
        assertThat(call(port, "approver", "POST", path(r, "/approve"), Map.of("version", 1)).status()).isEqualTo(409); // 舊畫面
        assertThat(call(port, "approver", "POST", path(r, "/approve"), Map.of("version", 2)).status()).isEqualTo(200);
        assertThat(call(port, "treasury", "POST", path(r, "/payment-request"), null).body().get("amount").asInt()).isEqualTo(9450);
    }

    @Test void unitConversionIsConfirmedOnceAndCountsInPoUnits() {
        po(port, "PO-U", 20, 90, 20);
        var r = call(port, "clerk", "POST", "/api/invoices", invoice("UA00000001", "PO-U", List.of(line("PAPER-A4", "箱", 2, 900))));
        assertThat(codes(r)).contains("UNIT_MISMATCH");
        var ok = call(port, "clerk", "POST", path(r, "/unit-conversions"), Map.of("lineSeq", 1, "factor", 10));
        assertThat(ok.body().get("status").asString()).isEqualTo("MATCHED");
        var more = submit("UA00000002", "PO-U", 1, 90); // 2 箱已用掉全部 20 包
        assertThat(codes(more)).contains("QTY_OVER_RECEIVED");
    }

    @Test void approvalRechecksDataAndRequiresReason() {
        po(port, "PO-S", 100, 90, 50);
        var r = submit("SA00000001", "PO-S", 100, 90);
        assertThat(codes(r)).containsExactly("QTY_OVER_RECEIVED");
        assertThat(call(port, "approver", "POST", path(r, "/approve"), Map.of("version", 1)).status()).isEqualTo(422);
        receive(port, "PO-S", 50);
        assertThat(call(port, "approver", "POST", path(r, "/approve"), Map.of("version", 1, "reason", "同意")).status()).isEqualTo(409);
        var now = call(port, "approver", "GET", path(r, ""), null).body(); // 409 之後，重算結果必須已保存
        assertThat(now.get("status").asString()).isEqualTo("MATCHED");
        assertThat(now.get("version").asInt()).isEqualTo(2);
        assertThat(call(port, "approver", "POST", path(r, "/approve"), Map.of("version", 2)).status()).isEqualTo(200);
    }

    @Test void hintsFromOtherInvoicesDoNotInvalidateApproval() {
        po(port, "PO-I1", 10, 77, 10);
        po(port, "PO-I2", 10, 77, 10);
        var first = submit("IA00000001", "PO-I1", 10, 77);
        var second = submit("IA00000002", "PO-I2", 10, 77);
        assertThat(second.body().at("/findings/0/code").asString()).isEqualTo("POSSIBLE_DUPLICATE");
        assertThat(call(port, "approver", "POST", path(first, "/approve"), Map.of("version", 1)).status()).isEqualTo(200);
    }

    @Test void datesAreNotShiftedByTimeZone() {
        po(port, "PO-T", 10, 90, 10);
        submit("TA00000001", "PO-T", 10, 90);
        var row = call(port, "clerk", "GET", "/api/invoices", null).body().valueStream()
                .filter(x -> x.get("invoice_no").asString().equals("TA00000001")).findFirst().orElseThrow();
        assertThat(row.get("invoice_date").asString()).isEqualTo("2026-12-01");
    }

    @Test void blockingErrorCannotBeOverridden() {
        po(port, "PO-B", 10, 90, 10);
        @SuppressWarnings("unchecked") var inv = new HashMap<>((Map<String, Object>) invoice("BA00000001", "PO-B", List.of(line("PAPER-A4", "包", 10, 90))).get("invoice"));
        inv.put("totalAmount", 9999);
        var r = call(port, "clerk", "POST", "/api/invoices", Map.of("invoice", inv));
        assertThat(codes(r)).contains("TOTAL_MISMATCH");
        assertThat(call(port, "approver", "POST", path(r, "/approve"), Map.of("version", 1, "reason", "老闆說可以")).status()).isEqualTo(409);
    }

    @Test void rejectedInvoiceReleasesQuantityAndNumber() {
        po(port, "PO-R", 10, 90, 10);
        var r = submit("RA00000001", "PO-R", 10, 90);
        assertThat(call(port, "approver", "POST", path(r, "/reject"), Map.of("version", 1, "reason", "開錯")).status()).isEqualTo(200);
        var again = submit("RA00000001", "PO-R", 10, 90);
        assertThat(again.status()).isEqualTo(201);
        assertThat(codes(again)).isEmpty();
    }

    @Test void aliasNeedsHumanAndUnlocksMatching() {
        po(port, "PO-A", 10, 90, 10);
        var r = call(port, "clerk", "POST", "/api/invoices", invoice("AA00000001", "PO-A", List.of(line("多功能事務紙", "包", 10, 90))));
        assertThat(codes(r)).containsExactly("ITEM_UNMAPPED");
        assertThat(call(port, "clerk", "POST", path(r, "/aliases"), Map.of("lineSeq", 1, "sku", "NOPE")).status()).isEqualTo(422);
        var done = call(port, "clerk", "POST", path(r, "/aliases"), Map.of("lineSeq", 1, "sku", "PAPER-A4"));
        assertThat(done.body().get("status").asString()).isEqualTo("MATCHED");
    }

    @Test void rolesAreSeparated() {
        po(port, "PO-X", 10, 90, 10);
        var r = submit("XA00000001", "PO-X", 10, 90);
        assertThat(call(port, null, "GET", path(r, ""), null).status()).isEqualTo(401);
        assertThat(call(port, "clerk", "POST", path(r, "/approve"), Map.of("version", 1)).status()).isEqualTo(403);
        assertThat(call(port, "approver", "POST", path(r, "/payment-request"), null).status()).isEqualTo(403);
        assertThat(call(port, "approver", "POST", path(r, "/aliases"), Map.of("lineSeq", 1, "sku", "PAPER-A4")).status()).isEqualTo(403);
        assertThat(call(port, "clerk", "POST", "/api/erp/suppliers", Map.of("taxId", "04595257", "name", "x")).status()).isEqualTo(403);
    }

    @Test void auditLogCannotBeRewritten() {
        po(port, "PO-L", 10, 90, 10);
        submit("LA00000001", "PO-L", 10, 90);
        assertThatThrownBy(() -> db.sql("delete from audit_log").update()).hasMessageContaining("append-only");
        assertThatThrownBy(() -> db.sql("truncate audit_log").update()).hasMessageContaining("append-only");
    }

    @Test void worksWithoutModel() {
        po(port, "PO-N", 10, 90, 0);
        var r = submit("NA00000001", "PO-N", 10, 90);
        var job = call(port, "clerk", "POST", path(r, "/investigate"), null);
        assertThat(job.status()).isEqualTo(202);
        assertThat(waitJob(port, job.body().get("jobId").asLong()).get("status").asString()).isEqualTo("SUCCEEDED");
        var i = call(port, "clerk", "GET", path(r, "/investigation"), null);
        assertThat(i.body().get("engine").asString()).isEqualTo("RULES");
        assertThat(i.body().at("/report/items/0/causes/0/type").asString()).isEqualTo("NOT_FULLY_RECEIVED");
    }
}
