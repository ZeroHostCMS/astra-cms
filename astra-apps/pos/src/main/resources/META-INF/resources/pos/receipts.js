// A receipt in its two forms: the request that the server gets, and what the screen shows and prints.
import { fromServer, shopTime, toServer } from './values.js';
import { TillError } from './errors.js';

const titleOf = (list, code) => list?.find((e) => e.code === code)?.title ?? code;

function optionTitle(book, option) {
  for (const group of book?.modifiers ?? []) {
    const found = group.options?.find((o) => o.code === option);
    if (found) return found.title;
  }
  return option;
}

const promotionTitle = (book, name) => (name ? book?.promotions?.find((p) => p.name === name)?.title ?? name : null);

/**
 * Refuses what the server would refuse, while the customer is still there. The codes and sentences are the server's.
 * @param {{takesCash: boolean, takesVietqr: boolean}} shift
 */
export function checkPayments(payments, total, shift, language) {
  const refuse = (code, params) => { throw new TillError(code, params, language); };
  let paid = 0;
  payments.forEach((p, i) => {
    const at = (field) => ({ field: `payments[${i}].${field}` });
    if (!(p.method === 'Cash' ? shift.takesCash : p.method === 'VietQR' && shift.takesVietqr)) refuse('pos.payment.method-not-taken', { ...at('method'), method: p.method });
    if (!Number.isSafeInteger(p.amount) || p.amount <= 0) refuse('pos.payment.amount-invalid', at('amount'));
    const tendered = p.tendered ?? null;
    if (tendered !== null && p.method !== 'Cash') refuse('pos.payment.change-only-from-cash', at('tendered'));
    if (tendered !== null && !(Number.isSafeInteger(tendered) && tendered >= p.amount)) refuse('pos.payment.tendered-too-little', { ...at('tendered'), amount: p.amount });
    if (p.method === 'VietQR' && p.confirmed !== true) refuse('pos.payment.not-confirmed', at('confirmed'));
    paid += p.amount;
  });
  if (paid !== total) refuse('pos.payment.total-differs', { field: 'payments', paid, total });
}

function payment(p, currency) {
  const out = { method: p.method, amount: toServer(p.amount, currency) };
  if (p.method === 'VietQR') out.confirmed = p.confirmed === true;
  else if (p.tendered !== undefined && p.tendered !== null) out.tendered = toServer(p.tendered, currency);
  return out;
}

const shownPayment = (p) => ({ method: p.method, amount: p.amount, ...(p.method === 'VietQR' ? { confirmed: true } : { tendered: p.tendered ?? p.amount }),
  change: p.method === 'VietQR' ? 0 : (p.tendered ?? p.amount) - p.amount });

const BUYER = { name: 'buyer_name', taxCode: 'buyer_tax_code', address: 'buyer_address', email: 'buyer_email' };

/** What a sale and a return have in common. */
function head({ id, number, shift, at, offset }) {
  const body = { receipt_id: id, receipt_number: number, shift: shift.name, device_time: shopTime(at, shift.timeZone) };
  if (offset !== undefined && offset !== null) body.clock_offset = offset;
  return body;
}

/**
 * @param {Object} sale
 * @param {string} sale.id
 * @param {string} sale.number
 * @param {Object} sale.shift      the open shift as the device keeps it
 * @param {number} sale.at         when the cart was priced; the server prices it at the same moment
 * @param {number} [sale.offset]
 * @param {Object} sale.book
 * @param {Object[]} sale.lines    CartLine
 * @param {Object} sale.priced
 * @param {Object[]} sale.payments
 * @param {Object} [sale.buyer]
 * @returns {{body: Object, receipt: Object}}
 */
export function saleOf(sale) {
  const { shift, book, priced } = sale;
  const money = (amount) => toServer(amount, book.currency);
  const body = { ...head(sale), price_book: book.version,
    lines: sale.lines.map((line, i) => {
      const p = priced.lines[i];
      const out = { item: line.item, quantity: line.qty, unit_price: money(p.unitPrice), discount: money(p.discount), net: money(p.net) };
      if (line.options.length) out.options = line.options.join(',');
      if (p.promotion) out.promotion = p.promotion;
      // Without a rate there is no VAT on the receipt. A rate of 0 says something else.
      if (p.taxRate !== null && p.taxRate !== undefined) Object.assign(out, { tax_rate: Number(p.taxRate), tax: money(p.tax) });
      return out;
    }),
    total: money(priced.total),
    payments: sale.payments.map((p) => payment(p, book.currency)) };
  for (const [name, field] of Object.entries(BUYER)) if (sale.buyer?.[name]?.trim()) body[field] = sale.buyer[name].trim();
  const receipt = { id: sale.id, printedNumber: sale.number, kind: 'Sale', time: body.device_time, cashier: shift.cashier.name, late: false, original: null,
    lines: sale.lines.map((line, i) => {
      const p = priced.lines[i];
      return { row: line.row, item: line.item, qty: line.qty, options: [...line.options], title: titleOf(book.items, line.item),
        optionTitles: line.options.map((o) => optionTitle(book, o)), unitPrice: p.unitPrice, discount: p.discount, net: p.net,
        promotionTitle: promotionTitle(book, p.promotion), taxRate: p.taxRate ?? null, tax: p.tax };
    }),
    total: priced.total, discount: priced.discount, tax: priced.tax, payments: sale.payments.map(shownPayment), invoice: null };
  return { body, receipt };
}

/** The request for a return, without payments: what the server gives back is only known from its answer. */
export function returnOf(back, original) {
  return { ...head(back), kind: 'Return', original: original.name,
    lines: back.lines.map(({ row, qty, restock }) => {
      const line = original.data.lines.find((l) => l.row_id === row);
      return { item: line?.item ?? '', original_line: row, quantity: qty, ...(restock === undefined ? {} : { restock }) };
    }), payments: [] };
}

export const withPayments = (body, payments, currency) => ({ ...body, payments: payments.map((p) => payment({ ...p, tendered: undefined }, currency)) });

const blank = (value) => value === undefined || value === null || value === '';
const optionsOf = (text) => (blank(text) ? [] : String(text).split(',').map((o) => o.trim()).filter(Boolean));

function sameValue(field, mine, theirs) {
  if (Array.isArray(mine)) return mine.length === (theirs ?? []).length && mine.every((row, i) => sameFields(row, theirs[i]));
  if (field === 'options') return optionsOf(mine).sort().join() === optionsOf(theirs).sort().join();
  if (field === 'device_time') return Date.parse(mine) === Date.parse(theirs);
  if (blank(mine) || blank(theirs)) return blank(mine) && blank(theirs);
  return typeof mine === 'number' ? mine === Number(theirs) : mine === theirs;
}

const sameFields = (mine, theirs) => Object.entries(mine).every(([field, value]) => sameValue(field, value, theirs[field]));

/**
 * Whether the server's document says what the device wrote in its request. Only what the request says is looked at: the server
 * adds more. A late receipt gets another number, and keeps the printed one.
 */
export function sameContent({ receipt_id: _, receipt_number: number, late: __, ...body }, data) {
  return sameFields({ kind: 'Sale', printed_number: number, ...body }, data);
}

/**
 * A document of the server as a receipt.
 * @param {{currency: string, timeZone: string, book: ?Object, people: Object}} shop   people: names by user id, which the server does not know
 * @param {?string} [originalNumber]   the printed number of the receipt that a return gives back
 */
export function receiptFrom(doc, { currency, timeZone, book, people }, originalNumber = null) {
  const data = doc.data;
  const money = (amount) => fromServer(amount, currency);
  const cashier = data.cashier ?? doc.owner;
  return { id: doc.name, printedNumber: data.printed_number ?? data.receipt_number, kind: data.kind === 'Return' ? 'Return' : 'Sale',
    time: shopTime(Date.parse(data.device_time), timeZone), cashier: people[cashier] ?? cashier, late: data.late === true,
    original: data.kind === 'Return' ? { id: data.original, printedNumber: originalNumber } : null,
    lines: (data.lines ?? []).map((l) => {
      const options = optionsOf(l.options);
      return { row: l.row_id, item: l.item, qty: Number(l.quantity), options, title: titleOf(book?.items, l.item), optionTitles: options.map((o) => optionTitle(book, o)),
        unitPrice: money(l.unit_price), discount: money(l.discount), net: money(l.net), promotionTitle: promotionTitle(book, l.promotion),
        taxRate: l.tax_rate === null || l.tax_rate === undefined || l.tax_rate === '' ? null : String(l.tax_rate), tax: money(l.tax) };
    }),
    total: money(data.total), discount: money(data.discount), tax: money(data.tax),
    payments: (data.payments ?? []).map((p) => shownPayment({ method: p.method, amount: money(p.amount), tendered: p.tendered === null || p.tendered === undefined ? undefined : money(p.tendered) })),
    invoice: null };
}
