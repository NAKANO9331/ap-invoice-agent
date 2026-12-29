<picture>
  <source media="(prefers-color-scheme: dark)" srcset=".github/assets/logo-dark.svg">
  <img src=".github/assets/logo.svg" alt="" height="40">
</picture>

# 採購發票對帳 Agent

[![CI](https://img.shields.io/github/actions/workflow/status/NAKANO9331/ap-invoice-agent/ci.yml?branch=main&label=CI&logo=githubactions&logoColor=white)](https://github.com/NAKANO9331/ap-invoice-agent/actions/workflows/ci.yml)
[![Java](https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white)](https://openjdk.org/)
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-4.2-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![Python](https://img.shields.io/badge/Python-3.13-3776AB?logo=python&logoColor=white)](https://www.python.org/)
[![LangGraph](https://img.shields.io/badge/LangGraph-1.3-1C3C3C?logo=langgraph&logoColor=white)](https://www.langchain.com/langgraph)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-17-4169E1?logo=postgresql&logoColor=white)](https://www.postgresql.org/)

供應商發票進來後，自動與採購單、收貨單做三方比對；有異常時由 Agent 查證原因並建議下一步，最後由人核准。

例如採購十包、只驗收六包，發票卻請款十包，收貨備註寫「四包外箱破損，退回供應商」。系統會指出短少的是退貨，建議請對方開折讓，而不是等補貨。

**模型負責看懂品名、備註並挑出原因；事實、數字、狀態與請款由 Java 和資料庫控制。**

![三條軌道與斷點](.github/assets/review.png)

## 測評結果

| gpt-6-luna，2026-12-29 | 通過率 | 95% 區間 | 不用模型 |
|---|---|---|---|
| 沒有看過的保留題（10 題 × 5 次，首次測試） | **94%** | 86%–100% | 60% |
| 全部題目（31 題 × 5 次，最新一次） | **99%** | 97%–100% | 84% |

最新一次重大錯誤 0 次；每件約 4 秒、0.0005 美元。兩列是不同版本，不能直接相減。

請一起看這些限制：發票是合成資料，題目與答案由作者撰寫，尚未經會計人員複核。較早的測評曾兩次把 70g 影印紙對應到 80g，原因是檢查讀錯欄位而沒有生效；已修正並補上完整流程的測試。

消融評測：關掉主動查資料，通過率由 99% 降到 81%；關掉經驗記憶降到 90%；關掉自動修正沒有差別。

## 架構

```mermaid
flowchart LR
  XML[電子發票 XML] --> MATCH
  IMG[發票照片] --> OCR[模型擷取草稿] --> HUMAN[人工核對] --> MATCH
  subgraph Java[Java：Spring Boot]
    MATCH[三方比對] -->|相符| APPROVE[人工核准]
    MATCH -->|異常| SNAP[案情快照與單次憑證]
    CHECK[重新查核、產生報告] --> CLERK[會計處理] --> MATCH
    APPROVE --> PAY[請款單，不會重複]
  end
  subgraph Py[Python：LangGraph]
    RESEARCH[查資料] --> DIAG[診斷]
  end
  SNAP -- 唯讀 MCP 工具 --> RESEARCH
  DIAG <-. 查核不過，最多修兩次 .-> CHECK
```

| 目錄 | 內容 |
|---|---|
| `src/main/java/tw/apflow/match` | 三方比對，純 Java 與 BigDecimal |
| `src/main/java/tw/apflow/agent` | MCP server、原因目錄（`CauseType`）、診斷查核（`Diagnostician`）、規格比對 |
| `src/main/java/tw/apflow/job` | 任務表、租約、重試、RabbitMQ 派送 |
| `agent/apagent` | LangGraph 流程、輸出格式、模型供應商、照片擷取 |
| `eval` | 題庫、評分、標準答案驗證、中斷恢復與越權測試 |

## Agent 設計

```text
Java 任務 ─ 建立案情快照與單次憑證 ─→ LangGraph
                                    load → research ⇄ tools → diagnose → check ─→ 結束
     MCP（唯讀，只看得到這份快照）←──────┘                      ↑________│ 最多修正兩次
Java 重新查核 ─→ 通過：產生報告；不通過：改用規則報告
```

- **模型不寫事實。** 它只能從原因目錄（`CauseType`）選類別並附上證據；Java 確認該說法在資料中成立，才由程式產生句子和數字。
- **推測與事實分開。** `hypothesis` 是唯一的自由文字，不得含數字、連結與付款字眼，介面會標示「未經查證」。
- **雙重預算。** Agent 限制查詢輪數、工具次數、token 與總時間；Java 另外限制每次調查最多 30 次工具呼叫。
- **斷點接續。** 每一步寫入 checkpoint，重試時不重複付費；完成後刪除，不留發票資料。
- **經驗記憶。** 會計對調查的回饋會成為記憶；同一供應商再出現同類異常時，最多帶入三筆一年內的舊案。
  只有人寫得進去，不含供應商寫的文字，也不收含帳號的說明。記憶只影響「下一步」的建議，原因仍要有這次的資料支持。
- **可以逐項關閉。** `AGENT_ABLATION=research,repair,memory,checkpoint` 供消融評測使用；Java 的最終查核不提供關閉。
- **單次憑證。** 256-bit 隨機值，資料庫只存雜湊，調查結束立即撤銷；在 `/api` 無效，也不能指定別張發票。

模型的原因既然都由 Java 驗證，規則其實也能列出大部分原因。模型的價值在於**品名語意對應、解讀備註、挑出真正相關的原因**。
測評中不用模型的通過率是 84%，加上模型是 99%；差距主要來自換句話說的品名與會計舊案的說明。

## 執行

需要 Java 21、Maven、Docker。

```bash
cp .env.example .env          # 填入 DB_PASSWORD、RABBITMQ_PASSWORD、APP_USER_PASSWORD（至少 12 字元）、BUYER_TAX_ID
docker compose up -d
set -a; source .env; set +a   # Windows 請用 Git Bash 或 WSL
mvn spring-boot:run
```

開啟 http://localhost:8080 登入審核介面。先用 `erp` 帳號透過 API 建立供應商、採購單與收貨，才有資料可以比對。

不想啟動 RabbitMQ 時，加上 `-Dspring-boot.run.arguments=--apflow.jobs.transport=local`。

啟用模型（異常調查與照片讀取共用）：在 `.env` 填好 `AGENT_URL`、`AGENT_SECRET`、`LLM_*`，執行 `docker compose --profile agent up -d --build`，再重新載入 `.env` 並啟動 Java。
模型不支援影像時設 `AGENT_PHOTOS=false`，照片改由人工輸入。

**模型供應商**由 `.env` 的 `LLM_PROVIDER` 決定，程式不用改：

| 設定值 | 說明 |
|---|---|
| `openai` | 走 Responses API。GPT-6 系列要同時推理與呼叫工具時必須如此；不在 OpenAI 端保存對話 |
| `azure` | 同上，另填 `LLM_BASE_URL` |
| `google` | 使用官方套件與原生結構化輸出 |
| `deepseek`、`xai`、`mistral`、`groq`、`qwen`、`moonshot`、`zhipu`、`openrouter`、`ollama` | 內建網址；海外或國內站不同時，用 `LLM_BASE_URL` 覆寫 |
| `compatible` | 其他相容 OpenAI Chat Completions 的端點，必填 `LLM_BASE_URL` |

設定後先執行連線檢查，會實際呼叫兩次模型並指出問題：

```bash
cd agent && pip install -r requirements.txt && python -m apagent.llm
```

個別模型不支援某種輸出方式時，用 `LLM_STRUCTURED` 改成 `tool`、`schema` 或 `auto`。
目前以真實金鑰測過的是 `openai` 的 gpt-6-luna，其他供應商只用協定替身測過。

Agent 在容器內而 `LLM_BASE_URL` 指向本機模型時，要把 `localhost` 改成 `host.docker.internal`。

**送出真實發票前，請先確認模型供應商的資料保留政策。**

## API

使用 Basic Auth，帳號依職能分開，密碼皆為 `APP_USER_PASSWORD`。

| 帳號 | 操作 |
|---|---|
| `erp` | `POST /api/erp/suppliers`、`/purchase-orders`、`/goods-receipts` |
| `clerk` | `POST /api/documents`、`/api/invoices/xml`、`/api/invoices`、`/api/invoices/{id}/` 下的 `investigate`、`aliases`、`unit-conversions`、`credit-notes`、`rematch` |
| `approver` | `POST /api/invoices/{id}/approve`、`/{id}/reject` |
| `treasury` | `POST /api/invoices/{id}/payment-request` |

`GET /api/invoices`、`/{id}`、`/{id}/audit`、`/{id}/investigation`、`/api/documents/{id}`、`/api/jobs/{id}` 供後三者查詢。
擷取與調查回傳 202，結果用 `/api/jobs/{id}` 追蹤。
不構成稅務意見；正式使用前請由會計人員確認。
