// Sales of the last days for the demo café, through the public API as the cashier of each store and the store manager.
// Started by scripts/demo-seed.sh. Usage: node demo-cafe-history.mjs BASE ISSUER TENANT DAYS
//
// The server dates every shift with its own today, and the receipt number, the stock and the ledger follow the shift. Only
// the time of a sale comes from the till. So there is one shift for every past day and store, all with today's business
// date, and the sales in it have the time of that past day, as from a till that was offline until now. Prices, VAT and the
// backtest of a promotion go by that time. The server marks such a shift to be looked at, because nothing can be sold before
// a shift is opened. That is right, so the mark is not avoided: each shift is reviewed with the manager's account, and the review says why.
//
// Sales are priced by the modules of the till itself, so the server finds nothing to correct.
import assert from 'node:assert/strict';
import { modifiersOf } from '../../astra-apps/pos/src/main/resources/META-INF/resources/pos/cart.js';
import { price } from '../../astra-apps/pos/src/main/resources/META-INF/resources/pos/pricing.js';
import { returnOf, saleOf, withPayments } from '../../astra-apps/pos/src/main/resources/META-INF/resources/pos/receipts.js';
import { receiptNumber, shopTime, uuidV7 } from '../../astra-apps/pos/src/main/resources/META-INF/resources/pos/values.js';

const [BASE, ISSUER, TENANT, DAYS] = process.argv.slice(2);
const PASSWORD = process.env.DEMO_PASSWORD ?? 'Astra@123';   // of the demo users in deploy/keycloak/realm
const ZONE = 'Asia/Ho_Chi_Minh';
const AHEAD = 7 * 3600_000;   // of ZONE, which has no summer time
const DAY = 86_400_000;
const OPENING_CASH = 1_000_000;
const MANAGER = 'vy';
// A tool shows only its first 200 characters.
const REVIEW = 'Dữ liệu demo: giờ bán rải ra những ngày đã qua, còn ca mở và đóng vào ngày nạp dữ liệu. / Demo data: the sales lie in past days, but the shift was opened and closed on the day of the seed.';
/** Sales on a weekday; a weekend day has more. */
const REGISTERS = [{ name: 'K1', store: 'CAFE1', cashier: 'bao', sales: 38, seed: 11 }, { name: 'K2', store: 'CAFE2', cashier: 'tam', sales: 26, seed: 23 }];
/** How busy each hour is, from 7:00 to 21:59. */
const HOURS = [7, 9, 7, 4, 3, 4, 4, 3, 5, 6, 5, 3, 3, 3, 2];
/** How often each item is chosen; what is not named here counts 2. */
const LIKED = { DEN: 7, LATTE: 9, NAU: 8, BACXIU: 8, TRADAO: 7, TRASUA: 6, NUOC: 4, CROISSANT: 4, BIA: 1 };

/* ---------- the server ---------- */

const tokens = new Map();
async function token(user) {
  const held = tokens.get(user);
  if (held && Date.now() < held.until) return held.token;
  const res = await fetch(`${ISSUER}/protocol/openid-connect/token`, { method: 'POST', body: new URLSearchParams({ grant_type: 'password', client_id: 'astra-dev-cli', scope: 'openid', username: user, password: PASSWORD }) });
  if (!res.ok) throw new Error(`cannot sign in as ${user}: HTTP ${res.status}`);
  const { access_token: fresh, expires_in: seconds } = await res.json();
  tokens.set(user, { token: fresh, until: Date.now() + (seconds - 20) * 1000 });
  return fresh;
}

/** One request. 503 means that somebody else holds what it needs; every request here can be repeated then. */
async function call(user, method, path, body, { headers, accept = [] } = {}) {
  for (let attempt = 1; ; attempt++) {
    const res = await fetch(BASE + path, { method, headers: { Authorization: `Bearer ${await token(user)}`, 'X-Astra-Tenant': TENANT, ...(body ? { 'Content-Type': 'application/json' } : {}), ...headers },
      body: body && JSON.stringify(body) });
    if (res.status === 503 && attempt < 10) {
      await res.text();
      await new Promise((resolve) => { setTimeout(resolve, 200 * attempt); });
      continue;
    }
    if (res.ok || accept.includes(res.status)) return res.json();
    throw new Error(`${method} ${path} as ${user}: HTTP ${res.status} ${await res.text()}`);
  }
}

/* ---------- what the customers want ---------- */

/** The same numbers in every run (mulberry32), so that two seeds have the same sales. */
function randomFrom(seed) {
  let a = seed;
  return () => {
    a = (a + 0x6d2b79f5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 2 ** 32;
  };
}

function pick(random, list, weight) {
  let at = random() * list.reduce((sum, e) => sum + weight(e), 0);
  return list.find((e) => (at -= weight(e)) < 0) ?? list.at(-1);
}

function lineOf(random, book, row) {
  const item = pick(random, book.items, (i) => LIKED[i.code] ?? 2);
  const options = [];
  for (const group of modifiersOf(book, item)) {
    if (group.min > 0) options.push(random() < 0.65 ? group.options[0].code : group.options.at(-1).code);
    else if (random() < 0.25) options.push(pick(random, group.options, () => 1).code);
  }
  return { row: `r${row}`, item: item.code, qty: random() < 0.85 ? 1 : 2, options };
}

function paymentOf(random, total) {
  if (random() < 0.4) return { method: 'VietQR', amount: total, confirmed: true };
  const note = pick(random, [1000, 50_000, 100_000, 500_000], () => 1);
  return { method: 'Cash', amount: total, tendered: Math.ceil(total / note) * note };
}

/** The moments of a day's sales in the shop's time, in order. */
function momentsOf(random, midnight, count) {
  const hours = HOURS.map((busy, i) => ({ busy, hour: 7 + i }));
  return Array.from({ length: count }, () => midnight + pick(random, hours, (h) => h.busy).hour * 3600_000 + Math.floor(random() * 3600) * 1000).sort((a, b) => a - b);
}

/* ---------- one shift for each day ---------- */

async function priceBook(cashier) {
  const answer = await call(cashier, 'POST', '/api/doc/PosPriceBook', {}, { accept: [409] });
  const doc = answer.name ? answer : await call(cashier, 'GET', `/api/doc/PosPriceBook/${answer.params.version}`);
  return { ...doc.data.content, version: doc.name };
}

async function sellDay({ name: register, store, cashier, sales }, device, book, midnight, random, sums) {
  const { name: shiftName, data } = await call(cashier, 'POST', '/api/doc/PosShift', { register, device, opening_cash: OPENING_CASH });
  const shift = { name: shiftName, timeZone: ZONE, cashier: { name: cashier } };
  let counter = Number(data.first_counter);
  let cash = 0;
  let receipts = 0;
  const head = (at) => ({ id: uuidV7(Date.now(), (bytes) => crypto.getRandomValues(bytes)), number: receiptNumber(register, data.business_date, counter++), shift, at });
  const send = (user, body) => (receipts++, call(user, 'POST', '/api/doc/PosSale?submit=true', body, { headers: { 'Idempotency-Key': body.receipt_id } }));

  const weekday = new Date(midnight + AHEAD).getUTCDay();
  const count = Math.round(sales * (weekday === 0 || weekday === 6 ? 1.4 : 1) * (0.9 + random() * 0.2));
  let last;
  for (const at of momentsOf(random, midnight, count)) {
    const lines = Array.from({ length: pick(random, [1, 2, 3], (n) => 4 - n) }, (_, i) => lineOf(random, book, i + 1));
    const priced = price(book, { store, at: shopTime(at, ZONE).slice(0, 19), lines });
    const payment = paymentOf(random, priced.total);
    const { body } = saleOf({ ...head(at), book, lines, priced, payments: [payment] });
    const doc = await send(cashier, body);
    assert.equal(doc.data.price_check, 'OK', `the server prices ${body.receipt_number} differently`);
    if (payment.method === 'Cash') cash += priced.total;
    sums.sales++;
    sums.total += priced.total;
    last = { doc, at };
  }
  // On every third day a customer brings something back at the end, and gets cash.
  if (weekday % 3 === 1) {
    const [line] = last.doc.data.lines;
    const amount = Number(line.unit_price);
    const back = returnOf({ ...head(last.at + 300_000), lines: [{ row: line.row_id, qty: 1 }] }, last.doc);
    await send(MANAGER, withPayments(back, [{ method: 'Cash', amount }], book.currency));
    cash -= amount;
    sums.returns++;
    sums.returned += amount;
  }
  // Now and then the drawer is a little off, less than what a cashier may close with.
  const off = pick(random, [0, -5000, 2000], (n) => (n === 0 ? 6 : 1));
  await call(cashier, 'PUT', `/api/doc/PosShift/${shiftName}`, { counted_cash: OPENING_CASH + cash + off });
  const closed = await call(cashier, 'POST', `/api/doc/PosShift/${shiftName}/submit`);
  assert.deepEqual([Number(closed.data.cash_difference), Number(closed.data.sales_count), Number(closed.data.drafts), Number(closed.data.stock_open)], [off, count, 0, 0], `shift ${shiftName} does not add up`);
  assert.deepEqual([closed.data.needs_review, Number(closed.data.times_to_check), Number(closed.data.prices_to_check)], [true, receipts, 0], `shift ${shiftName} is marked for another reason than its times`);
  await call(MANAGER, 'POST', '/api/doc/PosShiftReview?submit=true', { shift: shiftName, note: REVIEW });
  sums.shifts++;
}

/** Binds the register to a made-up device while it sells, and leaves it free for the first real one. */
async function sellAll(register, days) {
  const device = `demo-history-${register.name}`;
  const bind = async (to) => {
    const { version } = await call(MANAGER, 'GET', `/api/doc/PosRegister/${register.name}`);
    await call(MANAGER, 'PUT', `/api/doc/PosRegister/${register.name}`, { device: to }, { headers: { 'If-Match': `"${version}"` } });
  };
  await bind(device);
  const book = await priceBook(register.cashier);
  const random = randomFrom(register.seed);
  const today = Math.floor((Date.now() + AHEAD) / DAY) * DAY - AHEAD;
  const sums = { shifts: 0, sales: 0, total: 0, returns: 0, returned: 0 };
  for (let ago = days; ago >= 1; ago--) await sellDay(register, device, book, today - ago * DAY, random, sums);
  await bind(null);
  return sums;
}

const days = Number(DAYS);
if (!Number.isInteger(days) || days < 1 || days > 60) throw new Error(`the number of days must be from 1 to 60, not ${DAYS}`);
const sums = await Promise.all(REGISTERS.map((register) => sellAll(register, days)));
sums.forEach((s, i) => console.log(`  ${REGISTERS[i].store}: ${s.shifts} shifts with ${s.sales} sales for ${s.total.toLocaleString('en')} VND, and ${s.returns} returns for ${s.returned.toLocaleString('en')} VND`));
