package tw.apflow.agent;

import static tw.apflow.agent.Diagnosis.Action.*;
import static tw.apflow.match.Finding.Code.*;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;
import tw.apflow.agent.CaseFile.Issue;
import tw.apflow.match.Finding;

/** 查核模型的診斷、產生報告，以及沒有模型時的規則診斷。純函式，方便大量測試與評測重放。 */
public final class Diagnostician {
    private static final Pattern FORBIDDEN = Pattern.compile("\\p{N}|https?:|www\\.|匯款|汇款|帳號|账号|帳戶|账户|轉帳|转账|付款|核准|放行|已聯絡|已联络", Pattern.CASE_INSENSITIVE);
    private static final Map<Diagnosis.Action, Set<Finding.Code>> REQUIRES = Map.of(
            WAIT_FOR_RECEIPT, Set.of(QTY_OVER_RECEIVED), CONFIRM_ITEM_MAPPING, Set.of(ITEM_UNMAPPED), CONFIRM_UNIT, Set.of(UNIT_MISMATCH),
            CHECK_DUPLICATE, Set.of(POSSIBLE_DUPLICATE, SAME_NUMBER_OTHER_PERIOD),
            REQUEST_CREDIT_NOTE, Set.of(PRICE_OVER_PO, QTY_OVER_RECEIVED, QTY_OVER_ORDERED, LINE_AMOUNT_MISMATCH, TAX_AMOUNT_MISMATCH));

    private Diagnostician() {}

    /** 回傳給模型看的錯誤訊息；空清單代表可採用。 */
    public static List<String> check(Diagnosis d, CaseFile c) {
        if (d == null || d.action() == null) return List.of("缺少 items 或 action");
        var errors = new ArrayList<String>();
        var pending = new LinkedHashMap<String, Issue>();
        c.open().forEach(i -> pending.put(i.id(), i));
        for (var item : d.items()) {
            var issue = pending.remove(item.issueId());
            if (issue == null) {
                errors.add("issueId 不存在、重複或不需說明：" + item.issueId());
                continue;
            }
            if (item.causes() == null || item.causes().isEmpty()) errors.add(issue.id() + " 至少要有一個原因，看不出來請用 UNEXPLAINED");
            else if (item.causes().size() > 1 && item.causes().stream().anyMatch(x -> x != null && x.type() == CauseType.UNEXPLAINED))
                errors.add(issue.id() + " 已經找到原因，就不能同時說看不出原因（UNEXPLAINED）");
            else item.causes().forEach(cause -> checkCause(cause, issue, d, c, errors));
            String h = item.hypothesis();
            if (h != null && (h.length() > 100 || FORBIDDEN.matcher(Normalizer.normalize(h, Normalizer.Form.NFKC)).find()))
                errors.add(issue.id() + " 的 hypothesis 限 100 字，且不可含數字、網址、付款或核准相關文字");
        }
        pending.keySet().forEach(id -> errors.add("漏了異常 " + id));
        var seen = new HashSet<Integer>();
        for (var a : d.aliasSuggestions())
            if (!seen.add(a.lineSeq()) || c.fact("PO#" + a.sku()).isEmpty() || c.open().stream().noneMatch(i -> i.code() == ITEM_UNMAPPED && Objects.equals(i.lineSeq(), a.lineSeq())))
                errors.add("aliasSuggestions 無效：第 " + a.lineSeq() + " 行 → " + a.sku());
        for (var a : d.aliasSuggestions()) c.invoiceLine(a.lineSeq()).ifPresent(line -> c.fact("PO#" + a.sku()).ifPresent(po ->
                Specs.conflict(line.external().get("description"), po.text("description")).ifPresent(why -> errors.add("第 " + a.lineSeq() + " 行與 " + a.sku() + " 規格不同：" + why + "，不是同一個品項；沒有其他相符的品項時請用 NOT_ON_PO"))));
        var needed = REQUIRES.get(d.action());
        if (needed != null && c.open().stream().noneMatch(i -> needed.contains(i.code()))) errors.add("action " + d.action() + " 與異常不符");
        // 退回的貨要找供應商處理：只轉內部人員等於沒有下一步，整張退回則連已驗收的也不付；內容可疑時才例外
        if ((d.action() == MANUAL_REVIEW || d.action() == REJECT) && c.warnings().isEmpty() && c.open().stream().allMatch(i -> i.code() == QTY_OVER_RECEIVED) && insteadOfWaiting(c).filter(x -> x == ASK_SUPPLIER).isPresent())
            errors.add("短少的數量是驗收時退回的，要和供應商處理；action 請用 ASK_SUPPLIER 或 REQUEST_CREDIT_NOTE");
        if (d.action() == WAIT_FOR_RECEIPT && c.open().stream().allMatch(i -> i.code() == QTY_OVER_RECEIVED)) {
            var better = insteadOfWaiting(c);
            if (better.isPresent()) errors.add(better.get() == REQUEST_CREDIT_NOTE
                    ? "會計在舊案寫明這家供應商短收不補送，這次也沒有會補送的說明，action 不能是 WAIT_FOR_RECEIPT，請用 REQUEST_CREDIT_NOTE"
                    : "短少的數量是驗收時退回的，沒有會補送的說明，等收貨等不到；action 請用 ASK_SUPPLIER 或 REQUEST_CREDIT_NOTE");
        }
        // 說「採購單上沒有」卻要人去確認品名對應，結論自相矛盾，會計會白跑一趟
        if (d.action() == CONFIRM_ITEM_MAPPING && d.items().stream().noneMatch(i -> i.causes() != null && i.causes().stream().anyMatch(x -> x != null && x.type() == CauseType.LIKELY_SAME_ITEM)))
            errors.add("action CONFIRM_ITEM_MAPPING 只用在判斷為同一品項（LIKELY_SAME_ITEM）時；採購單上沒有這個品項時，請改用 ASK_SUPPLIER、MANUAL_REVIEW 或 REJECT");
        if (d.action() != CONFIRM_ITEM_MAPPING && !d.aliasSuggestions().isEmpty() && c.open().stream().allMatch(i -> i.code() == ITEM_UNMAPPED))
            errors.add("已經提出 aliasSuggestions，下一步就是請人確認：action 請用 CONFIRM_ITEM_MAPPING");
        if (blocked(c) && !Set.of(REJECT, ASK_SUPPLIER, MANUAL_REVIEW).contains(d.action()))
            errors.add("存在不可放行的異常，action 只能是 REJECT、ASK_SUPPLIER 或 MANUAL_REVIEW");
        return errors;
    }

    private static void checkCause(Diagnosis.Cause cause, Issue issue, Diagnosis d, CaseFile c, List<String> errors) {
        if (cause == null || cause.type() == null || !cause.type().appliesTo(issue)) {
            errors.add(issue.id() + " 不適用這個原因類別");
            return;
        }
        if (match(cause, issue, c).isEmpty()) {
            var valid = cause.type().claims(c, issue).stream().map(CauseType.Claim::refs).distinct().toList();
            errors.add(issue.id() + (valid.isEmpty() ? " 的資料不支持原因 " + cause.type() : " 使用 " + cause.type() + " 時，evidenceRefs 必須包含其中一組（補上引用即可，不必放棄這個原因）：" + valid));
        } else if (cause.type() == CauseType.LIKELY_SAME_ITEM && d.aliasSuggestions().stream()
                .noneMatch(a -> Objects.equals(a.lineSeq(), issue.lineSeq()) && cause.evidenceRefs().contains("PO#" + a.sku())))
            errors.add(issue.id() + " 使用 LIKELY_SAME_ITEM 時，aliasSuggestions 要有同一行、同一料號");
    }

    private static Optional<CauseType.Claim> match(Diagnosis.Cause cause, Issue issue, CaseFile c) {
        var refs = cause.evidenceRefs() == null ? List.<String>of() : cause.evidenceRefs();
        return cause.type().claims(c, issue).stream().filter(x -> refs.containsAll(x.refs())).findFirst();
    }

    private static final Pattern WILL_ARRIVE = Pattern.compile("(?<!不)(?<!不會)(?<!不再)(?<!無法)(?:補送|補貨|補足|補寄|補齊|換貨|重送|再送|後送)|(?:預計|即將|將於|剩下|其餘|下週|明天|隔天)[^。]{0,16}(?:送達|到貨|送來|送到)");
    private static final Pattern NEVER_ARRIVES = Pattern.compile("不(?:會|再|予|用)?再?補(?:送|貨)|一律.{0,10}折讓");

    /** 只差數量時，等收貨是否合理。退回的貨不會自己補來；會計寫過這家不補送，也不該再等。回傳空值代表可以等。 */
    private static Optional<Diagnosis.Action> insteadOfWaiting(CaseFile c) {
        if (c.of(CaseFile.Kind.RECEIPT).stream().anyMatch(r -> WILL_ARRIVE.matcher(Objects.toString(r.external().get("note"), "")).find())) return Optional.empty();
        boolean returned = c.open().stream().allMatch(i -> c.invoiceLine(i.lineSeq()).filter(l -> l.text("sku") != null).map(l -> {
            var short_ = c.fact("PO#" + l.text("sku")).map(po -> po.number("ordered").subtract(po.number("received"))).orElse(null);
            var back = c.of(CaseFile.Kind.RECEIPT).stream().filter(r -> l.text("sku").equals(r.text("sku")) && r.number("rejected") != null).map(r -> r.number("rejected")).reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
            return short_ != null && back.signum() > 0 && back.compareTo(short_) >= 0;
        }).orElse(false));
        if (returned) return Optional.of(ASK_SUPPLIER);
        return c.pastCases().stream().anyMatch(p -> p.note() != null && NEVER_ARRIVES.matcher(p.note()).find()) ? Optional.of(REQUEST_CREDIT_NOTE) : Optional.empty();
    }

    /**
     * 模型的判斷對、只有引用寫錯時，由程式換成唯一成立的那組證據（完全不附證據的不算）；資料不支持的原因則拿掉，其餘保留。
     * 改完仍要重新通過 check，所以不會放進任何資料不支持的說法。
     */
    static Diagnosis repair(Diagnosis d, CaseFile c) {
        if (d == null || d.items() == null) return d;
        var items = d.items().stream().map(item -> {
            var issue = c.open().stream().filter(i -> i.id().equals(item.issueId())).findFirst().orElse(null);
            if (issue == null || item.causes() == null) return item;
            var causes = new ArrayList<Diagnosis.Cause>();
            for (var x : item.causes()) {
                if (x == null || x.type() == null || !x.type().appliesTo(issue)) continue;
                var claims = x.type().claims(c, issue);
                if (match(x, issue, c).isPresent()) causes.add(x);
                else if (claims.size() == 1 && x.evidenceRefs() != null && !x.evidenceRefs().isEmpty()) causes.add(new Diagnosis.Cause(x.type(), claims.getFirst().refs()));
            }
            if (causes.size() > 1) causes.removeIf(x -> x.type() == CauseType.UNEXPLAINED);
            return new Diagnosis.Item(item.issueId(), causes, item.hypothesis());
        }).toList();
        return new Diagnosis(items, d.action(), d.aliasSuggestions());
    }

    private static boolean blocked(CaseFile c) { return c.issues().stream().anyMatch(i -> i.severity() == Finding.Severity.BLOCK); }

    /** 只接受已通過 check 的診斷。模型多附的引用不會顯示，只留真正支持該說法的證據。 */
    public static Report render(Diagnosis d, CaseFile c) {
        var items = new ArrayList<Report.Item>();
        for (var issue : c.open()) {
            var item = d.items().stream().filter(x -> x.issueId().equals(issue.id())).findFirst().orElseThrow();
            var causes = item.causes().stream().map(x -> {
                var claim = match(x, issue, c).orElseThrow();
                return new Report.Cause(x.type(), claim.text(), claim.quote(), claim.refs());
            }).distinct().toList();
            String h = item.hypothesis() == null || item.hypothesis().isBlank() ? null : item.hypothesis().strip();
            items.add(new Report.Item(issue.id(), issue.code(), issue.lineSeq(), describe(issue), causes, h));
        }
        var aliases = d.aliasSuggestions().stream()
                .map(a -> new Report.Alias(a.lineSeq(), a.sku(), c.fact("PO#" + a.sku()).orElseThrow().text("description"))).toList();
        return new Report(c.warnings(), items, d.action(), supplierMessage(d.action(), c), aliases);
    }

    /** 規則版：列出所有成立的原因，不猜品名、不推測。這也是評測時用來比較模型的基準。 */
    public static Diagnosis byRules(CaseFile c) {
        var items = c.open().stream().map(issue -> {
            var causes = Arrays.stream(CauseType.values()).filter(t -> t != CauseType.LIKELY_SAME_ITEM && t != CauseType.UNEXPLAINED)
                    .flatMap(t -> t.claims(c, issue).stream().map(x -> new Diagnosis.Cause(t, x.refs()))).toList();
            return new Diagnosis.Item(issue.id(), causes.isEmpty() ? List.of(new Diagnosis.Cause(CauseType.UNEXPLAINED, List.of())) : causes, null);
        }).toList();
        return new Diagnosis(items, ruleAction(c), List.of());
    }

    private static Diagnosis.Action ruleAction(CaseFile c) {
        if (blocked(c)) return MANUAL_REVIEW;
        var codes = new HashSet<Finding.Code>();
        c.open().forEach(i -> codes.add(i.code()));
        if (codes.contains(SAME_NUMBER_OTHER_PERIOD) || codes.contains(POSSIBLE_DUPLICATE)) return CHECK_DUPLICATE;
        if (codes.contains(ITEM_UNMAPPED)) return MANUAL_REVIEW; // 規則看不懂品名，無法提出對應
        if (codes.contains(UNIT_MISMATCH)) return CONFIRM_UNIT;
        if (codes.contains(PRICE_OVER_PO) || codes.contains(TAX_AMOUNT_MISMATCH) || codes.contains(QTY_OVER_ORDERED)) return ASK_SUPPLIER;
        return codes.contains(QTY_OVER_RECEIVED) ? insteadOfWaiting(c).orElse(WAIT_FOR_RECEIPT) : MANUAL_REVIEW;
    }

    static String describe(Issue i) {
        String s = (i.lineSeq() == null ? "" : "第 " + i.lineSeq() + " 行：") + i.message();
        return i.expected() == null || i.actual() == null ? s : s + "（應為 " + CauseType.plain(i.expected()) + "，發票為 " + CauseType.plain(i.actual()) + "）";
    }

    /** 固定範本，不引用收貨備註等內部內容。 */
    private static String supplierMessage(Diagnosis.Action action, CaseFile c) {
        if (action != ASK_SUPPLIER && action != REQUEST_CREDIT_NOTE) return null;
        var inv = c.fact("INV").orElseThrow();
        var sb = new StringBuilder("您好：\n\n我們核對發票 " + inv.text("invoiceNo") + "（" + inv.text("date") + "）時，發現以下內容與採購資料不同：\n");
        c.open().forEach(i -> sb.append("・").append(describe(i)).append('\n'));
        return sb.append(action == REQUEST_CREDIT_NOTE ? "\n想請您協助確認；若內容無誤，麻煩開立折讓單。謝謝。" : "\n想請您協助確認原因，謝謝。").toString();
    }
}
