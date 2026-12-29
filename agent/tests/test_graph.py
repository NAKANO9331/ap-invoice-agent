import asyncio
import json

import pytest
from langchain_core.messages import AIMessage
from langchain_core.tools import ToolException
from langgraph.checkpoint.memory import InMemorySaver

from apagent.graph import Limits, ablation, build, run
from apagent.schema import Diagnosis

GOOD = {"items": [{"issueId": "F1", "causes": [{"type": "UNEXPLAINED", "evidenceRefs": []}]}], "action": "MANUAL_REVIEW"}


class Tool:
    def __init__(self, fn):
        self.fn, self.calls = fn, []

    async def ainvoke(self, args):
        self.calls.append(args)
        return self.fn(args)


class Model:
    """research / diagnose 分別依序回應；用完後重複最後一個。"""

    def __init__(self, research, diagnose, tokens=10):
        self.script = {"research": list(research), "diagnose": list(diagnose)}
        self.seen, self.tokens = {"research": [], "diagnose": []}, tokens

    def _next(self, kind, prompt):
        self.seen[kind].append(prompt)
        q = self.script[kind]
        r = q.pop(0) if len(q) > 1 else q[0]
        if isinstance(r, Exception):
            raise r
        return r

    def bind_tools(self, tools):
        self.bound = [t for t in tools]
        outer = self

        class R:
            async def ainvoke(self, prompt):
                names = outer._next("research", prompt)
                n = len(outer.seen["research"])
                return AIMessage("完成", tool_calls=[{"name": x, "args": {}, "id": f"{n}-{i}"} for i, x in enumerate(names)],
                                 usage_metadata={"input_tokens": outer.tokens, "output_tokens": 0, "total_tokens": outer.tokens})
        return R()

    def with_structured_output(self, schema, **_):
        outer = self

        class D:
            async def ainvoke(self, prompt):
                d = outer._next("diagnose", prompt)
                return {"raw": AIMessage(""), "parsed": Diagnosis(**d) if d else None}
        return D()


def tools(errors=()):
    pending = list(errors)

    def check(_):
        e = pending.pop(0) if pending else []
        return json.dumps({"accepted": not e, "errors": e})
    return {"get_case": Tool(lambda _: "案情"), "get_receipts": Tool(lambda _: "收貨資料"), "get_related_invoices": Tool(lambda _: "相關發票"),
            "get_price_history": Tool(lambda _: "單價"), "check_diagnosis": Tool(check), "approve": Tool(lambda _: "不該被呼叫")}


def go(model, t, limits=Limits(), saver=None, run_id="r"):
    return asyncio.run(run(build(model, t, limits, saver or InMemorySaver()), run_id))


def test_happy_path_passes_evidence_to_diagnosis():
    m, t = Model([["get_receipts"], []], [GOOD]), tools()
    r = go(m, t)
    assert r["diagnosis"]["action"] == "MANUAL_REVIEW" and r["usage"]["llmCalls"] == 3 and not r["usage"]["repaired"]
    assert "收貨資料" in m.seen["diagnose"][0][1].content


def test_endless_tool_requests_are_bounded():
    m, t = Model([["get_receipts", "get_related_invoices"]], [GOOD]), tools()
    r = go(m, t)
    assert r["usage"]["llmCalls"] <= 4 and r["diagnosis"]
    assert len(t["get_receipts"].calls) + len(t["get_related_invoices"].calls) <= Limits().tool_calls


def test_many_tools_in_one_turn_are_bounded():
    t = tools()
    go(Model([["get_receipts"] * 50], [GOOD]), t)
    assert len(t["get_receipts"].calls) == Limits().tool_calls


def test_only_whitelisted_tools_are_offered_or_run():
    m, t = Model([["approve"], []], [GOOD]), tools()
    go(m, t)
    assert t["approve"].calls == [] and len(m.bound) == 3


def test_one_repair_with_the_errors_shown():
    m = Model([[]], [GOOD])
    r = go(m, tools([["漏了異常 F2"]]))
    assert r["usage"]["repaired"] and "漏了異常 F2" in m.seen["diagnose"][1][-1].content


def test_gives_up_after_two_repairs():
    m = Model([[]], [GOOD])
    r = go(m, tools([["錯一"], ["錯二"], ["錯三"]]))
    assert r["diagnosis"] is None and r["stopReason"] == "錯三" and len(m.seen["diagnose"]) == 3


def test_malformed_output_is_repaired():
    assert go(Model([[]], [None, GOOD]), tools())["diagnosis"]


@pytest.mark.parametrize("mode", ["raise", "text"])
def test_argument_validation_error_is_repaired_not_fatal(mode):
    t, n = tools(), []

    def check(_):
        n.append(1)
        if len(n) > 1:
            return json.dumps({"accepted": True, "errors": []})
        if mode == "raise":
            raise ToolException("input validation failed: type")
        return "input validation failed: type"
    t["check_diagnosis"] = Tool(check)
    m = Model([[]], [GOOD])
    assert go(m, t)["usage"]["repaired"] and "validation failed" in m.seen["diagnose"][1][-1].content


def test_token_budget_stops_before_diagnosis():
    m = Model([["get_receipts"]], [GOOD], tokens=70_000)
    r = go(m, tools())
    assert r["diagnosis"] is None and "上限" in r["stopReason"] and m.seen["diagnose"] == [] and len(m.seen["research"]) == 1


def test_retry_resumes_without_repeating_finished_steps():
    saver = InMemorySaver()
    m, t = Model([["get_receipts"], []], [RuntimeError("模型斷線"), GOOD]), tools()
    with pytest.raises(RuntimeError):
        go(m, t, saver=saver)
    r = go(m, t, saver=saver)
    assert r["diagnosis"] and len(m.seen["research"]) == 2 and len(t["get_case"].calls) == 1 and len(t["get_receipts"].calls) == 1


@pytest.mark.parametrize("off,research,diagnose", [("research", 0, 3), ("repair", 2, 1), ("", 2, 3)])
def test_ablation_switches_off_exactly_one_feature(off, research, diagnose):
    m = Model([["get_receipts"], []], [GOOD])
    go(m, tools([["錯一"], ["錯二"]]), Limits(off=ablation(off)))
    assert (len(m.seen["research"]), len(m.seen["diagnose"])) == (research, diagnose)


def test_memory_ablation_removes_past_cases():
    case = json.dumps({"issues": [], "pastCases": [{"note": "這家都開折讓"}]}, ensure_ascii=False)
    for off, seen in (("", True), ("memory", False)):
        m, t = Model([[]], [GOOD]), tools()
        t["get_case"] = Tool(lambda _: case)
        go(m, t, Limits(off=ablation(off)))
        assert ("這家都開折讓" in m.seen["diagnose"][0][1].content) is seen


def test_unknown_ablation_is_refused():
    with pytest.raises(ValueError):
        ablation("reserch")


def test_peak_context_is_the_largest_single_call():
    u = go(Model([["get_receipts"], []], [GOOD], tokens=70), tools())["usage"]
    assert u["peakInputTokens"] == 70 and u["inputTokens"] == 140
