// Paper: an 80 mm receipt for the customer and a ticket for the bar, printed by the browser. The page is made as long as
// its content, so that a roll printer does not feed a whole sheet.

import { callNumber, realInvoice, taxByRate } from './cart.js';
import { amount, dateTime, fill, h, money, percent } from './ui.js';

const row = (left, right, kind) => h('div', { class: 'p-row' + (kind ? ' ' + kind : '') }, h('span', null, left), h('span', null, right));

export function receiptPaper({ t, state }, r) {
  const { company, store } = state;
  const isReturn = r.kind === 'Return';
  const gross = r.total + r.discount;
  const invoice = realInvoice(r);   // of any other the paper says nothing: the customer could take it for a real one
  return h('article', { class: 'paper' },
    h('header', null,
      company ? h('strong', null, company.legalName) : null,
      company?.taxCode ? h('div', null, `${t.paperTaxCode}: ${company.taxCode}`) : null,
      store ? h('div', null, store.title) : null,
      store?.address || company?.address ? h('div', null, store?.address || company.address) : null),
    h('h2', null, isReturn ? t.paperReturn : t.paperSale),
    row(t.paperNumber, r.printedNumber),
    isReturn && r.original?.printedNumber ? row(t.paperOriginal, r.original.printedNumber) : null,
    row(t.paperTime, dateTime(r.time)),
    row(t.paperCashier, r.cashier),
    h('hr'),
    r.lines.map((line) => h('div', { class: 'p-line' },
      h('div', { class: 'p-title' }, line.title),
      line.optionTitles.length ? h('div', { class: 'p-options' }, line.optionTitles.join(', ')) : null,
      row(`${line.qty} × ${amount(line.unitPrice)}`, amount(line.unitPrice * line.qty)),
      line.discount ? row(line.promotionTitle ?? t.discountDefault, '−' + amount(line.discount)) : null)),
    h('hr'),
    r.discount ? [row(t.paperSum, amount(gross)), row(t.discount, '−' + amount(r.discount))] : null,
    row(isReturn ? t.paperReturned : t.paperTotal, money(r.total), 'p-total'),
    taxByRate(r.lines).map(({ rate, tax }) => row(t.paperTax(percent(rate)), amount(tax))),
    h('hr'),
    r.payments.map((p) => [
      row(p.method === 'Cash' ? t.cash : t.vietqr, amount(p.amount)),
      p.method === 'Cash' && p.tendered > p.amount ? [row(t.paperTendered, amount(p.tendered)), row(t.paperChange, amount(p.change))] : null]),
    invoice ? [h('hr'), row(t.invoice, invoice.number), invoice.lookup ? row(t.invoiceLookup, invoice.lookup) : null] : null,
    h('footer', null,
      r.sync === 'sent' ? null : h('div', null, t.paperUnsent),
      h('div', null, t.paperNoInvoice),
      h('div', null, t.paperThanks)));
}

/** What to make, for whom, and no prices. */
export function ticketPaper({ t, state }, r) {
  return h('article', { class: 'paper ticket' },
    h('h2', null, t.paperTicket),
    h('div', { class: 'p-call' }, callNumber(r.printedNumber)),
    row(dateTime(r.time), state.register?.title ?? ''),
    h('hr'),
    r.lines.map((line) => h('div', { class: 'p-order' }, h('strong', null, line.qty + ' ×'), h('div', null, h('strong', null, line.title), line.optionTitles.map((o) => h('div', null, '+ ' + o))))),
    h('hr'),
    h('div', { class: 'p-small' }, r.printedNumber));
}

export function printPaper(paper) {
  const area = document.getElementById('paper');
  fill(area, paper);
  const millimetres = Math.ceil(paper.getBoundingClientRect().height * 25.4 / 96) + 4;
  let size = document.getElementById('paper-size');
  if (!size) {
    size = h('style', { id: 'paper-size' });
    document.head.append(size);
  }
  size.textContent = `@page { size: 80mm ${Math.max(60, millimetres)}mm; margin: 0; }`;
  window.print();
}
