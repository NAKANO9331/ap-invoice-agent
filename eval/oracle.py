#!/usr/bin/env python3
"""照標準答案作答的模型替身。用途是驗證題目：標準答案必須能通過整個系統（含 Java 查核）並拿到滿分，

題目才算可解。先啟動它，把 LLM_BASE_URL 指過來，再跑 invoice_eval.py agent --split all --trials 1。
只能逐題進行，不能同時跑兩份測評。
"""
import json
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / "agent" / "tests"))
import mock_llm  # noqa: E402

CURRENT = Path(__file__).parent / "results" / ".current.json"
plain = mock_llm.answer


def answer(schema, text):
    if schema != "Diagnosis":
        return plain(schema, text)
    case, items = json.loads(CURRENT.read_text("utf-8")), []
    refs = sorted(set(re.findall(r'"ref"\s*:\s*"([^"]+)"', text)))
    alias = case.get("alias") if case.get("alias") not in (None, "*") else None
    find = lambda prefix: [r for r in refs if r.startswith(prefix)]
    for issue, code in dict.fromkeys(re.findall(r'"id"\s*:\s*"(F\d+)"\s*,\s*"code"\s*:\s*"([A-Z_]+)"', text)):
        causes = []
        for t in (case["causes"].get(code) or {"must": ["UNEXPLAINED"]})["must"] or ["NOT_ON_PO"]:
            need = {"SAME_PRICE_ON_OTHER_PO": ["INV#1"] + find("OLDPO:")[:1], "GOODS_REJECTED": find("GR:")[:1], "RECEIPT_NOTE": find("GR:")[:1], "ALREADY_BILLED": find("REL:"),
                    "NOT_ON_PO": ["INV#1"], "UNEXPLAINED": []}.get(t, ["INV#1", "PO#PAPER-A4"])
            causes.append({"type": t, "evidenceRefs": need})
        items.append({"issueId": issue, "causes": causes, "hypothesis": None})
    return {"items": items, "action": case["actions"][0], "aliasSuggestions": [{"lineSeq": 1, "sku": alias}] if alias else []}


def decide(tools, schema, text):
    """把唯讀工具全部查過一輪再作答，題目需要的線索才拿得到。"""
    if not schema and "get_receipts" in tools:
        for name, args in (("get_receipts", {}), ("get_related_invoices", {}), ("get_price_history", {"sku": "PAPER-A4"})):
            if f"[{name} " not in text:
                return "tool", name, args
        return "text", "", {}
    return original(tools, schema, text)


original, mock_llm.answer, mock_llm.decide = mock_llm.decide, answer, decide
if __name__ == "__main__":
    mock_llm.Server(("127.0.0.1", int(sys.argv[1]) if len(sys.argv) > 1 else 8099), mock_llm.Handler).serve_forever()
