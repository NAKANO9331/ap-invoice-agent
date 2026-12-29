// 發票內容來自外部，一律以 textContent 寫入，不使用 innerHTML。
const root = document.getElementById('app'), notice = document.getElementById('notice');
let auth = null, me = null, filter = 'EXCEPTION', selected = null, viewSeq = 0; // 帳密只留在記憶體，重新整理就要再登入

function h(tag, props = {}, ...kids) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (v === null || v === undefined || v === false) continue;
    if (k.startsWith('on')) e.addEventListener(k.slice(2), v);
    else if (k === 'value') e.value = v;
    else e.setAttribute(k, v === true ? '' : v);
  }
  e.append(...present(kids));
  return e;
}
const present = kids => kids.flat(9).filter(x => x !== null && x !== undefined && x !== false);
function svg(tag, attrs, ...kids) {
  const e = document.createElementNS('http://www.w3.org/2000/svg', tag);
  for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v);
  e.append(...present(kids));
  return e;
}
const mark = () => h('img', { class: 'mark', src: 'icon.svg', alt: '', width: 40, height: 40 });
const logo = () => h('div', { class: 'brand' }, mark(), h('span', { class: 'word', translate: 'no' }, 'trimatch'));
/** 畫軌道。每條是 [來源, 接通與否]；接通的匯入中央，斷開的變成虛線。座標以 1000 寬計，實際寬度隨版面伸縮。 */
function rails(list, through) {
  const hgt = list.length * 100, mid = hgt / 2;
  return svg('svg', { viewBox: `0 0 1000 ${hgt}`, preserveAspectRatio: 'none', 'aria-hidden': 'true' },
    list.map(([cls, ok], i) => {
      const y = 50 + i * 100, bend = y === mid ? `H620` : `H520Q575 ${y} 575 ${(y + mid) / 2}T630 ${mid}`;
      return ok ? svg('path', { class: cls, d: `M10 ${y}${bend}` }) : [svg('path', { class: `${cls} gap`, d: `M400 ${y}H${y === mid ? 600 : 530}` }), svg('path', { class: cls, d: `M10 ${y}H370` })];
    }), svg('path', { class: through ? 'po' : 'none gap', d: `M${through ? 630 : 650} ${mid}H990` }));
}
const show = (el, ...kids) => el.replaceChildren(...present(kids));
const fmt = n => n === null || n === undefined ? '—' : Number(n).toLocaleString('zh-TW', { maximumFractionDigits: 7 });
const can = r => me.roles.includes(r);
const STATUS = { MATCHED: '相符，待核准', EXCEPTION: '有異常', APPROVED: '已核准', REJECTED: '已退件', PAYMENT_REQUESTED: '已請款' };
const ACTION = { ASK_SUPPLIER: '詢問供應商', REQUEST_CREDIT_NOTE: '請供應商開立折讓', CONFIRM_UNIT: '確認單位換算', WAIT_FOR_RECEIPT: '等待收貨', CONFIRM_ITEM_MAPPING: '確認品名對應', CHECK_DUPLICATE: '檢查是否重複請款', REJECT: '退件', MANUAL_REVIEW: '人工檢視' };
const EVENT = { INGESTED: '建檔', REMATCHED: '重新比對', ALIAS_CONFIRMED: '確認品名對應', UNIT_CONFIRMED: '確認單位換算', CREDIT_NOTE_ADDED: '登記折讓', APPROVED: '核准', REJECTED: '退件', PAYMENT_REQUESTED: '建立請款' };

let timer;
function say(text, bad = false) {
  clearTimeout(timer);
  notice.replaceChildren(h('p', { class: bad ? 'bad' : null }, text));
  timer = setTimeout(() => notice.replaceChildren(), bad ? 9000 : 4000);
}
async function api(method, path, body) {
  const form = body instanceof FormData;
  const res = await fetch('/api' + path, { method, body: form || !body ? body : JSON.stringify(body),
    headers: { Authorization: auth, ...(body && !form ? { 'Content-Type': 'application/json' } : {}) } });
  if (res.status === 401 && me) { signOut(); throw new Error('登入已失效，請重新登入'); }
  const data = res.status === 204 ? null : (res.headers.get('content-type') || '').includes('json') ? await res.json() : await res.blob();
  if (!res.ok) throw Object.assign(new Error(data?.detail || `操作失敗（${res.status}）`), { status: res.status, data });
  return data;
}
/** 執行期間停用按鈕，避免連點。 */
const act = fn => async ev => {
  ev.preventDefault();
  const b = ev.submitter || ev.currentTarget;
  b.disabled = true;
  try { await fn(ev); } catch (e) { say(e.message, true); } finally { b.disabled = false; }
};
async function waitJob(id) {
  for (;;) {
    const j = await api('GET', `/jobs/${id}`);
    if (j.status === 'SUCCEEDED') return j;
    if (j.status === 'FAILED') throw new Error(j.error || '處理失敗');
    await new Promise(r => setTimeout(r, 700));
  }
}

function signOut() { auth = me = selected = null; viewSeq++; login(); }
function login() {
  document.title = '登入｜發票對帳';
  const user = h('input', { name: 'user', autocomplete: 'username', required: true }), pass = h('input', { type: 'password', autocomplete: 'current-password', required: true });
  root.replaceChildren(h('main', { class: 'login' }, h('div', { class: 'tracks' }, svg('svg', { viewBox: '0 0 1000 300', preserveAspectRatio: 'none', 'aria-hidden': 'true' },
    svg('path', { class: 'gr gap', d: 'M340 150H600' }), svg('path', { class: 'gr', d: 'M-50 150H280' }), svg('path', { class: 'po', d: 'M-50 40H560Q660 40 660 95T760 150' }), svg('path', { class: 'inv', d: 'M-50 260H560Q660 260 660 205T760 150H1010' }))),
    h('div', {}, logo(), h('h1', {}, '發票對帳'),
    h('form', { onsubmit: act(async () => {
      auth = 'Basic ' + btoa(String.fromCharCode(...new TextEncoder().encode(user.value + ':' + pass.value)));
      try { me = await api('GET', '/me'); } catch (e) { throw new Error(e.status === 401 ? '帳號或密碼錯誤' : e.message); }
      if (!['CLERK', 'APPROVER', 'TREASURY'].some(can)) { me = null; throw new Error('這個帳號只供系統串接使用'); }
      filter = can('CLERK') ? 'EXCEPTION' : can('APPROVER') ? 'MATCHED' : 'APPROVED';
      shell();
    }) }, h('label', {}, '帳號', user), h('label', {}, '密碼', pass), h('button', { class: 'main' }, '登入')))));
  user.focus();
}

let queue, sheet, nav;
const TABS = [['EXCEPTION', '有異常'], ['MATCHED', '待核准'], ['APPROVED', '待請款'], ['', '全部']];
function shell() {
  document.title = '發票對帳';
  nav = h('nav', { 'aria-label': '發票分類' });
  queue = h('section', { class: 'queue', 'aria-label': '發票清單' });
  sheet = h('main', { class: 'sheet' });
  root.replaceChildren(...present([h('header', { class: 'bar' }, logo(), nav, can('CLERK') && h('button', { onclick: upload }, '新增發票'), h('button', { class: 'link', onclick: signOut }, `登出 ${me.name}`)),
    h('div', { class: 'shell' }, queue, sheet)]));
  blank();
  loadQueue().catch(e => say(e.message, true));
}
const body = (...kids) => { show(sheet, h('div', { class: 'body' }, ...kids)); scrollTo(0, 0); };
const blank = () => body(h('div', { class: 'start' }, h('h1', {}, '選一張發票'), h('p', { class: 'soft' }, '採購、驗收、發票三條線都接得上，才能請款。')));
async function loadQueue() {
  const seq = filter, lists = await Promise.all(TABS.map(([k]) => api('GET', '/invoices' + (k ? `?status=${k}` : ''))));
  if (seq !== filter) return;
  const rows = lists[TABS.findIndex(([k]) => k === filter)];
  show(nav, TABS.map(([k, t], i) => h('button', { 'aria-current': filter === k ? 'page' : null, onclick: () => { filter = k; loadQueue().catch(e => say(e.message, true)); } },
    t, k && h('span', { class: 'num small' }, lists[i].length > 99 ? '99+' : lists[i].length))));
  show(queue, rows.length ? h('ul', {}, rows.map(r => h('li', {}, h('button', { 'aria-current': String(r.id === selected), onclick: () => open(r.id) },
    h('b', {}, r.seller_name), h('span', { class: 'num' }, fmt(r.total_amount)), h('span', { class: 'small soft num' }, r.invoice_no, !filter && `，${STATUS[r.status]}`)))))
    : h('p', { class: 'soft empty' }, filter === 'EXCEPTION' ? '沒有待處理的異常。新發票比對不符時會出現在這裡。' : '這個分類目前沒有發票。'));
}
async function open(id) {
  const seq = ++viewSeq, keep = id === selected ? scrollY : 0; selected = id;
  try {
    const [v, inv, trail] = await Promise.all([api('GET', `/invoices/${id}`), api('GET', `/invoices/${id}/investigation`), api('GET', `/invoices/${id}/audit`)]);
    if (seq !== viewSeq) return; // 使用者已切到另一張
    detail(v, inv, trail);
    scrollTo(0, keep);
    await loadQueue();
  } catch (e) { say(e.message, true); }
}

function detail(v, inv, trail) {
  const d = v.invoice, editable = v.status === 'MATCHED' || v.status === 'EXCEPTION';
  const by = {}; v.findings.forEach(f => (by[f.lineSeq ?? 0] ??= []).push(f));
  const post = (path, body, ok) => act(async ev => { await api('POST', `/invoices/${v.id}/${path}`, typeof body === 'function' ? body(ev) : body); say(ok); await open(v.id); });
  const credited = Number(d.totalAmount) !== Number(v.payable);
  body(h('div', { class: 'head' }, h('div', {}, h('h1', {}, d.sellerName),
      h('p', { class: 'soft' }, `發票 ${d.invoiceNo}，${d.invoiceDate} 開立，`, d.poNo ? `採購單 ${d.poNo}` : '沒有採購單號')),
      h('div', { class: 'pay' }, h('span', { class: 'small soft' }, '應付（元）'), h('b', {}, fmt(v.payable)),
        h('span', { class: 'small soft' }, credited ? `發票 ${fmt(d.totalAmount)}，已扣折讓` : `含稅額 ${fmt(d.taxAmount)}`)), steps(v.status)),
    verdict(v),
    by[0] && h('section', { class: 'block' }, h('h2', {}, '整張發票的問題'), issues(by[0])),
    compare(v, by, editable, post),
    v.documentId && photo(v.documentId),
    investigation(v, inv, editable, post),
    (v.creditNotes.length > 0 || (editable && can('CLERK'))) && credits(v, editable, post),
    actions(v, editable, post),
    h('details', {}, h('summary', {}, '處理紀錄'), h('ul', {}, trail.map(t => h('li', { class: 'small' }, `${new Date(t.at).toLocaleString('zh-TW')}　${t.actor}　${EVENT[t.action] || t.action}`, reason(t.detail))))));
}
/** 流程本來就有先後：比對 → 核准 → 請款。 */
function steps(status) {
  const at = { EXCEPTION: 0, MATCHED: 1, APPROVED: 2, PAYMENT_REQUESTED: 3, REJECTED: -1 }[status];
  if (at < 0) return h('ol', { class: 'steps', 'aria-label': '處理進度' }, h('li', { class: 'stop' }, h('span', {}, '已退件')));
  const names = [status === 'EXCEPTION' ? '比對有異常' : '比對完成', at > 1 ? '已核准' : '核准', at > 2 ? '已請款' : '請款'];
  return h('ol', { class: 'steps', 'aria-label': '處理進度' }, names.map((t, i) => h('li', { class: i < at ? 'done' : status === 'EXCEPTION' && !i ? 'warn' : null, 'aria-current': i === at ? 'step' : null }, h('span', {}, t))));
}
function verdict(v) {
  const need = v.findings.filter(f => f.severity !== 'INFO'), block = need.some(f => f.severity === 'BLOCK');
  if (v.status === 'EXCEPTION') return h('div', { class: 'note warn' }, h('h2', {}, `${need.length} 個地方接不上`), h('p', { class: 'soft' }, block ? '其中有不能放行的錯誤，只能退件或請供應商重開。' : '處理後會自動重新比對；核准者也可以附理由放行。'));
  if (v.status === 'MATCHED') return h('div', { class: 'note ok' }, h('h2', {}, v.creditNotes.length ? '扣除折讓後相符，可以核准' : '三方相符，可以核准'));
  return null;
}
function reason(detail) { try { const r = JSON.parse(detail).reason; return r ? `：${r}` : ''; } catch { return ''; } }
const issues = list => h('ul', { class: 'issues' }, list.map(f => h('li', { class: f.severity }, f.message,
  f.expected !== null && f.actual !== null && h('span', { class: 'soft num' }, `（應為 ${fmt(f.expected)}，發票為 ${fmt(f.actual)}）`), f.severity === 'BLOCK' && h('strong', {}, '，不能放行'), f.severity === 'INFO' && h('span', { class: 'soft' }, '，僅供參考'))));

/** 一個品項一組軌道。不符的先列並展開；相符的收成一條線，品項再多也只看得到問題。 */
function compare(v, by, editable, post) {
  const po = new Map((v.po?.lines || []).map(l => [l.id, l]));
  const pill = (bad, n, unit, name, more) => h('div', { class: 'stop-pill num' + (bad ? ' bad' : '') }, h('b', {}, fmt(n)), unit, h('span', { class: 'soft' }, name), more);
  const trip = (l, i) => {
    const seq = i + 1, f = by[seq] || [], real = f.filter(x => x.severity !== 'INFO'), has = (...c) => f.some(x => c.includes(x.code)), p = po.get(v.lineMatches[i].po_line_id);
    const title = h('h3', {}, l.description, p && h('span', { class: 'small soft' }, p.sku));
    if (p && !real.length) return h('section', { class: 'trip' }, title, h('div', { class: 'through' }, pill(false, l.qty, l.unit, `單價 ${fmt(l.unitPrice)}`), h('div', { class: 'stop-pill num' }, h('b', {}, fmt(l.amount)), h('span', { class: 'soft' }, '接通'))), f.length > 0 && issues(f));
    const short = has('QTY_OVER_RECEIVED'), price = has('PRICE_OVER_PO'), qty = has('QTY_OVER_RECEIVED', 'QTY_OVER_ORDERED', 'UNIT_MISMATCH', 'NON_POSITIVE_LINE');
    const gap = f.find(x => x.code === 'QTY_OVER_RECEIVED'), fix = [];
    if (editable && can('CLERK') && v.po && has('ITEM_UNMAPPED')) {
      const s = h('select', { 'aria-label': `第 ${seq} 行對應的採購品項` }, h('option', { value: '' }, '請選擇'), v.po.lines.map(x => h('option', { value: x.sku }, `${x.description}（${x.sku}）`)));
      fix.push(h('div', { class: 'fix' }, '接到採購單上的', s, h('button', { onclick: post('aliases', () => { if (!s.value) throw new Error('請先選擇採購品項'); return { lineSeq: seq, sku: s.value }; }, '已記住這個品名對應') }, '確認對應')));
    }
    if (editable && can('CLERK') && p && has('UNIT_MISMATCH') && l.unit) {
      const n = h('input', { type: 'number', min: '0', step: 'any', 'aria-label': '換算數量' });
      fix.push(h('div', { class: 'fix' }, `1 ${l.unit} =`, n, p.unit, h('button', { onclick: post('unit-conversions', () => ({ lineSeq: seq, factor: Number(n.value) }), '已記住這個單位換算') }, '確認換算')));
    }
    const mine = pill(qty || price || real.length > 0, l.qty, l.unit, '這張發票', price ? h('strong', {}, `單價 ${fmt(l.unitPrice)}`) : `單價 ${fmt(l.unitPrice)}`), end = h('div', { class: 'stop-pill end wait' }, `${fmt(l.amount)} 元，還沒接通`);
    return h('section', { class: 'trip' }, title, p
      ? h('div', { class: 'tracks' }, rails([['po', true], ['gr', !short], ['inv', !(price || real.some(x => x.code !== 'QTY_OVER_RECEIVED'))]], false), pill(false, p.ordered, p.unit, '採購', `單價 ${fmt(p.unitPrice)}`),
        pill(short, p.received, p.unit, '已驗收', [gap && gap.expected !== null && h('strong', {}, `還差 ${fmt(gap.actual - gap.expected)}`), Number(p.invoiced) > 0 && `其他發票已請 ${fmt(p.invoiced)}`]), mine, end)
      : h('div', { class: 'tracks' }, rails([['inv', false]], false), mine, end), issues(f), fix);
  };
  const order = v.invoice.lines.map((l, i) => [l, i]), bad = ([, i]) => !v.lineMatches[i].po_line_id || (by[i + 1] || []).some(f => f.severity !== 'INFO');
  return h('section', { class: 'block', 'aria-label': '三方對照' }, [...order.filter(bad), ...order.filter(x => !bad(x))].map(([l, i]) => trip(l, i)));
}
function photo(id) {
  const box = h('details', {}, h('summary', {}, '查看發票影像'));
  box.addEventListener('toggle', async () => {
    if (!box.open || box.querySelector('img')) return;
    try { box.append(await image(id)); } catch (e) { say(e.message, true); }
  });
  return box;
}
async function image(id) {
  const url = URL.createObjectURL(await api('GET', `/documents/${id}/content`));
  return h('img', { class: 'photo', src: url, alt: '發票影像', onload: () => URL.revokeObjectURL(url) });
}

/** 說明會成為記憶，供同一供應商下次的調查參考。 */
function feedback(v, inv) {
  const note = h('input', { maxlength: 200, value: inv.comment || '', placeholder: '例如：這家短收一律開折讓，不補送', 'aria-label': '給下次調查的說明' });
  const send = helpful => act(async () => { await api('POST', `/invoices/${v.id}/investigation/${inv.id}/feedback`, { helpful, comment: note.value.trim() || null }); say(helpful || note.value.trim() ? '已記錄，下次調查同一供應商時會參考' : '已記錄。寫下說明才會成為下次的參考'); await open(v.id); });
  return h('div', { class: 'small feedback' }, h('label', {}, '給下次調查的說明（選填，請勿填寫帳號）', note), h('div', { class: 'row' }, '這份調查有幫助嗎？',
    [[true, '有'], [false, '沒有']].map(([k, t]) => h('button', { 'aria-pressed': String(inv.helpful === k), onclick: send(k) }, t))));
}

function investigation(v, inv, editable, post) {
  const need = v.findings.some(f => f.severity !== 'INFO');
  if (!inv && !(need && editable && can('CLERK'))) return null;
  const r = inv?.report, llm = inv?.engine === 'LLM';
  const quote = q => h('div', { class: 'small' }, '備註原文「', q, '」');
  return h('section', { class: 'block' }, h('h2', {}, '異常調查'),
    r && h('div', { class: 'report' }, inv.stale && h('p', { class: 'note' }, '發票在調查後有變動，這份報告可能過時。'),
      r.warnings.map(w => h('p', { class: 'note warn' }, w)),
      !llm && h('p', { class: 'small soft' }, `由規則產生。${inv.fallbackReason ? inv.fallbackReason + '。' : ''}`),
      h('ul', {}, r.items.map(i => h('li', {}, h('p', { class: 'fact' }, h('strong', {}, i.fact)),
        i.causes.map(c => h('div', {}, c.text, c.quote && quote(c.quote), c.evidenceRefs.length > 0 && h('div', { class: 'small soft' }, '依據 ' + c.evidenceRefs.join('、')))),
        i.hypothesis && h('div', { class: 'guess' }, h('span', { class: 'soft' }, 'AI 推測，未經查證：'), i.hypothesis)))),
      r.aliasSuggestions.map(a => h('div', { class: 'fix' }, `第 ${a.lineSeq} 行建議對應「${a.description}」（${a.sku}）`,
        editable && can('CLERK') && !inv.stale && v.findings.some(f => f.lineSeq === a.lineSeq && f.code === 'ITEM_UNMAPPED') && h('button', { onclick: post('aliases', { lineSeq: a.lineSeq, sku: a.sku }, '已記住這個品名對應') }, '採用建議'))),
      h('p', {}, '下一步：', h('strong', {}, ACTION[r.action])),
      r.supplierMessage && [h('p', { class: 'small soft' }, '給供應商的訊息草稿，尚未寄出'), h('blockquote', {}, r.supplierMessage)],
      inv.pastCases.length > 0 && h('details', { class: 'small' }, h('summary', {}, `參考了 ${inv.pastCases.length} 筆會計回饋過的舊案`), h('ul', {}, inv.pastCases.map(p => h('li', {}, `${p.date}　${p.note || '會計認可當時的判斷'}`)))),
      can('CLERK') && feedback(v, inv),
      llm && h('details', { class: 'small' }, h('summary', {}, '調查過程'), h('p', {}, `模型 ${inv.model}，呼叫 ${inv.llmCalls} 次，${fmt(inv.tokens)} tokens（單次最多 ${fmt(inv.peakInputTokens ?? 0)}），${(inv.durationMs / 1000).toFixed(1)} 秒${inv.repaired ? '，查核後修正過一次' : ''}`), h('p', {}, '查詢：' + inv.tools))),
    editable && need && can('CLERK') && h('div', {}, h('button', { class: 'ai', onclick: act(async ev => {
      const b = ev.currentTarget; b.textContent = '調查中…';
      const seq = viewSeq;
      try { await waitJob((await api('POST', `/invoices/${v.id}/investigate`)).jobId); } finally { b.textContent = '重新調查'; }
      if (seq === viewSeq) await open(v.id);
    }) }, r ? '重新調查' : '讓 AI 查原因')));
}

function credits(v, editable, post) {
  const list = v.creditNotes.map(c => h('li', {}, `${c.allowance_no}，${c.issued_on}，未稅 ${fmt(c.amount)}、稅額 ${fmt(c.tax_amount)}`));
  let form = null;
  if (editable && can('CLERK')) {
    const no = h('input', { required: true, maxlength: 16 }), day = h('input', { type: 'date', required: true }), line = h('select', {}, v.invoice.lines.map((l, i) => h('option', { value: i + 1 }, `第 ${i + 1} 行　${l.description}`)));
    const qty = h('input', { type: 'number', min: 0, step: 'any', value: '0', required: true }), amt = h('input', { type: 'number', min: 1, step: 1, required: true }), tax = h('input', { type: 'number', min: 0, step: 1, required: true });
    amt.addEventListener('input', () => { tax.value = Math.round(Number(amt.value) * Number(v.invoice.taxRate)); });
    form = h('details', {}, h('summary', {}, '登記折讓單'), h('form', { class: 'block', onsubmit: post('credit-notes', () => ({ allowanceNo: no.value, issuedOn: day.value, taxAmount: Number(tax.value), lines: [{ lineSeq: Number(line.value), qty: Number(qty.value), amount: Number(amt.value) }] }), '已登記折讓') },
      h('div', { class: 'fields' }, h('label', {}, '折讓單號碼', no), h('label', {}, '開立日期', day), h('label', {}, '折讓品項', line), h('label', {}, '退回數量（只調價填 0）', qty), h('label', {}, '折讓金額（未稅）', amt), h('label', {}, '折讓稅額', tax)),
      h('div', {}, h('button', {}, '登記折讓'))));
  }
  return h('section', { class: 'block' }, h('h2', {}, '折讓'), list.length > 0 && h('ul', {}, list), form);
}

function actions(v, editable, post) {
  if (editable && can('APPROVER')) {
    const blocked = v.findings.some(f => f.severity === 'BLOCK'), bad = v.status === 'EXCEPTION', why = h('input', { maxlength: 500 });
    return h('section', { class: 'act', 'aria-label': '核准決定' }, h('label', {}, bad ? '理由（放行異常或退件時必填）' : '理由（退件時必填）', why),
      h('div', { class: 'row' }, h('button', { class: 'main', disabled: blocked, onclick: act(async () => {
        try { await api('POST', `/invoices/${v.id}/approve`, { version: v.version, reason: why.value }); say('已核准'); }
        catch (e) { if (e.status === 409) await open(v.id); throw e; }
        await open(v.id);
      }) }, bad ? '放行並核准' : '核准'), h('button', { class: 'danger', onclick: post('reject', () => ({ version: v.version, reason: why.value }), '已退件') }, '退件')),
      blocked && h('p', { class: 'small soft' }, '這張發票有不能放行的錯誤，只能退件。'));
  }
  if (v.status === 'APPROVED' && can('TREASURY')) return h('section', { class: 'act' }, h('div', { class: 'row' }, h('button', { class: 'main', onclick: post('payment-request', null, '已建立請款') }, `建立請款 ${fmt(v.payable)} 元`)), h('p', { class: 'small soft' }, '只建立請款紀錄，不會匯款。'));
  return null;
}

function upload() {
  viewSeq++; selected = null;
  const pick = (accept, fn) => h('input', { type: 'file', accept, onchange: async ev => {
    const file = ev.target.files[0]; if (!file) return;
    const body = new FormData(); body.append('file', file);
    ev.target.disabled = true;
    try { await fn(body); } catch (e) { say(e.data?.existingId ? '這張發票已經入帳' : e.message, true); if (e.data?.existingId) await open(e.data.existingId); }
    finally { ev.target.disabled = false; ev.target.value = ''; }
  } });
  body(h('h1', {}, '新增發票'),
    h('section', { class: 'block' }, h('h2', {}, '電子發票 XML'), h('p', { class: 'soft' }, '直接比對，不需要人工輸入。'), h('div', {}, pick('.xml', async b => { const v = await api('POST', '/invoices/xml', b); say('已建檔'); await open(v.id); }))),
    h('section', { class: 'block' }, h('h2', {}, '發票照片'), h('p', { class: 'soft' }, '支援 JPEG 和 PNG。系統會先讀取內容，核對後才建檔。'), h('div', {}, pick('image/jpeg,image/png', async b => {
      const seq = viewSeq; let doc = await api('POST', '/documents', b), failed = null;
      if (doc.job && !doc.draft) {
        say('正在讀取照片…');
        try { await waitJob(doc.job.id); doc = await api('GET', `/documents/${doc.id}`); } catch (e) { failed = `照片讀取失敗（${e.message}），請手動輸入。`; }
      }
      if (seq === viewSeq) await review(doc, failed);
    }))));
}
async function review(doc, failed) {
  notice.replaceChildren();
  const f = doc.draft?.fields || {}, seq = viewSeq, pic = await image(doc.id);
  if (seq !== viewSeq) return;
  const defs = [['invoiceNo', '發票號碼'], ['invoiceDate', '發票日期', 'date'], ['sellerName', '賣方名稱'], ['sellerTaxId', '賣方統編'], ['buyerTaxId', '買方統編'], ['poNo', '採購單號'], ['taxType', '課稅別（1 應稅、2 零稅率、3 免稅）'],
    ['taxRate', '稅率', 'number'], ['salesAmount', '銷售額（未稅）', 'number'], ['taxAmount', '稅額', 'number'], ['totalAmount', '總計', 'number']];
  const make = (type, value, label) => h('input', { type: type || 'text', step: type === 'number' ? 'any' : null, value: value ?? '', 'aria-label': label });
  const input = Object.fromEntries(defs.map(([k, , t]) => [k, make(t, f[k])]));
  const tbody = h('tbody', {}), cols = [['description', '品名', 'text', 'desc'], ['unit', '單位'], ['qty', '數量', 'number'], ['unitPrice', '單價', 'number'], ['amount', '金額', 'number']], rows = [];
  const addRow = (l = {}) => {
    const cells = Object.fromEntries(cols.map(([k, t, type]) => [k, make(type, l[k], t)])), row = { cells };
    const tr = h('tr', {}, cols.map(([k, , , c]) => h('td', { class: c }, cells[k])), h('td', {}, h('button', { class: 'link', type: 'button', onclick: () => { rows.splice(rows.indexOf(row), 1); tr.remove(); } }, '移除')));
    rows.push(row); tbody.append(tr);
  };
  (f.lines?.length ? f.lines : [{}]).forEach(addRow);
  const num = x => x.value === '' ? null : Number(x.value);
  body(h('h1', {}, '核對發票內容'),
    failed ? h('p', { class: 'note warn' }, failed) : !doc.draft && h('p', { class: 'note' }, '尚未啟用照片讀取，請對照影像手動輸入。'),
    doc.draft?.warnings?.length > 0 && h('div', { class: 'note' }, h('b', {}, '以下內容請特別核對'), h('ul', {}, doc.draft.warnings.map(w => h('li', {}, w)))),
    h('form', { class: 'block', onsubmit: act(async () => {
      const inv = Object.fromEntries(defs.map(([k, , t]) => [k, t === 'number' ? num(input[k]) : input[k].value.trim() || null]));
      inv.lines = rows.map(({ cells: c }) => ({ description: c.description.value.trim(), unit: c.unit.value.trim() || null, qty: num(c.qty), unitPrice: num(c.unitPrice), amount: num(c.amount) }));
      try { const v = await api('POST', '/invoices', { invoice: inv, documentId: doc.id }); say('已建檔'); await open(v.id); }
      catch (e) { if (e.data?.existingId) { await open(e.data.existingId); } throw e; }
    }) }, h('div', { class: 'with-image' }, pic, h('div', { class: 'fields' }, defs.map(([k, t]) => h('label', {}, t, input[k])))),
      h('div', { class: 'scroll' }, h('table', { class: 'lines' }, h('thead', {}, h('tr', {}, cols.map(([, t]) => h('th', {}, t)), h('th', {}))), tbody)),
      h('div', { class: 'row' }, h('button', { type: 'button', onclick: () => addRow() }, '加一行'), h('button', { class: 'main' }, '內容正確，建檔'))));
}
login();
