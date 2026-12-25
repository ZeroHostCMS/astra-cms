// One receipt: right after a sale with the change in large figures, later to look at it, print it again or take goods back.

import { button, fill, h, icon, money, note, spinner } from './ui.js';
import { printPaper, receiptPaper, ticketPaper } from './print.js';

/** Where a receipt is on its way to the server, with a picture and a word. */
export function syncTag({ t }, r) {
  const [picture, text, kind] = { waiting: ['clock', t.syncWaiting, 'warn'], sent: ['check', t.syncSent, 'ok'], attention: ['alert', t.syncAttention, 'bad'], blocked: ['lock', t.syncBlocked, 'warn'] }[r.sync];
  return h('span', { class: 'tag ' + kind }, icon(picture), text);
}

export function receiptScreen(app, { param: id }) {
  const { t, till } = app;
  const fresh = app.justSold === id;
  let receipt = app.receipts.get(id) ?? null;
  const root = h('div', { class: 'receipt-page' });
  const next = button(t.newSale, { kind: 'primary big', iconName: 'plus', 'data-focus': 'new', onclick: () => app.go('', { replace: true }) });

  async function load() {
    try {
      receipt = await till.receipt(id);
      app.receipts.set(id, receipt);
      show();
    } catch (error) {
      if (!receipt) fill(root, h('div', { class: 'page narrow' }, h('h1', { tabindex: '-1' }, t.receiptMissing), note('bad', app.message(error)), button(t.tryAgain, { onclick: load }), button(t.back, { onclick: () => app.go('receipts') })));
    }
  }

  function show() {
    const r = receipt;
    const change = r.payments.reduce((sum, p) => sum + (p.change ?? 0), 0);
    const isReturn = r.kind === 'Return';
    fill(root,
      h('section', { class: 'receipt-main' },
        fresh ? [
          h('h1', { class: 'done-title', tabindex: '-1' }, icon('check'), isReturn ? t.returned : t.sold),
          isReturn ? h('div', { class: 'big-sum' }, h('span', null, t.refund), h('strong', null, money(r.total)))
            : change ? h('div', { class: 'big-sum give' }, h('span', null, t.giveChange), h('strong', null, money(change)))
              : h('div', { class: 'big-sum' }, h('span', null, t.total), h('strong', null, money(r.total)), h('small', null, t.noChange)),
        ] : h('h1', { tabindex: '-1' }, t.receiptTitle(r.printedNumber)),
        h('div', { class: 'tags' }, fresh ? h('span', { class: 'tag' }, r.printedNumber) : null, isReturn && !fresh ? h('span', { class: 'tag' }, icon('returned'), t.kindReturn) : null, syncTag(app, r), r.late ? h('span', { class: 'tag warn' }, icon('clock'), t.syncLate) : null),
        r.sync === 'attention' && r.error ? note('bad', app.message(r.error), ' ', button(t.goStatus, { kind: 'quiet', onclick: () => app.go('status') })) : null,
        r.invoice?.number ? note('ok', `${t.invoice}: ${r.invoice.number}`, r.invoice.lookup ? h('div', null, `${t.invoiceLookup}: ${r.invoice.lookup}`) : null) : null,
        h('div', { class: 'receipt-actions' },
          button(t.printReceipt, { kind: 'big', iconName: 'print', 'data-focus': 'print', onclick: () => printPaper(receiptPaper(app, receipt)) }),
          isReturn ? null : button(t.printTicket, { kind: 'big', iconName: 'cup', 'data-focus': 'ticket', onclick: () => printPaper(ticketPaper(app, receipt)) }),
          fresh || isReturn ? null : takeBack(r)),
        fresh ? next : null),
      h('section', { class: 'receipt-paper', 'aria-label': t.receiptTitle(r.printedNumber) }, receiptPaper(app, r)));
  }

  /** The button when it can be used, and otherwise the reason why not. */
  function takeBack(r) {
    const { user, online, phase } = app.state;
    const why = !user?.manager ? t.takeBackManager : r.sync !== 'sent' ? t.takeBackUnsent : phase !== 'selling' ? t.takeBackNoShift : !online ? t.takeBackOffline : null;
    return h('div', { class: 'stack' }, button(t.takeBack, { kind: 'big', iconName: 'returned', disabled: Boolean(why), 'data-focus': 'take-back', 'aria-describedby': why ? 'why-not' : null, onclick: () => app.go('return/' + encodeURIComponent(id)) }),
      why ? h('p', { class: 'hint', id: 'why-not' }, why) : null);
  }

  if (receipt) show();
  else fill(root, spinner(t.loading));
  if (!receipt || !fresh) load();
  return {
    title: receipt ? t.receiptTitle(receipt.printedNumber) : t.receipts,
    element: root,
    focus: fresh ? next : null,
    // The mark "waiting" must go away as soon as the server has the sale.
    update: () => { if (receipt && receipt.sync !== 'sent') load(); else if (receipt && !fresh) show(); },
    back: () => app.go(fresh ? '' : 'receipts'),
    leave: () => { if (fresh) app.justSold = null; },
  };
}
