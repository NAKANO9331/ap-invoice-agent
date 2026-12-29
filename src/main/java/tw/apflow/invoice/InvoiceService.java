package tw.apflow.invoice;

import static tw.apflow.invoice.InvoiceRepository.Status.*;

import java.math.*;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tw.apflow.invoice.InvoiceRepository.*;
import tw.apflow.match.*;

/** 所有會改變金流狀態的操作都在這裡，且只能由已驗證的使用者觸發；Agent 拿不到這個類別。 */
@Service
public class InvoiceService {
    public record View(UUID id, Status status, int version, String createdBy, String source, UUID documentId, InvoiceData invoice,
                       List<Finding> findings, BigDecimal payable, List<Map<String, Object>> creditNotes, MatchContext.Po po, List<Map<String, Object>> lineMatches) {}

    private final InvoiceRepository repo;
    private final TransactionTemplate tx;

    public InvoiceService(InvoiceRepository repo, TransactionTemplate tx) {
        this.repo = repo;
        this.tx = tx;
    }

    public View ingest(InvoiceData d, String source, UUID documentId, String actor) {
        try {
            return tx.execute(s -> {
                repo.lockPo(d.poNo());
                var result = MatchEngine.match(d, repo.context(d, null));
                UUID id = UUID.randomUUID();
                repo.insert(id, d, source, documentId, result.clean() ? MATCHED : EXCEPTION, actor);
                repo.saveMatch(id, result);
                repo.audit(actor, "INGESTED", id, Map.of("source", source, "invoiceNo", d.invoiceNo(), "findings", codes(result.findings())));
                return view(id);
            });
        } catch (DuplicateKeyException e) {
            var existing = repo.findActiveDuplicate(d);
            throw new ApiException(HttpStatus.CONFLICT, "這張發票已經入帳", existing.<Map<String, Object>>map(id -> Map.of("existingId", id)).orElse(Map.of()));
        }
    }

    public View view(UUID id) {
        var i = repo.find(id, false).orElseThrow(ApiException::notFound);
        return new View(id, i.status(), i.version(), i.createdBy(), i.source(), i.documentId(), i.data(), repo.findings(id),
                repo.payable(id), repo.creditNotes(id), repo.context(i.data(), id).po(), repo.lineMatches(id));
    }

    /** 收貨補登或品名對應確認後重算。 */
    public View rematch(UUID id, String actor) {
        return tx.execute(s -> {
            var inv = open(id);
            recompute(inv, actor, false);
            return view(id);
        });
    }

    /** 收貨後由背景任務觸發。發票若已核准或退件就不必處理。 */
    public void autoRematch(UUID id) {
        tx.executeWithoutResult(s -> {
            var inv = repo.find(id, true).orElseThrow(ApiException::notFound);
            if (inv.status() != MATCHED && inv.status() != EXCEPTION) return;
            repo.lockPo(inv.data().poNo());
            recompute(inv, "system", false);
        });
    }

    public View confirmUnit(UUID id, int lineSeq, BigDecimal factor, String actor) {
        return tx.execute(s -> {
            var inv = open(id);
            var ctx = repo.context(inv.data(), id);
            if (lineSeq < 1 || lineSeq > inv.data().lines().size()) throw bad("明細序號不存在");
            String unit = inv.data().lines().get(lineSeq - 1).unit();
            var mapping = MatchEngine.match(inv.data(), ctx).mappings().get(lineSeq - 1);
            if (unit == null || mapping == null) throw bad("請先完成品名對應，且發票明細必須有單位");
            var line = ctx.po().lines().stream().filter(l -> l.id() == mapping.poLineId()).findFirst().orElseThrow();
            if (MatchEngine.normalize(unit).equals(MatchEngine.normalize(line.unit()))) throw bad("單位相同，不需要換算");
            repo.saveUnitFactor(ctx.supplierId(), line.sku(), unit, factor, actor);
            repo.audit(actor, "UNIT_CONFIRMED", id, Map.of("sku", line.sku(), "from", unit, "to", line.unit(), "factor", factor));
            recompute(inv, actor, true);
            return view(id);
        });
    }

    public View addCreditNote(UUID id, CreditNote c, String actor) {
        return tx.execute(s -> {
            var inv = open(id);
            var credits = repo.context(inv.data(), id).credits();
            var seen = new HashSet<Integer>();
            BigDecimal amount = BigDecimal.ZERO;
            for (var l : c.lines()) {
                if (l.lineSeq() > inv.data().lines().size()) throw bad("明細序號不存在：" + l.lineSeq());
                if (!seen.add(l.lineSeq())) throw bad("同一張折讓單的明細序號重複：" + l.lineSeq());
                var line = inv.data().lines().get(l.lineSeq() - 1);
                var before = credits.getOrDefault(l.lineSeq(), MatchContext.Credit.NONE);
                if (before.qty().add(l.qty()).compareTo(line.qty()) > 0 || before.amount().add(l.amount()).compareTo(line.amount()) > 0)
                    throw bad("第 " + l.lineSeq() + " 行累計折讓超過原發票");
                amount = amount.add(l.amount());
            }
            BigDecimal tax = amount.multiply(inv.data().taxRate()).setScale(0, RoundingMode.HALF_UP);
            if (tax.subtract(c.taxAmount()).abs().compareTo(BigDecimal.ONE) > 0) throw bad("折讓稅額不符，應約為 " + tax.toPlainString());
            if (repo.creditedTax(id).add(c.taxAmount()).compareTo(inv.data().taxAmount()) > 0) throw bad("累計折讓稅額超過原發票");
            if (c.issuedOn().isBefore(inv.data().invoiceDate())) throw bad("折讓日期早於發票日期");
            repo.insertCreditNote(id, c, amount, actor);
            repo.audit(actor, "CREDIT_NOTE_ADDED", id, Map.of("allowanceNo", c.allowanceNo(), "amount", amount, "tax", c.taxAmount()));
            recompute(inv, actor, true);
            return view(id);
        });
    }

    public View confirmAlias(UUID id, int lineSeq, String sku, String actor) {
        return tx.execute(s -> {
            var inv = open(id);
            var ctx = repo.context(inv.data(), id);
            if (lineSeq < 1 || lineSeq > inv.data().lines().size()) throw bad("明細序號不存在");
            if (ctx.po() == null || ctx.supplierId() == null || ctx.po().supplierId() != ctx.supplierId()
                    || ctx.po().lines().stream().noneMatch(l -> l.sku().equals(sku)))
                throw bad("料號不在這張發票的採購單內");
            String description = inv.data().lines().get(lineSeq - 1).description();
            repo.saveAlias(ctx.supplierId(), description, sku, actor);
            repo.audit(actor, "ALIAS_CONFIRMED", id, Map.of("description", description, "sku", sku, "agentSuggested", Objects.toString(repo.suggestedSku(id, lineSeq), "")));
            recompute(inv, actor, true);
            return view(id);
        });
    }

    public View approve(UUID id, int expectedVersion, String reason, String actor) {
        // 先提交重算結果，再回報衝突；若直接拋例外，新的比對結果會被一起回滾
        boolean stale = Boolean.TRUE.equals(tx.execute(s -> {
            var inv = open(id);
            if (inv.version() != expectedVersion) throw ApiException.conflict("發票已被更新，請重新檢視後再核准");
            if (inv.createdBy().equals(actor)) throw new ApiException(HttpStatus.FORBIDDEN, "建檔人不能核准自己的發票", Map.of());
            var fresh = MatchEngine.match(inv.data(), repo.context(inv.data(), id));
            if (!same(fresh.findings(), repo.findings(id))) {
                recompute(inv, actor, true);
                return true;
            }
            if (fresh.blocked()) throw ApiException.conflict("存在不可放行的異常");
            if (!fresh.clean() && (reason == null || reason.isBlank())) throw bad("放行有異常的發票必須填寫理由");
            BigDecimal payable = repo.payable(id);
            if (payable.signum() <= 0) throw ApiException.conflict("折讓後已無應付金額，請改為退件");
            repo.saveMatch(id, fresh);
            repo.setStatus(id, APPROVED);
            repo.audit(actor, "APPROVED", id, Map.of("version", expectedVersion, "payable", payable, "reason", reason == null ? "" : reason, "overridden", codes(fresh.findings().stream().filter(f -> f.severity() != Finding.Severity.INFO).toList())));
            return false;
        }));
        if (stale) throw ApiException.conflict("採購或收貨資料已變動，已重新比對，請重新檢視");
        return view(id);
    }

    public View reject(UUID id, int expectedVersion, String reason, String actor) {
        return tx.execute(s -> {
            var inv = open(id);
            if (inv.version() != expectedVersion) throw ApiException.conflict("發票已被更新，請重新檢視");
            repo.setStatus(id, REJECTED);
            repo.audit(actor, "REJECTED", id, Map.of("version", expectedVersion, "reason", reason));
            return view(id);
        });
    }

    /** 可安全重試：第二次呼叫回傳同一筆請款，不會重複建立。此處只建立請款單，不會實際匯款。 */
    public Map<String, Object> requestPayment(UUID id, String actor) {
        return tx.execute(s -> {
            var inv = repo.find(id, true).orElseThrow(ApiException::notFound);
            if (inv.status() == PAYMENT_REQUESTED) return repo.paymentRequest(id);
            if (inv.status() != APPROVED) throw ApiException.conflict("只有已核准的發票可以請款");
            BigDecimal payable = repo.payable(id); // 核准後不能再加折讓，因此與核准時相同
            if (repo.insertPaymentRequest(id, payable, actor)) {
                repo.setStatus(id, PAYMENT_REQUESTED);
                repo.audit(actor, "PAYMENT_REQUESTED", id, Map.of("amount", payable));
            }
            return repo.paymentRequest(id);
        });
    }

    private Stored open(UUID id) {
        var inv = repo.find(id, true).orElseThrow(ApiException::notFound);
        if (inv.status() != MATCHED && inv.status() != EXCEPTION) throw ApiException.conflict("發票狀態為 " + inv.status() + "，不能再變更");
        repo.lockPo(inv.data().poNo());
        return inv;
    }

    /** 結果沒變時不提高版本，免得背景重算讓核准人白白重看一次。 */
    private void recompute(Stored inv, String actor, boolean force) {
        var r = MatchEngine.match(inv.data(), repo.context(inv.data(), inv.id()));
        boolean unchanged = same(r.findings(), repo.findings(inv.id()));
        repo.saveMatch(inv.id(), r);
        if (unchanged && !force) return;
        repo.setStatus(inv.id(), r.clean() ? MATCHED : EXCEPTION);
        repo.audit(actor, "REMATCHED", inv.id(), Map.of("findings", codes(r.findings())));
    }

    /** INFO 只是提示，別張發票入帳也可能新增 INFO，不應因此擋下核准。 */
    private static boolean same(List<Finding> a, List<Finding> b) { return decisive(a).equals(decisive(b)); }

    private static List<String> decisive(List<Finding> f) {
        return f.stream().filter(x -> x.severity() != Finding.Severity.INFO).map(InvoiceService::key).toList();
    }

    private static String key(Finding f) {
        return f.code() + "|" + f.severity() + "|" + f.lineSeq() + "|" + plain(f.expected()) + "|" + plain(f.actual());
    }

    private static String plain(java.math.BigDecimal b) { return b == null ? "" : b.stripTrailingZeros().toPlainString(); }

    private static List<String> codes(List<Finding> f) { return f.stream().map(x -> x.code().name()).toList(); }

    private static ApiException bad(String m) { return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, m, Map.of()); }
}
