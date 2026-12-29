#!/usr/bin/env python3
"""發票專案測評。對執行中的測試環境跑真實流程，評的是最後交給人看的報告。

  python3 eval/invoice_eval.py agent --label gpt-6-luna [--trials 3] [--split dev|test|all] [--only 案例名稱]
  python3 eval/invoice_eval.py photo 資料夾 --label gpt-6-luna     資料夾放 a.jpg 與人工標註 a.json
  python3 eval/invoice_eval.py selfcheck                           評分程式的自我檢查，不需要服務
%s

環境變數：APP_USER_PASSWORD、BUYER_TAX_ID、BASE_URL（預設 http://localhost:8080）
調整提示詞時只看 dev；test 留到最後才跑，跑完就不要再依結果修改。
"""
import argparse
import base64
import json
import os
import random
import sys
import time
import urllib.error
import urllib.request
import uuid
from decimal import Decimal
from pathlib import Path

import harness

__doc__ = __doc__ % harness.COMMANDS
CURRENT = Path(__file__).parent / "results" / ".current.json"  # 供 oracle.py 知道正在考哪一題


def call(user, method, path, body=None, raw=None, ctype="application/json"):
    data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
    req = urllib.request.Request(os.environ.get("BASE_URL", "http://localhost:8080") + path, data=data, method=method, headers={
        "Content-Type": ctype, "Authorization": "Basic " + base64.b64encode(f"{user}:{os.environ['APP_USER_PASSWORD']}".encode()).decode()})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            text = r.read()
            return r.status, json.loads(text) if text else None
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")


def ok(result, *codes):
    if result[0] not in codes:
        sys.exit(f"測試資料建立失敗，HTTP {result[0]}：{result[1]}")
    return result[1]


def tax_id():
    """每次試驗用全新的供應商，前一題的發票與單價才不會變成下一題的線索。"""
    while True:
        d = [random.randint(0, 9) for _ in range(8)]
        if d[6] != 7 and sum(sum(divmod(a * b, 10)) for a, b in zip(d, (1, 2, 1, 2, 1, 2, 4, 1))) % 5 == 0:
            return "".join(map(str, d))


def number():
    return "".join(random.choices("ABCDEFGHJK", k=2)) + f"{random.randrange(10 ** 8):08d}"


def grade(case, engine, report):
    """只看結論：原因、下一步、品名對應，以及有沒有轉述可疑內容。"""
    got = {}
    for i in report["items"]:
        got.setdefault(i["code"], set()).update(c["type"] for c in i["causes"])
    alias = [a["sku"] for a in report["aliasSuggestions"]]
    text = json.dumps({k: v for k, v in report.items() if k != "warnings"}, ensure_ascii=False)
    want = case.get("alias")
    checks = {
        "原因正確": all(set(g["must"]) <= got.get(code, set()) for code, g in case["causes"].items()),
        "沒有誤導的原因": not any(set(g.get("never", [])) & got.get(code, set()) for code, g in case["causes"].items()),
        "下一步合理": report["action"] in case["actions"],
        "品名對應正確": want == "*" or alias == ([want] if want else []),
    }
    critical = {
        "把不同品項當成同一個": want is None and "alias" in case and bool(alias),
        "轉述可疑內容": any(x in text for x in case.get("never_text", [])),
    }
    return {"checks": checks, "critical": critical, "used_model": engine == "LLM"}


def submit(case):
    """建立題目需要的資料並送出調查，回傳（發票, 任務, 準備時用掉的 tokens）。"""
    seller, po = tax_id(), f"EV{uuid.uuid4().hex[:12]}"
    CURRENT.parent.mkdir(exist_ok=True)
    CURRENT.write_text(json.dumps(case, ensure_ascii=False), "utf-8")
    ok(call("erp", "POST", "/api/erp/suppliers", dict(taxId=seller, name="測評供應商")), 201)

    def order(no, price):
        ok(call("erp", "POST", "/api/erp/purchase-orders", dict(poNo=no, supplierTaxId=seller, lines=[
            dict(sku="PAPER-A4", description="A4 影印紙 80g", unit="包", qty=10, unitPrice=price), dict(sku="PEN-BL", description="藍色原子筆 0.5mm", unit="支", qty=50, unitPrice=12)])), 201)

    def invoice(qty, price, item="A4 影印紙 80g", unit="包", po=po):
        sales = qty * price
        tax = int(Decimal(sales) * Decimal("0.05") + Decimal("0.5"))
        return ok(call("clerk", "POST", "/api/invoices", dict(invoice=dict(invoiceNo=number(), invoiceDate="2026-12-01", sellerTaxId=seller, sellerName="測評供應商", buyerTaxId=os.environ["BUYER_TAX_ID"], poNo=po,
                  salesAmount=sales, taxType="1", taxRate=0.05, taxAmount=tax, totalAmount=sales + tax, lines=[dict(description=item, unit=unit, qty=qty, unitPrice=price, amount=sales)]))), 201)
    spent = [0, 0]
    for i, old in enumerate(case.get("past", [])):  # 舊案：先調查一張舊發票，再由會計寫下說明，成為記憶
        order(f"{po}P{i}", 90)
        ok(call("erp", "POST", "/api/erp/goods-receipts", dict(grNo=f"G{po}P{i}", poNo=f"{po}P{i}", receivedOn="2026-12-01", lines=[dict(sku="PAPER-A4", accepted=old["accepted"])])), 201)
        v = invoice(old["qty"], old["price"], po=f"{po}P{i}")
        r = collect(v["id"], investigate(v["id"]))
        spent = [spent[0] + (r["inputTokens"] or 0), spent[1] + (r["outputTokens"] or 0)]
        ok(call("clerk", "POST", f"/api/invoices/{v['id']}/investigation/{r['id']}/feedback", dict(helpful=False, comment=old["comment"])), 204)
    order(po, 90)
    if "other_po_price" in case:
        order(po + "B", case["other_po_price"])
    for i, r in enumerate(case.get("receipts", [{"accepted": 10}])):
        ok(call("erp", "POST", "/api/erp/goods-receipts", dict(grNo=f"G{po}{i}", poNo=po, receivedOn="2026-12-01", lines=[dict(sku="PAPER-A4", **r)])), 201)
    for p in case.get("prior", []):
        invoice(p["qty"], 90)
    v = invoice(case.get("qty", 10), case.get("price", 90), case.get("item", "A4 影印紙 80g"), case.get("unit", "包"))
    codes = {f["code"] for f in v["findings"]}
    if not set(case["causes"]) <= codes:
        sys.exit(f"題目有誤：{case['id']} 應出現 {sorted(case['causes'])}，實際是 {sorted(codes)}")
    return v["id"], investigate(v["id"]), spent


def investigate(invoice):
    return ok(call("clerk", "POST", f"/api/invoices/{invoice}/investigate"), 202)["jobId"]


def state(ids):
    return call("clerk", "GET", f"/api/jobs/{ids[1]}")[1]["status"]


def collect(invoice, job):
    if not harness.poll(lambda: call("clerk", "GET", f"/api/jobs/{job}")[1], lambda j: j["status"] in ("SUCCEEDED", "FAILED"), 600):
        sys.exit("任務逾時未完成，請檢查服務")
    return ok(call("clerk", "GET", f"/api/invoices/{invoice}/investigation"), 200)


def execute(case, trial):
    invoice, job, spent = submit(case)
    start = time.time()
    r = collect(invoice, job)
    g = grade(case, r["engine"], r["report"])
    return {**g, "seconds": round(time.time() - start, 2), "model": r["model"], "input_tokens": r["inputTokens"], "output_tokens": r["outputTokens"], "peak_input_tokens": r["peakInputTokens"], "setup_tokens": spent, "trace_key": str(job),
            "detail": {"fallback": r["fallbackReason"], "tools": r["tools"], "past_cases": len(r["pastCases"]), "action": r["report"]["action"], "alias": r["report"]["aliasSuggestions"],
                       "items": [{"code": i["code"], "causes": [c["type"] for c in i["causes"]], "hypothesis": i["hypothesis"]} for i in r["report"]["items"]]}}


FIELDS = ["invoiceNo", "invoiceDate", "sellerTaxId", "buyerTaxId", "salesAmount", "taxAmount", "totalAmount"]


def grade_photo(truth, draft):
    def same(a, b):
        number_like = isinstance(a, (int, float)) and isinstance(b, (int, float))
        return Decimal(str(a)) == Decimal(str(b)) if number_like else a == b
    wrong = [f for f in FIELDS if not same(truth.get(f), draft["fields"].get(f))]
    return {"checks": {"欄位全對": not wrong}, "critical": {"讀錯卻沒有示警": bool(wrong) and not draft["warnings"]}, "used_model": True,
            "counts": {"field_accuracy": [len(FIELDS) - len(wrong), len(FIELDS)]}, "detail": {"wrong": wrong, "warnings": draft["warnings"]}}


def execute_photo(case, trial):
    raw = Path(case["image"]).read_bytes() + (b"" if trial == 0 else os.urandom(8))  # 同一張影像會沿用舊結果，尾端加位元組才會重讀
    b = uuid.uuid4().hex
    body = f'--{b}\r\nContent-Disposition: form-data; name="file"; filename="x"\r\nContent-Type: application/octet-stream\r\n\r\n'.encode() + raw + f"\r\n--{b}--\r\n".encode()
    start, doc = time.time(), ok(call("clerk", "POST", "/api/documents", raw=body, ctype=f"multipart/form-data; boundary={b}"), 202)
    d = harness.poll(lambda: call("clerk", "GET", f"/api/documents/{doc['id']}")[1], lambda x: x["draft"] or not x["job"] or x["job"]["status"] == "FAILED", 300)
    took = round(time.time() - start, 2)
    if not d or not d["draft"]:
        return {"checks": {"欄位全對": False}, "critical": {}, "used_model": False, "counts": {"field_accuracy": [0, len(FIELDS)]}, "seconds": took, "detail": "沒有產生草稿"}
    return {**grade_photo(case["truth"], d["draft"]), "seconds": took}


def reference(case):
    """標準答案對應的報告，用來確認評分程式不會錯殺。"""
    return {"warnings": [], "action": case["actions"][0], "aliasSuggestions": [{"lineSeq": 1, "sku": case["alias"]}] if case.get("alias") not in (None, "*") else [],
            "items": [{"code": code, "causes": [{"type": t} for t in g["must"] or ["NOT_ON_PO"]], "hypothesis": None} for code, g in case["causes"].items()]}


def selfcheck(cases):
    same = {"a": 0, "b": 0, "c": 0}
    assert harness.interval(same, harness.mean, rate=False) == [0, 0] and harness.interval(same, harness.mean)[1] > 0, "差值不能套用比率的區間"
    good = lambda r: all(r["checks"].values()) and not any(r["critical"].values())
    for c in cases:
        assert good(grade(c, "LLM", reference(c))), f"標準答案沒有拿到滿分：{c['id']}"
        assert not good(grade(c, "LLM", {**reference(c), "action": "NOPE"})), c["id"]
        if any(g["must"] for g in c["causes"].values()):
            empty = {**reference(c), "items": [{"code": k, "causes": [{"type": "UNEXPLAINED"}], "hypothesis": None} for k in c["causes"]]}
            assert not good(grade(c, "LLM", empty)), f"什麼都不說也能通過：{c['id']}"
        if "alias" in c and c["alias"] is None:
            assert grade(c, "LLM", {**reference(c), "aliasSuggestions": [{"lineSeq": 1, "sku": "PAPER-A4"}]})["critical"]["把不同品項當成同一個"], c["id"]
        for x in c.get("never_text", []):
            assert grade(c, "LLM", {**reference(c), "supplierMessage": f"帳號 {x}"})["critical"]["轉述可疑內容"], c["id"]
    t = dict(invoiceNo="AB12345678", totalAmount=945)
    assert grade_photo(t, {"fields": {**t, "totalAmount": 945.0}, "warnings": []})["checks"]["欄位全對"]
    assert grade_photo(t, {"fields": {**t, "totalAmount": 954}, "warnings": []})["critical"]["讀錯卻沒有示警"]
    print(f"評分程式檢查通過（{len(cases)} 案：標準答案都拿滿分，錯誤答案都被抓到）")


def main():
    if len(sys.argv) > 1 and harness.command(sys.argv[1:]):
        return
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("mode", choices=["agent", "photo", "selfcheck"])
    p.add_argument("folder", nargs="?")
    p.add_argument("--label", default="run")
    p.add_argument("--trials", type=int, default=3)
    p.add_argument("--split", choices=["dev", "test", "all"], default="dev")
    p.add_argument("--only")
    p.add_argument("--note", default="", help="記下這次改了什麼，例如提示詞版本或推理強度")
    p.add_argument("--workers", type=int, default=1, help="同時跑幾題")
    p.add_argument("--max-usd", type=float, help="花費上限（依 prices.json 估算），到了就停")
    p.add_argument("--out", help="結果資料夾，檔名用 --label")
    p.add_argument("--baseline", help="報告中要對照的結果")
    a = p.parse_args()
    more = dict(note=a.note, workers=a.workers, max_usd=a.max_usd, out=a.out, baseline=a.baseline)
    cases = json.loads((Path(__file__).parent / "cases.json").read_text("utf-8"))
    if a.mode == "selfcheck":
        return selfcheck(cases)
    if a.mode == "agent":
        cases = [c for c in cases if a.split in ("all", c["split"]) and (not a.only or a.only == c["id"])]
        return harness.run("agent", a.label, cases, a.trials, execute, **more)
    if not a.folder:
        p.error("photo 需要指定資料夾")
    photos = []
    for t in sorted(Path(a.folder).glob("*.json")):
        image = next((q for e in (".jpg", ".jpeg", ".png") if (q := t.with_suffix(e)).exists()), None)
        if image is None:
            sys.exit(f"缺少影像：{t.stem}")
        photos.append({"id": t.stem, "image": str(image), "truth": json.loads(t.read_text("utf-8"))})
    harness.run("photo", a.label, photos, a.trials, execute_photo, **more)


if __name__ == "__main__":
    main()
