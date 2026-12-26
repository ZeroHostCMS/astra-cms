// The receipts of this device, and of the server while it can be reached. Two of them can carry the same printed number
// when one arrived late, so time and total always stand next to it.

import { button, fill, h, icon, money, note, spinner, dateTime } from './ui.js';
import { syncTag } from './screen-receipt.js';

const LIMIT = 50;

export function receiptsScreen(app) {
  const { t, till } = app;
  const list = h('div', { class: 'stack' }, spinner(t.loading));
  const notes = h('div');
  let timer;
  let asked = 0;
  let seen = '';

  const input = h('input', { id: 'receipt-search', type: 'search', autocomplete: 'off', autocapitalize: 'characters', spellcheck: 'false', inputmode: 'text', placeholder: t.receiptsPlaceholder,
    'aria-label': t.receiptsSearch, 'aria-keyshortcuts': '/', oninput: () => { clearTimeout(timer); timer = setTimeout(load, 250); } });

  async function load() {
    const mine = ++asked;
    const text = input.value.trim();
    try {
      const receipts = await till.receipts({ ...(text ? { text } : {}), limit: LIMIT });
      if (mine === asked) show(receipts, text);
    } catch (error) {
      if (mine === asked) fill(list, note('bad', app.message(error)), button(t.tryAgain, { onclick: load }));
    }
  }

  function show(receipts, text) {
    const times = new Map();
    for (const r of receipts) {
      app.receipts.set(r.id, r);
      times.set(r.printedNumber, (times.get(r.printedNumber) ?? 0) + 1);
    }
    const twins = receipts.some((r) => times.get(r.printedNumber) > 1);
    fill(list, twins && text ? note('warn', t.receiptsTwins) : null,
      receipts.length ? h('ul', { class: 'rows' }, receipts.map((r) => h('li', null, h('button', { type: 'button', class: 'row', 'data-focus': 'r-' + r.id, onclick: () => app.go('receipt/' + encodeURIComponent(r.id)) },
        icon(r.kind === 'Return' ? 'returned' : 'receipt'),
        h('span', { class: 'row-main' }, h('strong', null, r.printedNumber), h('span', { class: 'muted' }, dateTime(r.time) + ' · ' + r.cashier)),
        h('strong', { class: 'row-sum' }, (r.kind === 'Return' ? '−' : '') + money(r.total)),
        h('span', { class: 'row-tags' }, r.kind === 'Return' ? h('span', { class: 'tag' }, t.kindReturn) : null, times.get(r.printedNumber) > 1 ? h('span', { class: 'tag warn' }, icon('alert'), t.sameNumber) : null, syncTag(app, r))))))
        : h('div', { class: 'empty' }, icon('receipt'), h('strong', null, text ? t.receiptsNothing(text) : t.receiptsNone)));
  }

  function update() {
    const { online, outbox } = app.state;
    const now = JSON.stringify([online, outbox]);
    if (now === seen) return;
    seen = now;
    fill(notes, online ? null : note('warn', t.receiptsOffline));
    load();
  }

  update();
  return {
    title: t.receipts,
    element: h('div', { class: 'page' }, h('h1', null, t.receipts), h('div', { class: 'search' }, icon('search'), input), notes, list),
    update,
    leave: () => { clearTimeout(timer); asked = -1; },
    shortcut: (key, e) => { if (key === '/') { e.preventDefault(); input.focus(); } },
  };
}
