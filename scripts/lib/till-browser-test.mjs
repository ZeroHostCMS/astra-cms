// One day at a till, tapped through the real screen as its cashier (yen) and store manager (phuc). Started by
// scripts/till-browser-test.sh, which has the server and Keycloak ready.
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import path from 'node:path';

const { chromium } = createRequire(path.join(process.env.PLAYWRIGHT_DIR, 'here.js'))('playwright-core');
const [BASE, ISSUER] = process.argv.slice(2);
const TENANT = 'saigon-express';
const PASSWORD = process.env.DEMO_PASSWORD ?? 'Astra@123';   // of the demo users in deploy/keycloak/realm
const WATER = 10_000;
const LARGE_LATTE = 55_000;
/** The screen ignores a second tap on one spot for a moment, and a person needs longer to see what has changed. */
const LOOK = 900;

const done = (what) => console.log(`  ok  ${what}`);
const digits = (text) => Number(text.replace(/\D/g, ''));

/* ---------- the server, asked past the till ---------- */

async function token(user) {
  const res = await fetch(`${ISSUER}/protocol/openid-connect/token`, { method: 'POST', body: new URLSearchParams({ grant_type: 'password', client_id: 'astra-dev-cli', scope: 'openid', username: user, password: PASSWORD }) });
  assert.ok(res.ok, `no token for ${user}`);
  return (await res.json()).access_token;
}

async function api(user, method, url, { body, headers } = {}) {
  const res = await fetch(BASE + url, { method, body, headers: { Authorization: `Bearer ${await token(user)}`, 'X-Astra-Tenant': TENANT, ...(body ? { 'Content-Type': 'application/json' } : {}), ...headers } });
  assert.ok(res.ok, `${method} ${url}: ${res.status}`);
  return res.json();
}

const onServer = () => api('phuc', 'GET', '/api/doc/PosSale?docstatus=1&limit=200');

/* ---------- the screen ---------- */

async function tap(page, name) {
  await page.waitForTimeout(LOOK);
  await page.locator(`[data-focus="${name}"]:visible:enabled`).first().click();
}

const selling = (page) => page.waitForSelector('.tile');

/** What a manager sees in a shift that somebody else opened: whose it is, and nothing to sell. */
async function shiftOf(page, cashier) {
  await page.waitForFunction((title) => document.querySelector('#main h1')?.textContent === title, `${cashier} has the shift open at this register`);
  assert.notEqual(await page.locator('#header .where span').innerText(), cashier, 'the header names who is signed in');
  assert.equal(await page.locator('.tile').count(), 0, 'only the person who opened a shift sells in it');
}

/** After a closed tab Keycloak still knows somebody, and asks first whether to sign them out. */
async function signIn(page, user, { afterClosedTab = false } = {}) {
  await page.waitForURL((url) => url.href.startsWith(ISSUER));
  await page.waitForSelector('#kc-logout, #username');
  assert.equal(await page.locator('#kc-logout').count(), afterClosedTab ? 1 : 0, 'whether Keycloak asks about the last session');
  if (afterClosedTab) await page.locator('#kc-logout').click();
  await page.waitForSelector('#username');   // which is missing on a form that is tied to the last user
  await page.fill('#username', user);
  await page.fill('#password', PASSWORD);
  await page.locator('#kc-login').click();
  await page.waitForURL((url) => url.href.startsWith(`${BASE}/pos/`));
  await page.waitForFunction(() => !location.search);
  await tap(page, 'me-yes');
}

async function signOut(page) {
  await tap(page, 'menu');
  await page.waitForTimeout(LOOK);
  await page.locator('dialog .menu-row').last().click();
  await page.waitForTimeout(LOOK);
  // It asks first when a shift is open or a sale was not sent.
  const sure = page.locator('dialog[open] .btn.primary, dialog[open] .btn.danger');
  if (await sure.count()) await sure.last().click();
  await page.waitForFunction(() => document.querySelector('#main.screen-signIn'));
}

async function put(page, item, size) {
  await page.waitForTimeout(LOOK);
  await page.locator(`.tile[data-item="${item}"]`).first().click();
  if (!size) return;
  await page.locator(`dialog input[value$="${size}"]`).check({ force: true });
  await page.waitForTimeout(LOOK);
  await page.locator('dialog .dialog-footer .btn.primary').click();
}

async function pay(page, total, method) {
  await tap(page, 'pay');
  assert.equal(digits(await page.locator('.due-amount').innerText()), total);
  await tap(page, `method-${method}`);
  return method === 'VietQR' ? transferText(page) : null;
}

/** The text that the customer's bank puts into the transfer. */
async function transferText(page) {
  await page.waitForSelector('.transfer svg.qr');
  return page.locator('.transfer-text dd').last().innerText();
}

async function finish(page) {
  await tap(page, 'finish');
  await page.waitForFunction(() => location.hash.startsWith('#/receipt/'));
  const id = await page.evaluate(() => decodeURIComponent(location.hash.split('/')[2]));
  const number = (await page.locator('.tags').innerText()).match(/K1-\d{6}-\d{4,}/)[0];
  await tap(page, 'new');
  await selling(page);
  return { id, number };
}

async function sell(page, { item = 'NUOC', size, pieces = 1, total = WATER, method = 'Cash' } = {}) {
  for (let i = 0; i < pieces; i++) await put(page, item, size);
  const text = await pay(page, total, method);
  const receipt = await finish(page);
  if (text) assert.equal(text, receipt.number, 'the transfer names the receipt');
  return { ...receipt, total, method };
}

/** What the device keeps. */
const stored = (page) => page.evaluate(async () => {
  const wait = (request) => new Promise((resolve, reject) => { request.onsuccess = () => resolve(request.result); request.onerror = () => reject(request.error); });
  const db = await wait(indexedDB.open('astra-pos'));
  const all = {};
  for (const name of db.objectStoreNames) all[name] = await wait(db.transaction(name).objectStore(name).getAll());
  db.close();
  return all;
});

async function sentAll(page) {
  for (let i = 0; i < 60; i++) {
    if (!(await stored(page)).outbox.some((r) => r.state === 'waiting')) return;
    await page.waitForTimeout(500);
  }
  throw new Error('receipts are still waiting');
}

/* ---------- the day ---------- */

async function day(browser) {
  const context = await browser.newContext({ locale: 'en-US', timezoneId: 'America/New_York', viewport: { width: 1280, height: 850 } });
  context.setDefaultTimeout(20_000);
  const errors = [];
  context.on('weberror', (e) => errors.push(e.error().message));
  // What the policy of the page keeps from loading is told on the console only.
  context.on('console', (m) => { if (m.type() === 'error' && m.text().includes('Content Security Policy')) errors.push(m.text()); });
  let page = await context.newPage();
  const sales = [];

  try {
    await page.goto(`${BASE}/pos/`);
    await page.locator('.screen-signIn .btn.primary').click();
    await signIn(page, 'phuc');
    await page.locator('.choice').first().click();
    await page.waitForSelector('#opening-cash');
    done('the manager signs in at Keycloak and binds the register');
    await signOut(page);
    await page.locator('.screen-signIn .btn.primary').click();
    await signIn(page, 'yen');
    await page.fill('#opening-cash', '500000');
    await page.waitForTimeout(LOOK);
    await page.locator('.screen-open .btn.primary').click();
    await selling(page);
    const name = await page.locator('#header .where span').innerText();
    done(`the manager signs out, the cashier (${name}) signs in and opens the shift`);

    await page.waitForFunction(async () => navigator.serviceWorker.controller && (await caches.keys()).some((k) => k.startsWith('astra-pos-files-')));
    const access = JSON.parse(await page.evaluate(() => sessionStorage.getItem('astra-pos.session')));
    await context.setOffline(true);
    sales.push(await sell(page, { pieces: 3, total: 3 * WATER }));
    sales.push(await sell(page, { item: 'LATTE', size: 'L', total: LARGE_LATTE }));
    sales.push(await sell(page, { method: 'VietQR' }));
    await page.reload();
    await selling(page);
    sales.push(await sell(page));
    done('four sales without a connection, with a reload in between');

    // The tokens go with the tab, and there is no connection to sign in again. Keycloak still knows the cashier by its cookie,
    // which must not let the next person in as the cashier.
    await page.close();
    page = await context.newPage();
    await page.goto(`${BASE}/pos/`);
    await selling(page);
    assert.equal(await page.locator('#header .where span').innerText(), name, 'the screen names whose shift it is');
    assert.ok(await page.locator('#banner .banner').isVisible(), 'and asks for the sign-in');
    sales.push(await sell(page));
    assert.equal((await stored(page)).outbox.length, sales.length);
    done('the tab is closed without a connection: selling goes on in the open shift');

    await context.setOffline(false);
    await page.waitForTimeout(8_000);
    assert.equal((await onServer()).length, 0);
    await tap(page, 'banner');
    await signIn(page, 'phuc', { afterClosedTab: true });
    await shiftOf(page, name);
    await page.waitForTimeout(8_000);
    assert.equal((await onServer()).length, 0);
    done('nothing is sent while nobody is signed in, nor when somebody else signs in, who is asked for a password');
    await signOut(page);
    await page.locator('.screen-signIn .btn.primary').click();
    await signIn(page, 'yen');
    const unsigned = sales.at(-1);
    const signedOnes = () => sales.filter((s) => s !== unsigned).map((s) => s.id).sort();
    await page.waitForSelector('[data-focus="unsigned-no"]');
    for (let i = 0; i < 60 && (await onServer()).length < signedOnes().length; i++) await page.waitForTimeout(500);
    assert.deepEqual((await onServer()).map((d) => d.name).sort(), signedOnes());
    done('the cashier signs in: their own four sales are sent, and they are asked about the one that nobody signed for');
    await tap(page, 'unsigned-no');
    await page.waitForTimeout(8_000);
    await page.reload();   // which asks for no password
    await selling(page);
    await page.waitForTimeout(8_000);
    assert.deepEqual((await onServer()).map((d) => d.name).sort(), signedOnes());
    await signOut(page);
    await page.locator('.screen-signIn .btn.primary').click();
    await signIn(page, 'phuc');
    await shiftOf(page, name);
    await tap(page, 'status');
    await page.waitForTimeout(LOOK);
    await page.locator('[data-focus^="for-"]').click();
    await page.waitForTimeout(LOOK);
    await page.locator('dialog[open] .dialog-footer .btn.primary').click();
    for (let i = 0; i < 60 && (await onServer()).length < sales.length; i++) await page.waitForTimeout(500);
    const all = await onServer();
    assert.deepEqual(all.map((d) => d.name).sort(), sales.map((s) => s.id).sort());
    const [vouched, plain] = [all.find((d) => d.name === unsigned.id), all.find((d) => d.name === sales[0].id)];
    assert.ok(vouched.data.sent_by && vouched.data.sent_by !== vouched.data.cashier && vouched.data.cashier === plain.data.cashier && !plain.data.sent_by);
    done('they say it is not theirs: it stays on the device until the manager sends it, who is named in it');
    await signOut(page);
    await page.locator('.screen-signIn .btn.primary').click();
    await signIn(page, 'yen');
    await selling(page);
    await page.close();
    page = await context.newPage();
    await page.goto(`${BASE}/pos/`);
    await selling(page);
    await tap(page, 'banner');
    await signIn(page, 'yen', { afterClosedTab: true });
    await selling(page);
    assert.ok(await page.evaluate(() => sessionStorage.getItem('astra-pos.session')));
    done('the cashier closes the tab and signs in again');

    // A number that a customer has seen in a transfer stays that of the cart.
    await context.setOffline(true);
    await put(page, 'NUOC');
    const promised = await pay(page, WATER, 'VietQR');
    await page.reload();
    const session = await page.evaluate(() => sessionStorage.getItem('astra-pos.session'));
    const second = await context.newPage();
    await second.addInitScript((s) => { sessionStorage.setItem('astra-pos.session', s); }, session);
    await second.goto(`${BASE}/pos/`);
    await selling(second);
    sales.push(await sell(second));
    await second.close();
    if (!await page.locator('.pay').count()) await tap(page, 'pay');
    await tap(page, 'method-VietQR');
    assert.equal(await transferText(page), promised);
    const kept = await finish(page);
    assert.equal(kept.number, promised);
    sales.push({ ...kept, total: WATER, method: 'VietQR' });
    done('a number shown for a transfer survives a reload and a sale in another tab');

    let lost = 0;
    await page.route('**/api/doc/PosSale?submit=true', async (route) => {
      if (lost++) return route.continue();
      await route.fetch();   // the server has it, and the till never hears of it
      return route.abort();
    });
    await context.setOffline(false);
    await sentAll(page);
    assert.ok(lost > 1);
    assert.deepEqual((await onServer()).map((d) => d.name).sort(), sales.map((s) => s.id).sort());
    done('an answer is lost after the server has saved: still each sale once');

    await context.setOffline(true);
    const mine = await sell(page);
    const record = (await stored(page)).outbox.find((r) => r.id === mine.id);
    await api('phuc', 'POST', '/api/doc/PosSale?submit=true', { headers: { 'Idempotency-Key': mine.id },
      body: JSON.stringify({ ...JSON.parse(record.body), payments: [{ method: 'VietQR', amount: WATER, confirmed: true }] }) });
    await context.setOffline(false);
    await sentAll(page);
    await page.reload();
    await selling(page);
    await tap(page, 'status');
    await page.waitForSelector(`[data-focus="retry-${mine.id}"]`);
    assert.equal((await stored(page)).outbox[0].body, record.body);
    sales.push({ ...mine, method: 'VietQR' });   // that is what the server has
    done('the server has something else under the name of a sale: it stays and is shown, also after a reload');

    await signOut(page);
    await page.locator('.screen-signIn .btn.primary').click();
    await signIn(page, 'phuc');
    await page.goto(`${BASE}/pos/#/receipt/${sales[0].id}`);
    await tap(page, 'take-back');
    await page.waitForSelector('.return-lines');
    await page.waitForTimeout(LOOK);
    await page.locator('.return-lines .stepper button').last().click();
    await tap(page, 'm-VietQR');
    await page.locator('[data-focus="sent"]').check({ force: true });
    await tap(page, 'refund');
    await page.waitForTimeout(LOOK);
    await page.locator('dialog[open] .dialog-footer .btn.primary, dialog[open] .dialog-footer .btn.danger').last().click();
    await page.waitForFunction(() => document.querySelector('.done-title'));
    assert.ok((await page.locator('.receipt-paper').innerText()).includes(sales[0].number), 'the paper names what was given back');
    const [back] = (await onServer()).filter((d) => d.data.kind === 'Return');
    assert.deepEqual([Number(back.data.total), Number(back.data.tax)], [WATER, Math.floor(Math.round(3 * WATER * 8 / 108) / 3)]);
    done('the manager takes one of three pieces back, with its share of the VAT');

    const of = (method) => sales.filter((s) => s.method === method).reduce((sum, s) => sum + s.total, 0);
    await page.goto(`${BASE}/pos/#/close`);
    await tap(page, 'start');
    await page.fill('#counted', String(500_000 + of('Cash')));
    await tap(page, 'save-count');
    await tap(page, 'close-now');
    await page.waitForSelector('.screen-closed .done-title');
    const [shift] = await api('phuc', 'GET', '/api/doc/PosShift?docstatus=1');
    const figures = Object.fromEntries(['cash_difference', 'sales_count', 'sales_total', 'returns_count', 'returns_total', 'cash_total', 'vietqr_total', 'drafts'].map((f) => [f, Number(shift.data[f])]));
    assert.deepEqual(figures, { cash_difference: 0, sales_count: sales.length, sales_total: of('Cash') + of('VietQR'), returns_count: 1, returns_total: WATER, cash_total: of('Cash'), vietqr_total: of('VietQR') - WATER, drafts: 0 });
    const numbers = (await onServer()).map((d) => d.data.printed_number);
    assert.equal(new Set(numbers).size, sales.length + 1);
    done('the manager closes the shift, and every figure is right');

    const kinds = await page.evaluate(async () => {
      const urls = [];
      for (const cache of await caches.keys()) for (const request of await (await caches.open(cache)).keys()) urls.push(request.url);
      return urls;
    });
    assert.ok(kinds.length && kinds.every((url) => url.startsWith(`${BASE}/pos/`)));
    const everything = JSON.stringify(await stored(page));
    for (const secret of Object.values(access).filter((v) => typeof v === 'string' && v.length > 40)) assert.ok(!everything.includes(secret));
    assert.deepEqual(errors, []);
    done('no answer of the server is in the cache, no token beside the sales, and no error in the page');
  } catch (error) {
    const picture = path.join(process.env.TMPDIR ?? '/tmp', 'till-browser-test.png');
    await page.screenshot({ path: picture }).then(() => console.error(`the screen when it failed: ${picture}`), () => { });
    throw error;
  }
}

const browser = await chromium.launch({ executablePath: process.env.CHROME || undefined });
try {
  await day(browser);
  console.log('The till works.');
} finally {
  await browser.close();
}
