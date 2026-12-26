// One receipt: right after a sale with the change in large figures, later to look at it, print it again or take goods back.

import { announce, button, fill, h, icon, money, note, spinner } from './ui.js';
import { isTestInvoice, realInvoice } from './cart.js';
import { printPaper, receiptPaper, ticketPaper } from './print.js';

/** Where a receipt is on its way to the server, with a picture and a word. */
export function syncTag({ t, state }, r) {
  const { unconfirmed, denied } = state.outbox;
  const unsigned = [...(unconfirmed?.ids ?? []), ...(denied?.ids ?? [])].includes(r.id);
  const [picture, text, kind] = { waiting: ['clock', t.syncWaiting, 'warn'], sent: ['check', t.syncSent, 'ok'], attention: ['alert', t.syncAttention, 'bad'], blocked: ['lock', unsigned ? t.syncUnsigned : t.syncBlocked, 'warn'] }[r.sync];
  return h('span', { class: 'tag ' + kind }, icon(picture), text);
}

const paidBy = (t, r) => r.payments.map((p) => `${p.method === 'Cash' ? t.cash : t.vietqr} ${money(p.amount)}`).join(' + ');

/** The server has something else under the name of this receipt: both, side by side, and what to do about it. */
export function differsBlock({ t }, r) {
  const side = (title, one) => h('div', null, h('dt', null, title), h('dd', null, h('strong', null, money(one.total)), h('span', { class: 'muted' }, paidBy(t, one))));
  return h('div', { class: 'differs' }, h('p', null, h('strong', null, t.differsTitle)),
    h('dl', null, side(t.differsHere, r), side(t.differsServer, r.onServer)),
    h('ol', null, h('li', null, t.differsCall), h('li', null, t.differsPaper), h('li', null, t.differsCorrect)));
}

export function receiptScreen(app, { param: id }) {
  const { t, till } = app;
  let fresh = app.justSold === id;
  let receipt = app.receipts.get(id) ?? null;
  let refused = null;   // why the server did not take a return; it is not on the device any more
  const root = h('div', { class: 'receipt-page' });
  const next = button(t.newSale, { kind: 'primary big', iconName: 'plus', 'data-focus': 'new', onclick: () => app.go('', { replace: true }) });

  async function load() {
    try {
      const wasUnsure = unsure();
      receipt = await till.receipt(id);
      app.receipts.set(id, receipt);
      const settled = wasUnsure && !unsure();
      if (settled) fresh = true;   // the money is due only now, also when the page was opened again in between
      show();
      if (settled) announce(`${t.returned}. ${t.refund}: ${money(receipt.total)}`);
    } catch (error) {
      if (unsure() && error?.code === 'till.receipt-unknown') { refused ??= app.message(error); show(); }
      if (!receipt) fill(root, h('div', { class: 'page narrow' }, h('h1', { tabindex: '-1' }, t.receiptMissing), note('bad', app.message(error)), button(t.tryAgain, { onclick: load }), button(t.back, { onclick: () => app.go('receipts') })));
    }
  }

  /** A return that the server may or may not have: until that is known, no money leaves the drawer. */
  const unsure = () => receipt?.kind === 'Return' && receipt.sync !== 'sent';

  function showUnsure() {
    const r = receipt;
    const transferred = r.payments.some((p) => p.method === 'VietQR');
    // In need of attention is not the same as not saved: an earlier request, whose answer was lost, may have saved it.
    const stuck = r.sync === 'attention';
    const [title, cash, transfer] = refused || r.refused ? [t.returnRefused, t.returnRefusedText, t.returnRefusedTransfer]
      : stuck ? [t.returnStuck, t.returnStuckText, t.returnStuckTransfer] : [t.returnUnsure, t.returnHold, t.returnHoldTransfer];
    fill(root,
      h('section', { class: 'receipt-main' },
        h('h1', { tabindex: '-1' }, title),
        note('bad', h('strong', null, transferred ? transfer : cash)),
        refused ? h('p', null, refused) : r.error ? h('p', null, app.message(r.error)) : null,
        h('div', { class: 'tags' }, h('span', { class: 'tag' }, r.printedNumber), h('span', { class: 'tag' }, icon('returned'), t.kindReturn), refused ? null : syncTag(app, r)),
        refused ? button(t.back, { kind: 'primary big', 'data-focus': 'leave', onclick: () => app.go('receipts', { replace: true }) })
          : r.sync === 'blocked' ? button(t.goStatus, { kind: 'primary big', 'data-focus': 'go-status', onclick: () => app.go('status') })
            : [button(t.returnCheck, { kind: 'primary big', 'data-focus': 'check', disabled: !app.state.online, onclick: check }), app.state.online ? null : h('p', { class: 'hint' }, t.returnCheckOffline)]));
  }

  /** Goes on with the same return, never with a second one. */
  const check = () => app.run('check-return', async () => {
    try {
      await (app.returns.get(id) ?? (() => till.retry(id)))();
    } catch (error) {
      if (error?.code !== 'till.return-pending') {
        if (await till.receipt(id).then(() => false, (e) => e?.code === 'till.receipt-unknown')) refused = app.message(error);
        else throw error;
      }
    }
    if (refused) show();
    else await load();
  });

  function show() {
    if (unsure()) { showUnsure(); return; }
    const r = receipt;
    const change = r.payments.reduce((sum, p) => sum + (p.change ?? 0), 0);
    const isReturn = r.kind === 'Return';
    const invoice = realInvoice(r);
    fill(root,
      h('section', { class: 'receipt-main' },
        fresh ? [
          h('h1', { class: 'done-title', tabindex: '-1' }, icon('check'), isReturn ? t.returned : t.sold),
          isReturn ? h('div', { class: 'big-sum' }, h('span', null, t.refund), h('strong', null, money(r.total)))
            : change ? h('div', { class: 'big-sum give' }, h('span', null, t.giveChange), h('strong', null, money(change)))
              : h('div', { class: 'big-sum' }, h('span', null, t.total), h('strong', null, money(r.total)), h('small', null, t.noChange)),
        ] : h('h1', { tabindex: '-1' }, t.receiptTitle(r.printedNumber)),
        h('div', { class: 'tags' }, fresh ? h('span', { class: 'tag' }, r.printedNumber) : null, isReturn && !fresh ? h('span', { class: 'tag' }, icon('returned'), t.kindReturn) : null, syncTag(app, r), r.late ? h('span', { class: 'tag warn' }, icon('clock'), t.syncLate) : null),
        r.onServer ? note('bad', differsBlock(app, r)) : r.sync === 'attention' && r.error ? note('bad', app.message(r.error), ' ', button(t.goStatus, { kind: 'quiet', onclick: () => app.go('status') })) : null,
        invoice ? note('ok', `${t.invoice}: ${invoice.number}`, invoice.lookup ? h('div', null, `${t.invoiceLookup}: ${invoice.lookup}`) : null) : null,
        isTestInvoice(r) ? note('warn', h('strong', null, t.invoiceTest), ' ', t.invoiceTestText) : null,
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
    const why = !user?.manager ? t.takeBackManager : r.sync !== 'sent' && !r.onServer ? t.takeBackUnsent : phase !== 'selling' ? t.takeBackNoShift : !online ? t.takeBackOffline : null;
    return h('div', { class: 'stack' }, button(t.takeBack, { kind: 'big', iconName: 'returned', disabled: Boolean(why), 'data-focus': 'take-back', 'aria-describedby': why ? 'why-not' : null, onclick: () => app.go('return/' + encodeURIComponent(id)) }),
      why ? h('p', { class: 'hint', id: 'why-not' }, why) : null);
  }

  if (receipt) show();
  else fill(root, spinner(t.loading));
  if (!receipt || !fresh) load();
  return {
    title: receipt ? t.receiptTitle(receipt.printedNumber) : t.receipts,
    element: root,
    focus: fresh && !unsure() ? next : null,
    // The mark "waiting" must go away as soon as the server has the sale.
    update: () => { if (refused) return; if (unsure()) show(); if (receipt && receipt.sync !== 'sent') load(); else if (receipt && !fresh) show(); },
    back: () => app.go(fresh ? '' : 'receipts'),
    leave: () => { if (fresh) app.justSold = null; },
  };
}
