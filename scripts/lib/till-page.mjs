// The till's page as a person uses it, for scripts that tap through it in a browser: scripts/lib/till-browser-test.mjs and
// scripts/lib/demo-pos.mjs. Expects a server with the data of scripts/demo-seed.sh and its Keycloak.
import assert from 'node:assert/strict';

const PASSWORD = process.env.DEMO_PASSWORD ?? 'Astra@123';   // of the demo users in deploy/keycloak/realm
export const WATER = 10_000;
/** The screen ignores a second tap on one spot for a moment, and a person needs longer to see what has changed. */
export const LOOK = 900;

export const digits = (text) => Number(text.replace(/\D/g, ''));

/** @param {{base: string, issuer: string, tenant: string}} where */
export function tillAt({ base: BASE, issuer: ISSUER, tenant: TENANT }) {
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

  /* ---------- the screen ---------- */

  /** Looks first and then taps: a button that comes late, after an answer of the server, was not there to be looked at before. */
  async function tap(page, name) {
    const button = page.locator(`[data-focus="${name}"]:visible:enabled`).first();
    await button.waitFor();
    await page.waitForTimeout(LOOK);
    await button.click();
  }

  /** The manager's list of registers after signing in: takes the one with this title. */
  const choose = (page, register) => page.locator('.choice').filter({ hasText: register }).click();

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

  /** Who the invoice is for: any of taxCode, name, address and email. */
  async function enterBuyer(page, buyer) {
    await tap(page, 'buyer');
    for (const [field, value] of Object.entries(buyer)) await page.fill(`#buyer-${field}`, value);
    await page.waitForTimeout(LOOK);
    await page.locator('dialog[open] .dialog-footer .btn.primary').click();
    await page.waitForFunction((name) => document.querySelector('[data-focus="buyer"]')?.textContent.includes(name), buyer.name ?? buyer.taxCode);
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

  async function sell(page, { item = 'NUOC', size, pieces = 1, total = WATER, method = 'Cash', buyer } = {}) {
    for (let i = 0; i < pieces; i++) await put(page, item, size);
    const text = await pay(page, total, method);
    if (buyer) await enterBuyer(page, buyer);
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

  return { token, api, tap, choose, selling, shiftOf, signIn, signOut, put, pay, transferText, finish, sell, stored, sentAll };
}
