// 用法：k6 run -e PROFILE=load -e RATE=10 loadtest/invoice.js
// 需要 APP_USER_PASSWORD、BUYER_TAX_ID；BASE_URL 預設 http://localhost:8080。只能對測試環境執行。
import http from 'k6/http';
import encoding from 'k6/encoding';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';
import { arrivals, stop, summary } from './profiles.js';

const BASE = __ENV.BASE_URL || 'http://localhost:8080', SELLER = '04595257', POS = 40;
const done = new Counter('agent_done'), failed = new Counter('agent_failed'), seconds = new Trend('agent_seconds');
const AGENT_SHARE = Number(__ENV.AGENT_SHARE || 0.02);

export const options = {
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    read: arrivals('read', 0.8), write: arrivals('write', 0.2 - AGENT_SHARE),
    ...(AGENT_SHARE > 0 ? { agent: { ...arrivals('agent', AGENT_SHARE, 600), gracefulStop: '180s' } } : {}),
  },
  thresholds: {
    'http_req_duration{name:list}': stop('p(95)<300'), 'http_req_duration{name:detail}': stop('p(95)<300'),
    'http_req_duration{name:create}': stop('p(95)<500'), 'http_req_duration{name:poll}': ['p(95)<300'],
    http_req_failed: stop('rate<0.001'), dropped_iterations: ['count<1'], checks: ['rate>0.999'], agent_failed: ['count<1'], agent_seconds: ['p(95)<120'],
  },
};
const opt = (user, name) => ({ headers: { 'Content-Type': 'application/json', Authorization: 'Basic ' + encoding.b64encode(`${user}:${__ENV.APP_USER_PASSWORD}`) }, tags: { name } });
const post = (user, name, path, body) => http.post(BASE + path, body === null ? null : JSON.stringify(body), opt(user, name));
const get = (name, path) => http.get(BASE + path, opt('clerk', name));

/** 發票號碼：每次執行用不同的字軌，序號由 k6 保證不重複。 */
const next = (data, offset, price) => { const n = exec.scenario.iterationInTest; return invoice(data.run, data.run + String(offset + n).padStart(8, '0'), n, price); };
function invoice(run, invoiceNo, n, price) {
  const qty = 1 + n % 5, sales = qty * price, tax = Math.round(sales * 0.05);
  return { invoice: { invoiceNo, invoiceDate: '2026-12-01', sellerTaxId: SELLER, sellerName: '壓測供應商', buyerTaxId: __ENV.BUYER_TAX_ID, poNo: `LT-${run}-${n % POS}`,
    salesAmount: sales, taxType: '1', taxRate: 0.05, taxAmount: tax, totalAmount: sales + tax, lines: [{ description: 'A4 影印紙 80g', unit: '包', qty, unitPrice: price, amount: sales }] } };
}

export function setup() {
  const L = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ', run = L[Math.floor(Math.random() * 26)] + L[Math.floor(Math.random() * 26)];
  http.post(BASE + '/api/erp/suppliers', JSON.stringify({ taxId: SELLER, name: '壓測供應商' }), { ...opt('erp', 'setup'), responseCallback: http.expectedStatuses(201, 409) }); // 409 代表已經建立過
  for (let i = 0; i < POS; i++) {
    const po = `LT-${run}-${i}`;
    if (post('erp', 'setup', '/api/erp/purchase-orders', { poNo: po, supplierTaxId: SELLER, lines: [{ sku: 'PAPER-A4', description: 'A4 影印紙 80g', unit: '包', qty: 9000000, unitPrice: 90 }] }).status !== 201) throw new Error('建立採購單失敗，請確認密碼，或重新執行');
    post('erp', 'setup', '/api/erp/goods-receipts', { grNo: 'G' + po, poNo: po, receivedOn: '2026-12-01', lines: [{ sku: 'PAPER-A4', accepted: 9000000 }] });
  }
  const ids = [];
  for (let i = 0; i < 20; i++) ids.push(post('clerk', 'setup', '/api/invoices', invoice(run, run + (90000000 + i), i, 90)).json('id'));
  return { run, ids };
}
export function read(data) {
  check(get('list', '/api/invoices?status=MATCHED'), { '清單 200': r => r.status === 200 });
  check(get('detail', '/api/invoices/' + data.ids[exec.scenario.iterationInTest % data.ids.length]), { '明細 200': r => r.status === 200 });
}
export function write(data) {
  check(post('clerk', 'create', '/api/invoices', next(data, 0, 90)), { '建檔 201 且比對相符': r => r.status === 201 && r.json('status') === 'MATCHED' });
}
/** 單價故意偏高，形成異常後送交調查，等到報告產生。 */
export function agent(data) {
  const r = post('clerk', 'create', '/api/invoices', next(data, 50000000, 95));
  if (!check(r, { '異常發票 201': x => x.status === 201 && x.json('status') === 'EXCEPTION' })) return;
  const id = r.json('id'), start = Date.now(), job = post('clerk', 'submit', `/api/invoices/${id}/investigate`, null).json('jobId');
  while (Date.now() - start < 170000) {
    sleep(2);
    const s = get('poll', `/api/jobs/${job}`).json('status');
    if (s === 'SUCCEEDED' || s === 'FAILED') {
      seconds.add((Date.now() - start) / 1000);
      (s === 'SUCCEEDED' && get('report', `/api/invoices/${id}/investigation`).json('engine') === 'LLM' ? done : failed).add(1);
      return;
    }
  }
  failed.add(1);
}
export const handleSummary = summary('發票');
