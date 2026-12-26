// A manager takes goods back. The server says how much money that is; the screen never calculates it.

import { button, confirm, fill, h, money, note, spinner, stepper, amount } from './ui.js';
import { uuid } from './draft.js';

export function returnScreen(app, { param: id }) {
  const { t, till } = app;
  const key = uuid();
  const root = h('div', { class: 'page' }, spinner(t.loading));
  const back = new Map();   // row -> { qty, restock }
  let receipt = null;
  let preview = null;
  let asked = 0;
  let timer;
  let method = null;
  let sent = false;
  let failure = null;   // stays until something else is chosen: a change of the till must not wipe it away

  const list = h('ul', { class: 'return-lines' });
  const result = h('div', { class: 'return-foot' });
  const methods = [app.state.register?.takesCash && 'Cash', app.state.register?.takesVietqr && 'VietQR'].filter(Boolean);

  async function load() {
    try {
      receipt = await till.receipt(id);
      // Only what the server has can be given back.
      receipt = receipt.onServer ?? receipt;
    } catch (error) {
      fill(root, h('h1', { tabindex: '-1' }, t.receiptMissing), note('bad', app.message(error)), button(t.tryAgain, { onclick: load }));
      return;
    }
    // Money goes back the way it came when it came in one way only.
    method = methods.includes(receipt.payments[0]?.method) ? receipt.payments[0].method : methods[0];
    showLines();
    showResult();
    fill(root, h('h1', { tabindex: '-1' }, t.returnTitle(receipt.printedNumber)), h('div', { class: 'page-line' }, h('p', { class: 'muted' }, t.returnText),
      button(t.returnAll, { 'data-focus': 'all', onclick: () => { for (const l of receipt.lines) back.set(l.row, { ...back.get(l.row), qty: l.qty }); showLines(); ask(); } })), list, h('p', { class: 'hint' }, t.restockHint), result);
    root.querySelector('h1').focus({ preventScroll: true });
  }

  function showLines() {
    fill(list, receipt.lines.map((line) => {
      const { qty = 0, restock } = back.get(line.row) ?? {};
      const set = (changes) => { back.set(line.row, { qty, restock, ...changes }); showLines(); ask(); };
      const choice = h('select', { id: 'restock-' + line.row, 'data-focus': 'restock-' + line.row, onchange: (e) => set({ restock: { yes: true, no: false }[e.target.value] }) },
        h('option', { value: 'auto', selected: restock === undefined }, t.restockAuto), h('option', { value: 'yes', selected: restock === true }, t.restockYes), h('option', { value: 'no', selected: restock === false }, t.restockNo));
      return h('li', { class: qty ? 'chosen' : null },
        h('div', { class: 'line-text' }, h('strong', null, line.title), line.optionTitles.length ? h('span', { class: 'muted' }, line.optionTitles.join(', ')) : null, h('span', { class: 'muted' }, `${t.returnOf(line.qty)} · ${amount(line.net)}`)),
        stepper({ qty, min: 0, max: line.qty, removable: false, label: t.lineQty(line.title), less: t.less(line.title), more: t.more(line.title), focus: line.row, onchange: (n) => set({ qty: n }) }),
        qty ? h('div', { class: 'restock' }, h('label', { for: choice.id }, t.restock), choice) : null);
    }));
  }

  const chosen = () => receipt.lines.filter((l) => back.get(l.row)?.qty).map((l) => {
    const { qty, restock } = back.get(l.row);
    return { row: l.row, qty, ...(restock === undefined ? {} : { restock }) };
  });

  function ask() {
    clearTimeout(timer);
    const mine = ++asked;
    preview = null;
    failure = null;
    sent = false;   // it was said of the former amount
    const lines = chosen();
    if (!lines.length) { showResult(); return; }
    fill(result, spinner(t.refundCounting));
    timer = setTimeout(async () => {
      try {
        const answer = await till.previewReturn({ original: id, lines });
        if (mine !== asked) return;
        preview = answer;
        showResult();
      } catch (error) {
        if (mine === asked) fill(result, note('bad', app.message(error)), button(t.tryAgain, { onclick: ask }));
      }
    }, 300);
  }

  function showResult() {
    const error = failure && note('bad', failure);
    if (!preview) { fill(result); return; }
    if (!app.state.online) { fill(result, error, note('warn', t.takeBackOffline)); return; }
    if (!method) { fill(result, note('bad', t.refundNoMethod)); return; }
    fill(result,
      error,
      h('div', { class: 'sum-row grand' }, h('span', null, t.refund), h('strong', null, money(preview.total))),
      methods.length > 1 ? h('div', { class: 'segmented', role: 'group', 'aria-label': t.method }, methods.map((m) => h('button', { type: 'button', 'data-focus': 'm-' + m, 'aria-pressed': String(m === method), onclick: () => { method = m; sent = false; failure = null; showResult(); } }, m === 'Cash' ? t.refundCash : t.refundTransfer))) : null,
      method === 'VietQR' && preview.total ? h('label', { class: 'check' }, h('input', { type: 'checkbox', 'data-focus': 'sent', checked: sent, onchange: (e) => { sent = e.target.checked; } }), h('span', null, t.refundSent)) : null,
      button(t.refundDo(money(preview.total)), { kind: 'primary big', iconName: 'returned', 'data-focus': 'refund', onclick: giveBack }));
  }

  function failed(text) {
    failure = text;
    showResult();
  }

  async function giveBack() {
    const { total } = preview;
    if (method === 'VietQR' && total && !sent) { failed(t.refundMissing); return; }
    if (!(await confirm({ title: t.refundTitle(money(total)), text: t.refundText, yes: t.refundDo(money(total)), no: t.cancel, closeLabel: t.close }))) return;
    const payments = total ? [{ method, amount: total, ...(method === 'Cash' ? { tendered: total } : { confirmed: true }) }] : [];
    const lines = chosen();
    const save = () => till.giveBack({ key, original: id, lines, payments });
    await app.run('give-back', async () => {
      const saved = await save().catch(async (error) => {
        // Nobody knows whether the server has it. Its own page says so, and nothing can be changed here any more.
        const unsure = error?.code === 'till.return-pending' ? await till.sold(key) : null;
        if (!unsure) throw error;
        app.returns.set(unsure.id, save);
        return unsure;
      });
      app.receipts.set(saved.id, saved);
      app.justSold = saved.id;
      app.go('receipt/' + encodeURIComponent(saved.id), { replace: true });
    }, failed);
  }

  load();
  return { title: t.takeBack, element: root, update: () => { if (receipt && preview) showResult(); }, leave: () => { clearTimeout(timer); asked = -1; }, back: () => app.go('receipt/' + encodeURIComponent(id)) };
}
