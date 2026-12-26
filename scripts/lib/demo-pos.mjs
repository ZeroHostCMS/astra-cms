// The café demo: a day at the till of the store CAFE1, then a promotion that is proposed with the account of an
// AI agent and approved with that of a person. No model runs, and Enter only continues: the script does both.
// Started by scripts/demo-pos.sh. The till is the real page in a browser; what an agent or an approver does goes to the
// server directly, with the token of that user. Every step checks its figures on the server and ends the demo when one is wrong.
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import path from 'node:path';
import { createInterface } from 'node:readline/promises';
import { uuidV7 } from '../../astra-apps/pos/src/main/resources/META-INF/resources/pos/values.js';
import { LOOK, tillAt, WATER } from './till-page.mjs';

const { chromium } = createRequire(path.join(process.env.PLAYWRIGHT_DIR, 'here.js'))('playwright-core');
const BASE = process.argv[2].replace(/\/$/, '');
const TENANT = 'demo-cafe';
const REGISTER = 'K1';
const [CASHIER, MANAGER, ACCOUNTANT, AGENT] = ['bao', 'vy', 'nga', 'cafebot'];
const COMPANY = { taxCode: '0000000009', name: 'Công ty Khách Demo (không có thật)', address: '2 Đường Demo, TP. Hồ Chí Minh' };
const SANDBOX = 'http://partner-sandbox:8090';   // the stand-in for the invoice service, inside the k3d cluster
const OPENING_CASH = 500_000;
const LARGE_LATTE = 55_000;
const TEA = { item: 'TRADAO', size: 'M', price: 45_000, percent: 20 };
const REDUCED = TEA.price * (100 - TEA.percent) / 100;

const { issuer } = await (await fetch(`${BASE}/api/iam/config`)).json();
const { token, api, tap, choose, selling, signIn, signOut, sell, sentAll, stored } = tillAt({ base: BASE, issuer, tenant: TENANT });

/* ---------- telling and waiting ---------- */

const vnd = (amount) => `${amount.toLocaleString('en')} VND`;
const ok = (what) => console.log(`  \x1b[1;32mok\x1b[0m  ${what}`);
const keys = process.env.PAUSE === '0' || !process.stdin.isTTY ? null : createInterface({ input: process.stdin, output: process.stdout });
const wait = (what = 'Enter') => (keys ? keys.question(`\x1b[2m  [${what}]\x1b[0m `) : null);
let step = 0;
async function title(what) {
  if (step) await wait();
  console.log(`\n\x1b[1;35m━━━ Café ${++step} · ${what} ━━━\x1b[0m`);
}

/* ---------- the server ---------- */

const salesOf = (shift) => api(MANAGER, 'GET', `/api/doc/PosSale?shift=${shift}&docstatus=1&limit=200`);
const openShifts = () => api(MANAGER, 'GET', `/api/doc/PosShift?open_register=${REGISTER}&limit=1`);
const promotion = (name) => api(MANAGER, 'GET', `/api/doc/PosPromotion/${name}`);

const invoiceOf = async (receipt) => (await api(ACCOUNTANT, 'GET', `/api/doc/PosInvoice/${receipt}`)).data;

/**
 * Whether receipts get invoices here. The demo sells under an invented name, so it does not start where that could reach
 * anything but the stand-in. A pin lets a release that is retired serve as well, and the accountant cannot read pins, so
 * every approved release counts that was not rolled back.
 */
async function invoiceProvider() {
  const approved = await api(ACCOUNTANT, 'GET', '/api/doc/AppRelease?slot=einvoice.retail&docstatus=1&limit=200');
  if (approved.length >= 200) throw new Error(`${TENANT} has too many releases of invoice plugins to look at each one, so nothing was done`);
  for (const { name } of approved.filter((r) => r.data.stage !== 'Rolled back')) {
    const { data } = await api(ACCOUNTANT, 'GET', `/api/doc/AppRelease/${name}`);
    const reach = data.self_test?.match(/network \[([^\]]*)\]/)?.[1].split(', ') ?? [];
    if (!reach.length || reach.some((origin) => origin !== SANDBOX)) throw new Error(`The invoice plugin of ${TENANT} (${name}) may reach ${reach.join(', ') || 'an unknown address'} and not only the stand-in ${SANDBOX}. The demo would send it invented sales, so nothing was done`);
  }
  return approved.some((r) => ['Live', 'Canary'].includes(r.data.stage));
}

/** The invoice of a receipt, once it is issued. A few seconds as a rule; the job may have others to do first. */
async function issued(receipt) {
  for (let i = 0; i < 120; i++) {
    const invoice = await invoiceOf(receipt);
    if (invoice.status === 'Issued (test)') {
      assert.deepEqual([invoice.environment, invoice.to_check ?? false, !!invoice.number], ['Test', false, true]);
      return invoice;
    }
    assert.ok(['Pending', 'Issuing'].includes(invoice.status), `the invoice of ${receipt} is ${invoice.status}: ${invoice.reason}`);
    await new Promise((resolve) => setTimeout(resolve, 1_000));
  }
  throw new Error(`the invoice of ${receipt} was not issued within two minutes: ${JSON.stringify(await invoiceOf(receipt))}`);
}

/** The answer to a request that has to be refused. */
async function refused(user, method, url, body) {
  const res = await fetch(BASE + url, { method, body: body && JSON.stringify(body), headers: { Authorization: `Bearer ${await token(user)}`, 'X-Astra-Tenant': TENANT, ...(body ? { 'Content-Type': 'application/json' } : {}) } });
  return { status: res.status, code: (await res.json()).code };
}

async function tool(user, name, args) {
  const { result, error } = await api(user, 'POST', '/mcp', { body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name, arguments: args } }) });
  assert.ok(result && !result.isError, `${name} as ${user}: ${JSON.stringify(error ?? result)}`);
  return result.structuredContent;
}

async function bind(device) {
  const { version, data } = await api(MANAGER, 'GET', `/api/doc/PosRegister/${REGISTER}`);
  if ((data.device ?? null) !== device) await api(MANAGER, 'PUT', `/api/doc/PosRegister/${REGISTER}`, { headers: { 'If-Match': `"${version}"` }, body: JSON.stringify({ device }) });
}

/* ---------- the till ---------- */

async function change(page, user) {
  await signOut(page);
  await page.locator('.screen-signIn .btn.primary').click();
  await signIn(page, user);
}

async function openShift(page) {
  await page.waitForSelector('#opening-cash');
  await page.fill('#opening-cash', String(OPENING_CASH));
  await page.waitForTimeout(LOOK);
  await page.locator('.screen-open .btn.primary').click();
  await selling(page);
  const [shift] = await openShifts();
  assert.equal(Number(shift.data.opening_cash), OPENING_CASH);
  return shift.name;
}

/** Counts what should be there and closes. */
async function closeShift(page, shift, cash) {
  await page.goto(`${BASE}/pos/#/close`);
  await tap(page, 'start');
  await page.fill('#counted', String(OPENING_CASH + cash));
  await tap(page, 'save-count');
  await tap(page, 'close-now');
  await page.waitForSelector('.screen-closed .done-title');
  const { docstatus, data } = await api(MANAGER, 'GET', `/api/doc/PosShift/${shift}`);
  assert.equal(docstatus, 1);
  assert.deepEqual([Number(data.expected_cash), Number(data.cash_difference), Number(data.drafts)], [OPENING_CASH + cash, 0, 0]);
  assert.deepEqual([data.needs_review, Number(data.stock_open), Number(data.prices_to_check), Number(data.times_to_check)], [false, 0, 0, 0], 'the shift is marked to be looked at');
  return data;
}

/** The sale as the server has it, once, for this total, and with the price that the server calculates too. */
async function checkSale(shift, { id, total }) {
  const found = (await salesOf(shift)).filter((s) => s.name === id);
  assert.equal(found.length, 1, `the server has the receipt ${found.length} times`);
  assert.deepEqual([Number(found[0].data.total), found[0].data.price_check], [total, 'OK']);
  return found[0].data;
}

/** The till asks for the menu when it starts; an open one does so every quarter of an hour. */
async function restart(page) {
  await page.goto(`${BASE}/pos/`);
  await page.reload();
  await selling(page);
  await page.waitForTimeout(3_000);
}

/* ---------- the demo ---------- */

async function demo(page, context, left) {
  await title('The manager sets up the till, the cashier opens a shift');
  await page.goto(`${BASE}/pos/`);
  await page.locator('.screen-signIn .btn.primary').click();
  await signIn(page, MANAGER);
  await choose(page, 'Quầy 1');
  left.bound = true;
  await page.waitForSelector('#opening-cash');
  await change(page, CASHIER);
  const shift = await openShift(page);
  ok(`${MANAGER} bound this browser to register ${REGISTER}; ${CASHIER} opened shift ${shift} with ${vnd(OPENING_CASH)}`);

  await title('Two sales: cash and VietQR');
  const latte = await sell(page, { item: 'LATTE', size: 'L', total: LARGE_LATTE });
  const water = await sell(page, { pieces: 2, total: 2 * WATER, method: 'VietQR' });
  await sentAll(page);
  for (const sale of [latte, water]) await checkSale(shift, sale);
  ok(`${latte.number} for ${vnd(latte.total)} in cash, ${water.number} for ${vnd(water.total)} by VietQR (a fake account; the cashier says the money came)`);

  await title('The connection is gone, and the café goes on selling');
  await page.waitForFunction(async () => navigator.serviceWorker.controller && (await caches.keys()).some((k) => k.startsWith('astra-pos-files-')));
  await context.setOffline(true);
  const offline = [await sell(page), await sell(page, { item: 'LATTE', size: 'L', total: LARGE_LATTE })];
  assert.deepEqual([(await stored(page)).outbox.length, (await salesOf(shift)).length], [2, 2]);
  ok('2 receipts wait on the device, and the server still has 2');
  await wait('Enter: connect again');
  await context.setOffline(false);
  await sentAll(page);
  for (const sale of offline) await checkSale(shift, sale);
  assert.equal((await salesOf(shift)).length, 4);
  ok('connected again: the server has 4 receipts, each one once');

  await title('A company buys and wants an electronic invoice');
  const order = await sell(page, { pieces: 3, total: 3 * WATER, buyer: COMPANY });
  await sentAll(page);
  const sold = await checkSale(shift, order);
  ok(`${order.number}: 3 bottles for ${vnd(order.total)}; the cashier entered ${COMPANY.name}, tax code ${COMPANY.taxCode}`);
  let invoice;
  if (invoices) {
    console.log('  The invoice service is a stand-in (partner-sandbox) and not SePay. The invoice is a test and counts for nothing.');
    invoice = await issued(order.id);
    assert.deepEqual([invoice.kind, invoice.buyer_name, invoice.buyer_tax_code], ['Sale', COMPANY.name, COMPANY.taxCode]);
    ok(`test invoice ${invoice.series} number ${invoice.number}, made in the background after the sale`);
  } else {
    console.log('  Left out: the invoice. No plugin for invoices is released here; the seed releases one on the k3d cluster, which has a stand-in for the service.');
    const { status } = await invoiceOf(order.id);
    assert.ok(['Pending', 'Pending (no provider)'].includes(status), `the invoice of ${order.id} is ${status}`);
    ok('the receipt has its PosInvoice, which waits for a provider');
  }

  await title('The company brings a bottle back');
  const own = await refused(CASHIER, 'POST', '/api/doc/PosSale', { kind: 'Return', original: order.id, shift, receipt_id: uuidV7(Date.now(), (bytes) => crypto.getRandomValues(bytes)), receipt_number: order.number.replace(/\d+$/, '9999'),
    device_time: new Date().toISOString(), lines: [{ item: sold.lines[0].item, original_line: sold.lines[0].row_id, quantity: 1 }], payments: [] });
  assert.deepEqual(own, { status: 403, code: 'pos.return.not-allowed' });
  ok(`${CASHIER} may not take goods back (403 ${own.code})`);
  await change(page, MANAGER);
  await page.goto(`${BASE}/pos/#/receipt/${order.id}`);
  await tap(page, 'take-back');
  await page.waitForSelector('.return-lines');
  await page.waitForTimeout(LOOK);
  await page.locator('.return-lines .stepper button').last().click();
  await tap(page, 'm-Cash');
  await tap(page, 'refund');
  await page.waitForTimeout(LOOK);
  await page.locator('dialog[open] .dialog-footer .btn.primary, dialog[open] .dialog-footer .btn.danger').last().click();
  await page.waitForFunction(() => document.querySelector('.done-title'));
  const [back, ...more] = (await salesOf(shift)).filter((s) => s.data.kind === 'Return');
  assert.deepEqual([more.length, back.data.original, Number(back.data.total)], [0, order.id, WATER]);
  ok(`${MANAGER} gave ${vnd(WATER)} back for ${order.number}`);
  if (invoices) {
    const correction = await issued(back.name);
    assert.deepEqual([correction.kind, correction.original, correction.series], ['Return', order.id, invoice.series]);
    assert.notEqual(correction.number, invoice.number, 'the return has the invoice of the sale');
    assert.equal((await issued(order.id)).number, invoice.number, 'the invoice of the sale changed');
    ok(`the return has a test invoice of its own, number ${correction.number}, which corrects number ${invoice.number}`);
  }

  await title('Counting the drawer and closing the shift');
  const cash = 2 * LARGE_LATTE + (1 + 3 - 1) * WATER;
  const closed = await closeShift(page, shift, cash);
  assert.deepEqual(['sales_count', 'sales_total', 'returns_total', 'vietqr_total'].map((f) => Number(closed[f])), [5, 2 * LARGE_LATTE + 6 * WATER, WATER, 2 * WATER]);
  ok(`5 sales for ${vnd(Number(closed.sales_total))}, ${vnd(WATER)} given back, ${vnd(OPENING_CASH + cash)} in the drawer, difference 0`);

  await title('A promotion is proposed with the account of an AI agent');
  console.log(`  The proposal is a fixed tool call with the token of ${AGENT}; no model runs in this demo.`);
  const today = new Date(Date.now() + 7 * 3600_000).toISOString().slice(0, 10);   // in Vietnam
  const proposal = await tool(AGENT, 'pos_promotion_propose', { days: 30, draft: { title: `Trà đào giảm ${TEA.percent}%`, kind: 'PercentOff', percent: TEA.percent, applies_to: [{ item: TEA.item }], start_date: today } });
  left.promotion = proposal.promotion;
  const { backtest } = proposal;
  const [before, after] = ['before', 'with_offer'].map((k) => Number(backtest.revenue_vat_included[k]));
  assert.ok(backtest.receipts_affected.count > 0 && after < before, `the backtest found nothing to calculate with: ${JSON.stringify(backtest)}`);
  const draft = await promotion(proposal.promotion);
  assert.deepEqual([draft.docstatus, draft.data.proposed_by_agent], [0, true]);
  ok(`${AGENT} drafted ${proposal.promotion}: ${TEA.percent}% off peach tea. In the seeded sales it would have changed ${backtest.receipts_affected.count} of ${backtest.sales_repriced} receipts and the revenue by ${vnd(after - before)}`);
  const no = await refused(AGENT, 'POST', `/api/doc/PosPromotion/${proposal.promotion}/submit`);
  assert.deepEqual(no, { status: 403, code: 'permission.submit' }, 'an agent must not approve a promotion');
  assert.equal((await promotion(proposal.promotion)).docstatus, 0);
  ok(`the server refuses the approval with the account of ${AGENT} (403 ${no.code})`);

  await title('It is approved with the account of the manager, and the till applies it');
  await wait(`Enter: the script approves ${proposal.promotion} as ${MANAGER}`);
  await api(MANAGER, 'POST', `/api/doc/PosPromotion/${proposal.promotion}/submit`);
  assert.equal((await promotion(proposal.promotion)).docstatus, 1);
  ok(`the server accepts the approval of ${proposal.promotion} with the account of ${MANAGER}`);
  await page.goto(`${BASE}/pos/`);
  await page.reload();
  await page.waitForSelector('#opening-cash');
  await change(page, CASHIER);
  const second = await openShift(page);
  const cheaper = await sell(page, { item: TEA.item, size: TEA.size, total: REDUCED });
  await sentAll(page);
  const { lines: [line] } = await checkSale(second, cheaper);
  assert.deepEqual([Number(line.discount), line.promotion], [TEA.price - REDUCED, proposal.promotion]);
  ok(`${cheaper.number}: peach tea for ${vnd(REDUCED)} instead of ${vnd(TEA.price)}`);

  await title('The promotion is stopped with the account of the manager');
  await api(MANAGER, 'POST', `/api/doc/PosPromotion/${proposal.promotion}/cancel`);
  left.promotion = null;
  await restart(page);
  const full = await sell(page, { item: TEA.item, size: TEA.size, total: TEA.price });
  await sentAll(page);
  const { lines: [plain] } = await checkSale(second, full);
  assert.deepEqual([Number(plain.discount), plain.promotion ?? null], [0, null]);
  ok(`${full.number}: peach tea for ${vnd(TEA.price)} again`);
  await closeShift(page, second, REDUCED + TEA.price);
  ok(`${CASHIER} closed shift ${second}`);
}

const invoices = await invoiceProvider();
const [open] = await openShifts();
if (open) throw new Error(`Register ${REGISTER} still has the open shift ${open.name}, perhaps from a demo that was stopped. Close it first: ${BASE}/pos/ as ${MANAGER}, or count and submit the PosShift in ${BASE}/desk/`);
const { data: { device: held } } = await api(MANAGER, 'GET', `/api/doc/PosRegister/${REGISTER}`);
console.log(`This script does what the people of the café would do, with their accounts: ${CASHIER} (cashier), ${MANAGER} (store manager) and ${AGENT} (AI agent). ${ACCOUNTANT} (accountant) only reads the invoices.`);
if (held) console.log(`Register ${REGISTER} is bound to a device, which loses it now. Receipts that still wait on that device are not looked for. Ctrl+C stops here.`);
if (held) await wait(`Enter: take ${REGISTER} from its device`);
await bind(null);
const left = { bound: false, promotion: null };
const browser = await chromium.launch({ executablePath: process.env.CHROME || undefined, headless: process.env.HEADED !== '1' });
try {
  const context = await browser.newContext({ locale: 'en-US', viewport: { width: 1280, height: 850 } });
  context.setDefaultTimeout(20_000);
  const page = await context.newPage();
  try {
    await demo(page, context, left);
  } catch (error) {
    const picture = path.join(process.env.TMPDIR ?? '/tmp', 'demo-pos.png');
    await page.screenshot({ path: picture }).then(() => console.error(`the till when it failed: ${picture}`), () => { });
    throw error;
  }
  console.log('\nThe café demo is done; every figure was right.');
} finally {
  keys?.close();
  await browser.close();
  // Nothing of a demo that failed may stay in force. Its open shift stays, because only a person can say what is in the drawer.
  if (left.promotion) {
    const { docstatus } = await promotion(left.promotion);
    if (docstatus === 1) await api(MANAGER, 'POST', `/api/doc/PosPromotion/${left.promotion}/cancel`);
  }
  if (left.bound && !(await openShifts()).length) await bind(null);
}
