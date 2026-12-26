// Taking the money: cash with quick amounts and change, VietQR, or several parts. The sale is stored by the till when the
// last part is taken. Its key is that of the cart, so pressing twice or coming back after a crash gives one receipt.

import { bare, emailLooksRight, paidSoFar, pieces, quickAmounts, taxCodeLooksRight, taxCodeNeedsName } from './cart.js';
import { qrMatrix, qrPath } from './qr.js';
import { vietQr } from './vietqr.js';
import { amount, announce, button, confirm, currencyDigits, dateTime, dialog, fill, h, icon, iconButton, money, moneyField, note, spinner, toast, tooSoonAfter, viewChanged } from './ui.js';

export function payScreen(app) {
  const { t, till } = app;
  const { register, bank, book } = app.state;
  // A VietQR code is always in dong.
  const canQr = Boolean(register?.takesVietqr && bank && book?.currency === 'VND');
  const methods = [register?.takesCash && 'Cash', register?.takesVietqr && 'VietQR'].filter(Boolean);

  if (!app.draft.payAt) app.change({ payAt: new Date() });
  let total = app.priced(app.draft.payAt).priced?.total ?? null;
  let method = methods[0];
  let tendered = null;       // null: exactly what is due
  let split = false;
  let part = null;
  let selling = false;
  let transferNote = '';     // the number that the receipt of this cart will have
  let numberFailed = null;
  let asking = false;
  let changedAt = -Infinity; // when another amount than before was last asked for
  let shown;                 // waits until a code was on the screen long enough to be scanned

  const alerts = h('div');
  const former = h('div');
  const invoice = h('div');
  const head = h('div', { class: 'due' });
  const parts = h('div');
  const chooser = h('div');
  const panel = h('div', { class: 'pay-panel' });
  const foot = h('div', { class: 'pay-foot' });
  const summary = h('aside', { class: 'pay-summary', 'aria-label': t.cart });
  const finish = button('', { kind: 'primary big', 'data-focus': 'finish', onclick: () => take() });
  const finishLabel = finish.querySelector('span');

  const left = () => total - paidSoFar(app.draft.paid);
  const splitAmount = () => (part !== null && part > 0 && part <= left() ? part : null);
  const due = () => (split ? splitAmount() ?? 0 : left());

  const coded = () => app.draft.coded;

  /** A code that is gone from the screen may still be on the phone of the customer, or paid. */
  function showCoded() {
    const other = coded().filter((sum) => method !== 'VietQR' || sum !== due());
    fill(former, other.length ? note('warn', h('strong', null, t.codedTitle(other.map((sum) => money(sum)).join(', '))), ' ', t.codedText) : null);
  }

  /* ---------- parts of the picture ---------- */

  function showDue() {
    const paid = app.draft.paid;
    fill(head, h('span', { class: 'due-label' }, paid.length ? t.stillToPay : t.toPay), h('strong', { class: 'due-amount' }, money(Math.max(0, left()))));
    fill(parts, paid.length ? h('ul', { class: 'paid', 'aria-label': t.paidParts }, paid.map((p, i) => {
      const what = `${methodName(p.method)} ${money(p.amount)}`;
      return h('li', null, icon('check'), h('span', null, methodName(p.method)), h('strong', null, money(p.amount)), iconButton('close', t.paidRemove(what), { onclick: () => removePart(i) }));
    })) : null);
  }

  const methodName = (m) => (m === 'Cash' ? t.cash : t.vietqr);

  function showChooser() {
    fill(chooser,
      methods.length > 1 ? h('div', { class: 'segmented', role: 'group', 'aria-label': t.method }, methods.map((m) => h('button', { type: 'button', 'data-focus': 'method-' + m, 'aria-pressed': String(m === method), onclick: () => { method = m; tendered = null; show(); } },
        icon(m === 'Cash' ? 'cash' : 'qr'), h('span', null, methodName(m))))) : null);
  }

  function showPanel() {
    fill(panel, splitPart(), method === 'Cash' ? cashPanel() : method === 'VietQR' ? qrPanel() : note('bad', t.noMethod));
  }

  function splitPart() {
    if (!split) return null;
    const problem = h('p', { class: 'field-error', role: 'alert' });
    const field = moneyField({ id: 'split-amount', label: t.splitAmount, value: part, onchange: (value) => {
      part = value;
      tendered = null;
      fill(problem, value !== null && splitAmount() === null ? t.splitInvalid(money(left())) : null);
      showRest();
    } });
    const half = h('button', { type: 'button', class: 'btn', onclick: () => {
      part = Math.ceil(left() / 2);
      // An even amount of cash: nobody pays 22,501 dong in notes.
      if (book?.currency === 'VND') part = Math.min(left(), Math.ceil(part / 1000) * 1000);
      field.value = part;
      tendered = null;
      fill(problem);
      showRest();
    } }, t.splitHalf);
    return h('div', { class: 'split' }, field.element, half, problem);
  }

  // What stands below the amount of this part. The field itself stays, or typing would lose its place.
  let rest = null;
  function showRest() {
    fill(rest, method === 'Cash' ? cashContent() : qrContent());
    showFoot();
  }

  function cashPanel() {
    rest = h('div', null, cashContent());
    return rest;
  }

  function qrPanel() {
    if (!canQr) return note('warn', t.qrUnavailable);
    rest = h('div', null, qrContent());
    return rest;
  }

  let changeBox = null;
  function cashContent() {
    const need = due();
    changeBox = h('div', { class: 'change' });
    const field = moneyField({ id: 'tendered', label: t.tendered, value: tendered ?? (need || null), onchange: (value) => { tendered = value; mark(); showChange(); }, onenter: () => take() });
    const quick = [need, ...quickAmounts(need, book?.currency, currencyDigits())];
    const buttons = quick.map((sum, i) => h('button', { type: 'button', class: 'btn quick', 'data-sum': sum, 'data-focus': 'quick-' + i,
      onclick: () => { tendered = i === 0 ? null : sum; field.value = sum; mark(); showChange(); } }, i === 0 ? t.exact : amount(sum)));
    const mark = () => buttons.forEach((b) => b.setAttribute('aria-pressed', String(Number(b.dataset.sum) === (tendered ?? need))));
    mark();
    showChange();
    return need > 0 ? [h('div', { class: 'quick-row', role: 'group', 'aria-label': t.tendered }, buttons), field.element, changeBox] : null;
  }

  function showChange() {
    const back = (tendered ?? due()) - due();
    fill(changeBox, back >= 0
      ? h('div', { class: 'sum-row grand' + (back ? ' give' : '') }, h('span', null, t.change), h('strong', null, money(back)))
      : h('div', { class: 'stack' }, note('warn', t.short(money(-back))),
        tendered > 0 && !split && methods.length ? button(t.shortSplit(money(tendered)), { onclick: () => takePart({ method: 'Cash', amount: tendered, tendered }) }) : null));
    if (tendered !== null) announce(back >= 0 ? `${t.change} ${money(back)}` : t.short(money(-back)));
    showFoot();
  }

  function qrContent() {
    clearTimeout(shown);
    const sum = due();
    if (!sum) return null;
    if (!transferNote) {
      if (!numberFailed) { reserve(); return spinner(t.numberWaiting); }
      return h('div', { class: 'stack' }, note('bad', h('strong', null, t.numberMissing), ' ', numberFailed), button(t.tryAgain, { 'data-focus': 'number-again', onclick: () => { numberFailed = null; showRest(); } }));
    }
    let picture;
    try {
      picture = qrPath(qrMatrix(vietQr({ bin: bank.bin, account: bank.account, amount: sum, note: transferNote })));
    } catch {
      return note('bad', t.qrFailed);
    }
    shown = setTimeout(() => { if (!coded().includes(sum)) app.change({ coded: [...coded(), sum] }); }, 1000);
    const row = (label, value) => h('div', null, h('dt', null, label), h('dd', null, value));
    return h('div', { class: 'transfer' },
      h('figure', null, qrPicture(picture, t.qrAlt(money(sum), bank.holder)), h('figcaption', null, t.qrTitle)),
      h('div', { class: 'transfer-text' }, h('dl', null, row(t.total, money(sum)), row(t.holder, bank.holder), row(t.account, bank.account), row(t.transferText, transferNote))));
  }

  /** The text of a transfer is a promise: the receipt gets this number, whatever happens in between. */
  async function reserve() {
    if (asking) return;
    asking = true;
    try {
      transferNote = await till.reserveNumber(app.draft.key);
    } catch (error) {
      numberFailed = app.message(error);
    }
    asking = false;
    if (method === 'VietQR' && !selling && root.isConnected && left() > 0) showRest();
  }

  const buyerLost = () => app.draft.invoice && !app.draft.buyer;

  function showFoot() {
    showCoded();
    fill(invoice, buyerLost() ? note('warn', h('strong', null, t.buyerLost), ' ', t.buyerLostText) : null);
    const last = due() === left();
    const sum = due();
    const short = method === 'Cash' && tendered !== null && tendered < sum;
    finishLabel.textContent = selling ? t.selling
      : method === 'VietQR' ? (last ? t.seenTransfer : t.seenTransferPart(money(sum)))
        : last ? t.finish : t.finishPart(money(sum));
    finish.disabled = selling || total === null || left() < 0 || (left() > 0 && (!sum || short || (method === 'VietQR' && !(canQr && transferNote)) || !method));
    fill(foot,
      left() > 1 && method ? button(split ? t.splitStop : t.split, { kind: 'quiet', 'data-focus': 'split', onclick: () => { split = !split; part = null; tendered = null; show(); if (split) panel.querySelector('input')?.focus(); } }) : null,
      app.state.book ? button(app.draft.buyer ? t.buyerSet(app.draft.buyer.name || app.draft.buyer.taxCode || app.draft.buyer.email || app.draft.buyer.address) : t.buyer, { kind: 'quiet', iconName: app.draft.buyer ? 'check' : 'receipt', 'data-focus': 'buyer', onclick: () => editBuyer(app, showFoot) }) : null,
      // Next to the button that it is about, where no small screen can scroll it away.
      method === 'VietQR' && canQr && transferNote && sum ? note('warn', t.qrWarning) : null,
      finish);
  }

  function showSummary() {
    const { priced } = app.priced(app.draft.payAt);
    const nets = new Map((priced?.lines ?? []).map((l) => [l.row, l]));
    fill(summary, h('h2', null, t.cart, ' ', h('span', { class: 'muted' }, t.pieces(pieces(app.draft.lines)))),
      h('ul', null, app.draft.lines.map((line) => h('li', null, h('span', { class: 'qty' }, line.qty + ' ×'), h('span', null, line.title, line.optionTitles.length ? h('small', null, line.optionTitles.join(', ')) : null), h('span', null, amount(nets.get(line.row)?.net ?? 0))))),
      priced?.discount ? h('div', { class: 'sum-row' }, h('span', null, t.discount), h('span', { class: 'saving' }, '−' + amount(priced.discount))) : null,
      h('div', { class: 'sum-row grand' }, h('span', null, t.total), h('strong', null, money(priced?.total ?? 0))));
  }

  function show() {
    clearTimeout(shown);
    showDue();
    if (total !== null && left() <= 0) {
      fill(chooser);
      fill(panel, left() < 0 ? note('bad', t.paidTooMuch) : total === 0 ? note('info', t.freeOfCharge) : null);
      showFoot();
      return;
    }
    showChooser();
    showPanel();
    showFoot();
  }

  /* ---------- taking money ---------- */

  /** False when the cart costs something else than what is on the screen; the new total is shown instead. */
  function stillTheSame() {
    const { priced, error } = app.priced(app.draft.payAt);
    if (priced && priced.total === total) return true;
    total = priced?.total ?? null;
    tendered = null;
    fill(alerts, note('bad', priced ? t.priceChanged(money(total)) : app.message(error)));
    showSummary();
    show();
    changedAt = performance.now();
    return false;
  }

  function take() {
    // The second half of a double tap, or of Enter pressed twice, was meant for the amount before: nobody has seen this one paid.
    if (tooSoonAfter(changedAt)) return;
    if (finish.disabled || selling || !stillTheSame()) return;
    const sum = due();
    if (buyerLost() && sum === left()) { askForBuyer(); return; }
    if (left() === 0) { sell(app.draft.paid); return; }
    const payment = method === 'Cash' ? { method, amount: sum, tendered: tendered ?? sum } : { method, amount: sum, confirmed: true };
    if (sum < left()) takePart(payment);
    else sell([...app.draft.paid, payment]);
  }

  /** The customer asked for an invoice, and what they said is gone. A sale without it cannot be mended here afterwards. */
  function askForBuyer() {
    const box = dialog({ title: t.buyerLost, closeLabel: t.close });
    fill(box.body, h('p', null, t.buyerLostAsk));
    fill(box.footer,
      button(t.buyerWithout, { 'data-focus': 'buyer-without', onclick: () => { app.change({ invoice: false }); box.close(); showFoot(); take(); } }),
      button(t.buyerAgain, { kind: 'primary', 'data-focus': 'buyer-again', onclick: () => { box.close(); editBuyer(app, showFoot); } }));
  }

  function takePart(payment) {
    if (!stillTheSame()) return;
    clearTimeout(shown);
    const { user, shift } = app.state;
    app.change({ paid: [...app.draft.paid, { ...payment, at: new Date().toISOString() }], taken: app.draft.taken ?? { shift: shift.name, by: user.id, name: user.name }, coded: payment.method === 'VietQR' ? coded().filter((sum) => sum !== payment.amount) : coded() });
    split = false;
    part = null;
    tendered = null;
    fill(alerts);
    show();
    changedAt = performance.now();
    announce(`${t.stillToPay} ${money(left())}`);
  }

  async function removePart(i) {
    if (!(await confirm({ title: t.paidRemoveTitle, text: t.paidRemoveText, yes: t.paidRemoveYes, no: t.cancel, closeLabel: t.close, danger: true }))) return;
    giveBack(app, i);
    show();
  }

  function sell(payments) {
    const { key, lines, buyer, payAt } = app.draft;
    selling = true;
    showFoot();
    return app.run('sell', async () => {
      const receipt = await till.sell({ key, at: payAt, lines: bare(lines), payments: payments.map(({ at, ...payment }) => payment), ...(buyer ? { buyer } : {}) });
      app.endCart();
      app.receipts.set(receipt.id, receipt);
      app.justSold = receipt.id;
      app.go('receipt/' + encodeURIComponent(receipt.id), { replace: true });
    }, (text) => {
      selling = false;
      fill(alerts, note('bad', text));
      alerts.scrollIntoView({ block: 'nearest' });
      showFoot();
    });
  }

  async function back() {
    if (selling) return;
    const paid = paidSoFar(app.draft.paid);
    if (paid && !(await confirm({ title: t.leavePaidTitle, text: t.leavePaidText(money(paid)), yes: t.back, no: t.cancel, closeLabel: t.close }))) return;
    app.go('');
  }

  const root = h('div', { class: 'pay' }, summary, h('section', { class: 'pay-main' }, h('div', { class: 'pay-scroll' }, h('h1', { class: 'sr-only' }, t.payTitle), alerts, former, invoice, head, parts, chooser, panel), foot));
  showSummary();
  show();
  return {
    title: t.payTitle,
    element: root,
    focus: finish,
    update: () => { if (!selling) stillTheSame(); },
    leave: () => clearTimeout(shown),
    back,
  };
}

/** One part of the money is back with the customer. */
function giveBack(app, i) {
  const paid = app.draft.paid.filter((_, n) => n !== i);
  app.change({ paid, taken: paid.length ? app.draft.taken : null });
}

/**
 * Money was received for a cart that ends without a sale, or that somebody else began or began in another shift. Every part
 * is given back and said to be, and with the last one the cart ends.
 */
export function settleScreen(app, { param: then }) {
  const { t } = app;
  const root = h('div', { class: 'page narrow' });

  function show() {
    const { paid, taken, lines } = app.draft;
    const other = app.paidElsewhere;
    fill(root, h('h1', { tabindex: '-1' }, t.settleTitle(money(paidSoFar(paid)))),
      note('warn', other ? t.settleOther : t.settleText),
      other && taken && taken.by !== app.state.user?.id && taken.shift === app.state.shift?.name ? note('info', t.settleSignOut(taken.name)) : null,
      taken ? h('dl', { class: 'facts-list' }, h('div', null, h('dt', null, t.settleBy), h('dd', null, taken.name)), h('div', null, h('dt', null, t.settleShift), h('dd', null, taken.shift))) : null,
      h('ul', { class: 'plain' }, lines.map((l) => h('li', null, `${l.qty} × ${l.title}`))),
      h('ul', { class: 'settle' }, paid.map((p, i) => h('li', { class: 'card' }, h('span', null, p.method === 'Cash' ? t.cash : t.vietqr, p.at ? h('small', null, dateTime(p.at)) : null), h('strong', null, money(p.amount)),
        button(p.method === 'Cash' ? t.settleCash : t.settleTransfer, { kind: 'big', iconName: 'returned', 'data-focus': 'given-' + i, onclick: () => given(i) })))),
      h('p', { class: 'hint' }, t.settleEnds),
      other ? null : button(t.settlePay, { kind: 'quiet', iconName: 'cash', 'data-focus': 'go-on', onclick: () => app.go('pay', { replace: true }) }));
    root.scrollTop = 0;
  }

  function given(i) {
    const { draft } = app;
    if (draft.paid.length > 1) {
      giveBack(app, i);
      show();
      viewChanged();   // the button of the next part stands there now
      announce(t.settleTitle(money(paidSoFar(app.draft.paid))));
      return;
    }
    app.endCart();
    const coded = app.codedWarning(draft);
    toast(coded ? `${t.cartCleared}. ${coded}` : t.cartCleared, { kind: coded ? 'bad' : 'ok' });
    app.go(then === 'close' ? 'close' : '', { replace: true });
  }

  show();
  return { title: t.settleTitle(money(paidSoFar(app.draft.paid))), element: root, update: show, back: () => app.go(then === 'close' ? 'close' : 'cart') };
}

export function qrPicture({ size, path }, label) {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', `0 0 ${size} ${size}`);
  svg.setAttribute('role', 'img');
  svg.setAttribute('aria-label', label);
  svg.setAttribute('class', 'qr');
  svg.setAttribute('shape-rendering', 'crispEdges');
  const dark = document.createElementNS(ns, 'path');
  dark.setAttribute('d', path);
  svg.append(dark);
  return svg;
}

/* ---------- a customer who wants an invoice in their name ---------- */

function editBuyer(app, saved) {
  const { t } = app;
  const box = dialog({ title: t.buyer, closeLabel: t.close });
  const field = (id, label, attrs) => {
    const problem = h('p', { class: 'field-error', id: `buyer-${id}-error`, role: 'alert' });
    const input = h('input', { id: 'buyer-' + id, type: 'text', autocomplete: 'off', value: app.draft.buyer?.[id] ?? '', 'aria-describedby': problem.id, ...attrs });
    return { id, input, problem, element: h('div', { class: 'field' }, h('label', { for: input.id }, label), input, problem) };
  };
  const fields = [
    field('taxCode', t.buyerTaxCode, { inputmode: 'numeric', maxlength: 20 }),
    field('name', t.buyerName, { maxlength: 200 }),
    field('address', t.buyerAddress, { maxlength: 300 }),
    field('email', t.buyerEmail, { type: 'email', inputmode: 'email', maxlength: 200 }),
  ];
  const taxCode = fields[0].input;
  // Asked while the customer is still here: later nobody knows the name, and the invoice has to be made today.
  const wrongWith = {
    taxCode: (value) => value && !taxCodeLooksRight(value) && t.buyerTaxCodeWrong,
    name: (value) => !value && taxCodeNeedsName(taxCode.value) && t.buyerNameMissing,
    email: (value) => value && !emailLooksRight(value) && t.buyerEmailWrong,
  };
  const save = () => {
    const buyer = {};
    let wrong = null;
    for (const { id, input, problem } of fields) {
      const value = input.value.trim();
      const bad = wrongWith[id]?.(value);
      fill(problem, bad || null);
      input.setAttribute('aria-invalid', String(Boolean(bad)));
      if (bad) wrong ??= input;
      if (value) buyer[id] = id === 'taxCode' ? value.replace(/\s/g, '') : value;
    }
    if (wrong) { wrong.focus(); return; }
    const any = Object.keys(buyer).length > 0;
    app.change({ buyer: any ? buyer : null, invoice: any });
    box.close();
    saved();
  };
  fill(box.body, h('form', { class: 'stack', novalidate: true, onsubmit: (e) => { e.preventDefault(); save(); } }, h('p', { class: 'muted' }, t.buyerText), fields.map((f) => f.element), h('button', { type: 'submit', hidden: true })));
  fill(box.footer, app.draft.buyer ? button(t.buyerClear, { kind: 'big', onclick: () => { app.change({ buyer: null, invoice: false }); box.close(); saved(); } }) : null, button(t.save, { kind: 'primary big', onclick: save }));
}
