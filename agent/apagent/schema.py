"""模型輸出格式，對應 Java 的 Diagnosis。這裡只保證形狀正確，內容是否成立由 Java 查核。"""
from typing import Literal

from pydantic import BaseModel, Field


class Cause(BaseModel):
    type: str = Field(description="get_case 的 possibleCauses 中列出的類別")
    evidenceRefs: list[str] = Field(description="支持這個原因的 ref，只能用工具回傳的值")


class Item(BaseModel):
    issueId: str = Field(description="異常編號，例如 F1")
    causes: list[Cause] = Field(description="至少一個；看不出原因時用 UNEXPLAINED")
    hypothesis: str | None = Field(default=None, description="選填的推測，會標示為未查證。限 100 字，不可含任何數字、網址、付款或核准相關文字")


class Alias(BaseModel):
    lineSeq: int
    sku: str


class Diagnosis(BaseModel):
    """對全部異常的診斷。"""

    items: list[Item] = Field(description="每個異常剛好一筆，不可遺漏")
    action: Literal["ASK_SUPPLIER", "REQUEST_CREDIT_NOTE", "WAIT_FOR_RECEIPT", "CONFIRM_ITEM_MAPPING", "CONFIRM_UNIT",
                    "CHECK_DUPLICATE", "REJECT", "MANUAL_REVIEW"] = Field(description="整張發票的下一步")
    aliasSuggestions: list[Alias] = Field(default_factory=list, description="只有很有把握是同一品項時才提出")
