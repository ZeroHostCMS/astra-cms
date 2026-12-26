// Flows through the screens of the till. Started by scripts/till-screen-test.sh, which says what is needed.
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import path from 'node:path';
import { serveScreen } from '../../astra-apps/pos/src/test/js/serve-screen.mjs';
import { serveRealTill } from './till-screen-server.mjs';

const { chromium } = createRequire(path.join(process.env.PLAYWRIGHT_DIR, 'here.js'))('playwright-core');
const only = process.argv[2] ?? '';
const SIZES = { phone: { width: 360, height: 740 }, tablet: { width: 768, height: 1024 }, landscape: { width: 1024, height: 768 }, wide: { width: 1280, height: 800 } };
/** The screen ignores a second tap on one spot for a moment, and a person needs as long to see what has changed. */
const LOOK = 700;
/** Between the two taps of a double tap. */
const TWICE = 120;

const browser = await chromium.launch({
  executablePath: process.env.CHROME || undefined,
  args: ['--host-resolver-rules=MAP till.test 127.0.0.1'],   // unlike 127.0.0.1, a name that the browser does not trust over http
});
const fake = await serveScreen();
const failed = [];

/** Runs one flow in a browser context of its own. `query` holds the options of the fake till; see fake-till.js. */
async function flow(name, { size = 'phone', query = '', world = null, locale = 'vi-VN' }, run) {
  if (!name.includes(only)) return;
  const context = await browser.newContext({ viewport: SIZES[size], locale, hasTouch: size !== 'wide' });
  const page = await context.newPage();
  page.setDefaultTimeout(30_000);
  const errors = [];
  page.on('pageerror', (error) => errors.push(error.message));
  page.on('console', (message) => { if (/Content Security Policy/.test(message.text())) errors.push(message.text()); });
  try {
    if (!world) {
      await page.goto(fake.url + query);
      await page.waitForFunction(() => window.fakeTill && document.querySelector('#main h1, #main .tile, #main .btn'));
    }
    const told = await run(page, context);
    assert.deepEqual(errors, []);
    console.log(`  ok  ${name}${told ? `: ${told}` : ''}`);
  } catch (error) {
    failed.push(name);
    console.log(`FAIL  ${name}: ${error.message.split('\n').slice(0, 4).join(' ')}`);
  }
  if (process.env.SHOTS) await page.screenshot({ path: path.join(process.env.SHOTS, `${name.replace(/[^\p{L}\d]+/gu, '-')}.png`), timeout: 5000 }).catch(() => { /* the page is gone */ });
  await context.close();
}

/* ---------- what a hand does ---------- */

const look = (page, ms = LOOK) => page.waitForTimeout(ms);
const named = (name) => `[data-focus="${name}"]:visible:enabled`;

async function press(page, what) {
  await look(page);
  await page.locator(what).first().click();
}
const tap = (page, name) => press(page, named(name));

async function middleOf(locator) {
  const box = await locator.boundingBox();
  return [box.x + box.width / 2, box.y + box.height / 2];
}

/** Two taps on one spot, whatever stands there at the second one. Like a finger, the second does not wait for the page. */
async function tapTwice(page, [x, y], apart = TWICE) {
  const session = await page.context().newCDPSession(page);
  const send = () => Promise.all([
    session.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x, y }] }),
    session.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] }),
  ]);
  const first = send();
  await look(page, apart);
  await Promise.all([first, send()]);
  await look(page, 900);
  await session.detach();
}

async function doubleTap(page, what) {
  await look(page);
  await tapTwice(page, await middleOf(page.locator(what).first()));
}

/** The page is stuck for a second after the next tap was handled, as a weak device is while it draws. */
const stallAfterTap = (page) => page.evaluate(() => {
  document.addEventListener('click', () => { setTimeout(() => { const from = performance.now(); while (performance.now() - from < 1000); }, 0); }, { once: true });
});

async function add(page, item = 'COCA') {
  await page.locator(`[data-item=${item}]`).first().evaluate((node) => node.scrollIntoView({ block: 'center' }));
  await press(page, `[data-item=${item}]`);
}

async function toPay(page) {
  await press(page, `${named('bar-pay')}, ${named('pay')}`);
  await page.waitForSelector('[data-focus=finish]');
}

async function toCart(page) {
  await tap(page, 'back');
  await look(page);
  if (await page.locator('dialog .primary').count()) await page.locator('dialog .primary').click();   // money was received
  await press(page, '.bar-open');
  await look(page);
}

async function splitTo(page, sum, method) {
  if (method) await tap(page, `method-${method}`);
  await tap(page, 'split');
  await page.fill('#split-amount', String(sum));
}

/** A cart of 18.000 of which 10.000 was received in cash. */
async function partPaid(page) {
  await add(page);
  await toPay(page);
  await splitTo(page, 10_000);
  await tap(page, 'finish');
  await page.waitForSelector('.paid li');
}

async function setBuyer(page, name) {
  await tap(page, 'buyer');
  await page.fill('#buyer-name', name);
  await press(page, 'dialog .primary');
}

async function finish(page) {
  await tap(page, 'finish');
  await page.waitForSelector('.done-title');
}

const text = (page, what = '#main') => page.locator(what).innerText();
const count = (page, what) => page.locator(what).count();
const go = (page, route) => page.evaluate((to) => { location.hash = `#/${to}`; }, route);
const set = (page, changes) => page.evaluate((c) => fakeTill.set(c), changes);
const sold = (page) => page.evaluate(() => fakeTill.stored.filter((r) => r.kind === 'Sale').length);
/** Remembers what the page gives to the till. */
const listen = (page) => page.evaluate(() => { const sell = fakeTill.sell.bind(fakeTill); fakeTill.sell = (sale) => { window.given = structuredClone(sale); return sell(sale); }; });
const given = (page) => page.evaluate(() => window.given);
const nothingLeft = async (page) => assert.equal(await page.evaluate(() => Object.keys(localStorage).filter((k) => k.startsWith('astra-pos.cart.')).length), 0, 'the cart is not on the device any more');

/* ---------- selling ---------- */

for (const size of ['phone', 'tablet']) {
  await flow(`a drink with two options in at most six taps, ${size}`, { size }, async (page) => {
    let taps = 0;
    for (const what of ['[data-item=CF-SUA]', 'label:has-text("Vừa")', 'label:has-text("Ít đá")', '.dialog-footer .btn:first-child', '.quick >> nth=1', named('finish')]) { await press(page, what); taps++; }
    await page.waitForSelector('.done-title');
    assert.match(await text(page, '.big-sum'), /5\.000/);
    assert.equal(await sold(page), 1);
    return `${taps} taps`;
  });
}

await flow('the keyboard alone sells', { size: 'wide' }, async (page) => {
  const keys = page.keyboard;
  const focus = () => page.evaluate(() => document.activeElement.dataset.focus ?? document.activeElement.id);
  const until = async (what) => {
    for (let i = 0; i < 40; i++) { if (await page.evaluate((w) => document.activeElement?.matches(w), what)) return; await keys.press('Tab'); }
    throw new Error(`never reached ${what}`);
  };
  await keys.press('/');
  await keys.type('ca phe sua');
  await keys.press('Enter');
  await page.waitForSelector('dialog');
  await until('[name=m-SIZE]');
  await keys.press('Space');
  await until('[name=m-TEMP]');
  await keys.press('ArrowDown');
  await until('.dialog-footer .primary');
  await look(page);
  await keys.press('Enter');
  await look(page);
  assert.equal(await focus(), 'search');
  await keys.press('F9');
  await look(page);
  assert.equal(await focus(), 'finish');
  await keys.press('Enter');
  await page.waitForSelector('.done-title');
  assert.equal(await sold(page), 1);
  assert.equal(await focus(), 'new');
});

await flow('a changed price is shown and not sold', {}, async (page) => {
  await add(page);
  await toPay(page);
  await page.evaluate(() => { const { book } = fakeTill.state; fakeTill.set({ book: { ...book, items: book.items.map((i) => (i.code === 'COCA' ? { ...i, price: 20_000 } : i)) } }); });
  assert.match(await text(page, '.note.bad'), /20\.000/);
  assert.equal(await sold(page), 0);
});

await flow('a text from data is never HTML', { size: 'wide' }, async (page) => {
  await page.evaluate(() => { const { book } = fakeTill.state; fakeTill.set({ book: { ...book, items: book.items.map((i) => (i.code === 'COCA' ? { ...i, title: '<img src=x onerror=window.hacked=1>' } : i)) } }); });
  await add(page);
  await look(page);
  assert.equal(await page.evaluate(() => window.hacked), undefined);
  assert.match(await text(page, '.lines'), /<img/);
});

await flow('receipt and bar ticket are printed', { size: 'wide' }, async (page) => {
  await page.evaluate(() => { window.printed = 0; window.print = () => { window.printed++; }; });
  await add(page);
  await toPay(page);
  await finish(page);
  await tap(page, 'print');
  assert.match(await page.locator('#paper-size').textContent(), /80mm/);
  await tap(page, 'ticket');
  assert.equal(await page.evaluate(() => window.printed), 2);
});

/* ---------- invoices ---------- */

const INVOICE = { number: '1C26MPN-00000123', lookup: 'X7K2M9QA' };
const SAYS = { 'vi-VN': { test: /Hóa đơn thử, không có giá trị pháp lý/, any: /hóa đơn điện tử|hóa đơn thử|mã tra cứu/i }, 'en-GB': { test: /Test invoice without legal value/, any: /electronic invoice|test invoice|lookup code/i } };

/** What the open receipt says about its invoice: on the screen, on the preview beside it, and on the paper that is printed. */
async function seesInvoice(page, status, locale) {
  await page.evaluate(() => { window.print = () => { window.printed = document.getElementById('paper').textContent; }; });
  await tap(page, 'print');
  const shown = await text(page, '.receipt-main');
  const papers = [await page.locator('.receipt-paper').textContent(), await page.evaluate(() => window.printed)];
  assert.equal(SAYS[locale].test.test(shown), status === 'Issued (test)', `${status}: ${shown}`);
  for (const said of [shown, ...papers]) {
    for (const part of Object.values(INVOICE)) assert.equal(said.includes(part), status === 'Issued', `${status}: ${part}`);
  }
  for (const paper of papers) {
    assert.ok(paper.length > 100, 'there is a receipt on the paper');
    assert.equal(SAYS[locale].any.test(paper), status === 'Issued', `${status}: ${paper}`);
  }
}

for (const locale of ['vi-VN', 'en-GB']) {
  await flow(`invoice: only a real one is shown with its number, ${locale}`, { locale, size: 'wide' }, async (page) => {
    for (const status of ['Issued', 'Issued (test)', 'Pending', 'Pending (no provider)', 'Issuing', 'Refused', 'Unclear']) {
      await page.goto(`${fake.url}?history=3&invoice=${encodeURIComponent(status)}`);
      await page.waitForSelector('.tile');
      await page.evaluate(() => { location.hash = `#/receipt/${fakeTill.stored.find((r) => r.invoice).id}`; });
      await page.waitForSelector('[data-focus=print]');
      await seesInvoice(page, status, locale);
    }
  });
}

await flow('back goes one step', {}, async (page) => {
  await add(page);
  await press(page, '.bar-open');
  await press(page, '.cart-foot .primary');
  await page.waitForSelector('.pay');
  await page.goBack();
  await page.waitForSelector('.cart', { state: 'visible' });
  await page.goBack();
  await page.waitForSelector('.tile >> nth=0', { state: 'visible' });
});

await flow('the language changes in place', {}, async (page) => {
  await add(page);
  await tap(page, 'menu');
  await press(page, '.menu-row:has-text("English")');
  await page.waitForFunction(() => /View order/.test(document.querySelector('.cart-bar').innerText));
  assert.equal(await page.evaluate(() => document.documentElement.lang), 'en');
});

await flow('300 items on a slow device', { size: 'tablet', query: '?items=300' }, async (page, context) => {
  await (await context.newCDPSession(page)).send('Emulation.setCPUThrottlingRate', { rate: 6 });
  const ms = await page.evaluate(() => { const from = performance.now(); document.querySelector('[data-item=COCA]').click(); document.body.getBoundingClientRect(); return Math.round(performance.now() - from); });
  assert.ok(ms < 200, `${ms} ms`);
  return `${ms} ms for a tap`;
});

/* ---------- a second tap was not meant for what came after the first ---------- */

await flow('double tap: on pay and on finish sells once', { query: '?delay=150' }, async (page) => {
  await add(page);
  await doubleTap(page, named('bar-pay'));
  assert.match(page.url(), /#\/pay/);
  assert.equal(await sold(page), 0);
  await doubleTap(page, named('finish'));
  await page.waitForSelector('.done-title');
  assert.equal(await sold(page), 1);
  assert.match(page.url(), /receipt/);
});

await flow('double tap: on an item opens its options once', {}, async (page) => {
  await doubleTap(page, '[data-item=LATTE]');
  assert.equal(await count(page, 'dialog'), 1);
  assert.equal(await count(page, 'dialog :checked'), 0);
});

for (const stuck of [false, true]) await flow(`double tap: where the pay bar appears does not open payment${stuck ? ', on a device that is stuck' : ''}`, {}, async (page) => {
  await page.locator('[data-item=COCA]').evaluate((node) => node.scrollIntoView({ block: 'end' }));
  await look(page, 1200);
  const box = await page.locator('[data-item=COCA]').boundingBox();
  if (stuck) await stallAfterTap(page);
  await tapTwice(page, [box.x + box.width / 2, Math.min(box.y + box.height - 15, 725)], 200);
  assert.equal(await count(page, '[data-focus=finish]'), 0);
});

await flow('double tap: higher up on an item adds two', {}, async (page) => {
  await page.locator('[data-item=COCA]').evaluate((node) => node.scrollIntoView({ block: 'center' }));
  await look(page, 1200);
  const spot = await middleOf(page.locator('[data-item=COCA]'));
  await page.touchscreen.tap(...spot);
  await look(page, 150);
  await page.touchscreen.tap(...spot);
  await look(page);
  assert.match(await text(page, '[data-focus=bar-open]'), /^2 /);
});

for (const [method, how] of [['VietQR', 'tap'], ['Cash', 'tap'], ['VietQR', 'tap on a device that is stuck'], ['VietQR', 'Enter'], ['Cash', 'Enter in the field']]) {
  await flow(`double tap: a part of a payment does not confirm the next one, ${method}, ${how}`, {}, async (page) => {
    await add(page);
    await toPay(page);
    await splitTo(page, 10_000, method);
    if (how.startsWith('tap')) {
      if (how !== 'tap') await stallAfterTap(page);
      await doubleTap(page, named('finish'));
    } else {
      await look(page);
      await page.focus(how === 'Enter' ? '[data-focus=finish]' : '#tendered');
      await page.keyboard.press('Enter');
      await look(page, TWICE);
      await page.keyboard.press('Enter');
      await look(page, 900);
    }
    assert.equal(await count(page, '.paid li'), 1);
    assert.match(await text(page, '.due-amount'), /8\.000/);
    assert.equal(await sold(page), 0);
    await finish(page);
    assert.equal(await sold(page), 1);
  });
}

await flow('double tap: too little cash taken as a part is one part', {}, async (page) => {
  await add(page);
  await toPay(page);
  await page.fill('#tendered', '10000');
  await doubleTap(page, '.change .btn');
  assert.equal(await count(page, '.paid li'), 1);
  assert.equal(await sold(page), 0);
});

await flow('double tap: a price that has just changed is not confirmed', {}, async (page) => {
  await add(page);
  await toPay(page);
  await page.evaluate(() => { const price = fakeTill.price.bind(fakeTill); fakeTill.price = (...cart) => { const priced = price(...cart); return { ...priced, total: priced.total + 2000 }; }; });
  await doubleTap(page, named('finish'));
  assert.equal(await sold(page), 0);
  assert.match(await text(page, '.due-amount'), /20\.000/);
});

await flow('double tap: saving the count does not close the shift', {}, async (page) => {
  await go(page, 'close');
  await tap(page, 'start');
  await page.fill('#counted', '500000');
  await doubleTap(page, named('save-count'));
  assert.equal(await page.evaluate(() => fakeTill.state.phase), 'counting');
  await tap(page, 'close-now');
  await page.waitForFunction(() => fakeTill.state.phase === 'no-shift');
});

await flow('double tap: "not mine" does not answer the next question', { query: '?unsigned=2' }, async (page) => {
  await go(page, 'status');
  await page.waitForSelector(named('unsigned-no'));
  await doubleTap(page, named('unsigned-no'));
  assert.ok(await page.evaluate(() => fakeTill.state.outbox.denied?.count === 2));
});

await flow('double tap: the bin of one line does not remove the next', {}, async (page) => {
  await add(page);
  await add(page, 'CF-GOI');
  await press(page, '.bar-open');
  await doubleTap(page, '.cart .stepper button');
  assert.equal(await count(page, '.cart .lines > li'), 1);
});

await flow('double tap: one part given back is not two', {}, async (page) => {
  await partPaid(page);
  await splitTo(page, 3_000);
  await tap(page, 'finish');
  await toCart(page);
  await tap(page, 'clear');
  await doubleTap(page, named('given-0'));
  assert.equal(await count(page, '.settle li'), 1);
  assert.match(await text(page), /3\.000/);
});

await flow('double tap: a refund is asked about first', { size: 'tablet', query: '?history=3&manager=1' }, async (page) => {
  await go(page, 'receipts');
  await press(page, '.row');
  await tap(page, 'take-back');
  await tap(page, 'all');
  await tap(page, 'm-Cash');
  await doubleTap(page, named('refund'));
  assert.equal(await count(page, 'dialog[open]'), 1);
  assert.equal(await page.evaluate(() => fakeTill.stored.filter((r) => r.kind === 'Return').length), 0);
});

await flow('double tap: the cross of a banner does not dismiss the next one', { size: 'tablet' }, async (page) => {
  await set(page, { storageSafe: false, clockAhead: 900_000 });
  const height = () => page.locator('.banner').evaluate((node) => node.offsetHeight);
  const [first, tall] = [await text(page, '.banner'), await height()];
  await doubleTap(page, '.banner .icon-btn');
  assert.equal(await count(page, '.banner'), 1);
  assert.notEqual(await text(page, '.banner'), first);
  assert.equal(await height(), tall, 'only banners of one height show this');
});

await flow('double tap: undo does not reach the item under the message', { size: 'landscape', query: '?items=300' }, async (page) => {
  await add(page);
  await tap(page, 'clear');
  const undo = page.locator('#toast button');
  await undo.waitFor();
  const [x, y] = await middleOf(undo);
  assert.ok(await page.evaluate(([left, top]) => document.elementsFromPoint(left, top).some((node) => node.matches('.tile')), [x, y]), 'an item lies under it');
  await doubleTap(page, '#toast button');
  assert.equal(await count(page, 'dialog[open]'), 0);
  assert.equal(await count(page, '.cart .lines > li'), 1);
  assert.match(await text(page, '.cart-foot'), /18\.000/);
});

for (const how of ['taken away by the first tap', 'running out']) {
  await flow(`quick taps: all count while a message goes, ${how}`, {}, async (page) => {
    await add(page);
    await press(page, '.bar-open');
    await tap(page, 'clear');
    await page.waitForSelector('#toast .toast');
    await tap(page, 'back');
    await page.locator('[data-item=COCA]').evaluate((node) => node.scrollIntoView({ block: 'center' }));
    await look(page);
    const spot = await middleOf(page.locator('[data-item=COCA]'));
    if (how === 'running out') await page.waitForFunction(() => !document.querySelector('#toast .toast'), null, { polling: 'raf' });
    for (let i = 0; i < 3; i++) { await page.touchscreen.tap(...spot); await look(page, 250); }
    await look(page);
    assert.match(await text(page, '[data-focus=bar-open]'), /^3 /);
  });
}

/* ---------- a cart ends with everything that belongs to it ---------- */

await flow('next customer: gets nothing of a cleared cart, and undo brings all of it back', {}, async (page) => {
  await listen(page);
  await add(page);
  await toPay(page);
  await setBuyer(page, 'Khách A');
  await toCart(page);
  await tap(page, 'clear');
  await press(page, '#toast button');
  await tap(page, 'pay');
  await look(page);
  assert.match(await text(page, '[data-focus=buyer]'), /Khách A/);
  await toCart(page);
  const key = await page.evaluate(() => JSON.parse(localStorage.getItem(Object.keys(localStorage).find((k) => k.startsWith('astra-pos.cart.')))).key);
  await tap(page, 'clear');
  await nothingLeft(page);
  await tap(page, 'back');
  await add(page);
  assert.equal(await count(page, '#toast button'), 0, 'undo would replace the cart of the next customer');
  await toPay(page);
  assert.doesNotMatch(await text(page, '[data-focus=buyer]'), /Khách A/);
  await finish(page);
  assert.equal((await given(page)).buyer, undefined);
  assert.notEqual((await given(page)).key, key);
});

await flow('next customer: gets nothing of a sold cart', {}, async (page) => {
  await listen(page);
  await add(page);
  await toPay(page);
  await setBuyer(page, 'Khách A');
  await tap(page, 'method-VietQR');
  await look(page, 1300);
  await finish(page);
  assert.equal((await given(page)).buyer.name, 'Khách A');
  await nothingLeft(page);
  await tap(page, 'new');
  await add(page);
  await toPay(page);
  assert.doesNotMatch(await text(page), /Đã hiện mã|Khách A/);
  await finish(page);
  assert.equal((await given(page)).buyer, undefined);
});

await flow('next customer: the last line taken away ends the cart as well', {}, async (page) => {
  await add(page);
  await toPay(page);
  await setBuyer(page, 'Khách A');
  await toCart(page);
  await press(page, '.cart .stepper button');
  await nothingLeft(page);
  await tap(page, 'back');
  await add(page);
  await toPay(page);
  assert.doesNotMatch(await text(page, '[data-focus=buyer]'), /Khách A/);
});

for (const [locale, asks, query] of [['vi-VN', /Hãy hỏi khách tên công ty/, ''], ['en-GB', /Ask the customer for the company’s name/, '?online=0']]) {
  await flow(`the tax code of a company is not taken without a name, ${locale}${query && ', without a connection'}`, { locale, query }, async (page) => {
    const save = () => press(page, 'dialog[open] .primary');
    await add(page);
    await toPay(page);
    await listen(page);
    await tap(page, 'buyer');
    for (const company of ['0312345678', '0312345678-001']) {
      await page.fill('#buyer-taxCode', company);
      await page.fill('#buyer-name', '  ');
      await save();
      assert.match(await text(page, '#buyer-name-error'), asks);
      assert.equal(await page.evaluate(() => document.activeElement.id), 'buyer-name');
    }
    await page.fill('#buyer-taxCode', '079123456789');   // a person
    await save();
    assert.equal(await count(page, 'dialog[open]'), 0);
    await tap(page, 'buyer');
    await page.fill('#buyer-taxCode', '0312345678');
    await save();
    assert.match(await text(page, '#buyer-name-error'), asks);
    await page.fill('#buyer-name', 'Công ty A');
    await save();
    assert.equal(await count(page, 'dialog[open]'), 0);
    await finish(page);
    assert.deepEqual((await given(page)).buyer, { taxCode: '0312345678', name: 'Công ty A' });
  });
}

await flow('the buyer is not written to the device, and is gone after a reload and after signing out', {}, async (page) => {
  await add(page);
  await toPay(page);
  await setBuyer(page, 'Khách A');
  assert.doesNotMatch(await page.evaluate(() => JSON.stringify({ ...localStorage, ...sessionStorage })), /Khách A/);
  await tap(page, 'menu');
  await press(page, '.menu-row >> nth=-1');
  await press(page, 'dialog .primary >> nth=-1');
  await page.waitForSelector('#main.screen-signIn');
  await set(page, { phase: 'selling', user: { id: 'u2', name: 'Bình', tenant: 'pho-nho', tenants: ['pho-nho'], roles: [], manager: false }, shift: { name: 'SHF-2', cashier: 'Bình', mine: true, businessDate: '2026-12-25', openedAt: new Date().toISOString(), openingCash: 0, counts: 0 } });
  await go(page, 'pay');
  await page.waitForSelector('[data-focus=buyer]');
  assert.doesNotMatch(await text(page, '[data-focus=buyer]'), /Khách A/);
  await setBuyer(page, 'Khách B');
  await page.reload();
  await page.waitForSelector('[data-focus=buyer]');
  assert.doesNotMatch(await text(page, '[data-focus=buyer]'), /Khách [AB]/);
});

for (const how of ['entered again', 'left out']) {
  await flow(`an invoice that was asked for is not forgotten by a reload, ${how}`, {}, async (page) => {
    await add(page);
    await toPay(page);
    await setBuyer(page, 'Khách A');
    await splitTo(page, 10_000);
    await tap(page, 'finish');
    await page.waitForSelector('.paid li');
    await page.reload();
    await page.waitForSelector('.paid li');
    await listen(page);
    assert.match(await text(page), /Khách này cần hóa đơn/);
    await tap(page, 'finish');
    await page.waitForSelector('dialog[open]');
    await look(page);
    assert.equal(await sold(page), 0);
    if (how === 'entered again') {
      await tap(page, 'buyer-again');
      await page.fill('#buyer-name', 'Khách A');
      await press(page, 'dialog .primary');
      assert.doesNotMatch(await text(page), /Khách này cần hóa đơn/);
      await finish(page);
    } else {
      await tap(page, 'buyer-without');
      await page.waitForSelector('.done-title');
    }
    assert.equal((await given(page)).buyer?.name, how === 'entered again' ? 'Khách A' : undefined);
    assert.deepEqual((await given(page)).payments.map((p) => Object.keys(p).sort().join()), ['amount,method,tendered', 'amount,method,tendered']);
    await tap(page, 'new');
    await add(page);
    await toPay(page);
    assert.doesNotMatch(await text(page), /Khách này cần hóa đơn/);
  });
}

await flow('a second window has a cart of its own', { size: 'wide' }, async (page, context) => {
  await add(page);
  const second = await context.newPage();
  await second.goto(fake.url);
  await second.waitForSelector('.tile');
  await look(second);
  assert.equal(await count(second, '.lines li'), 0);
  await page.close();
  const third = await context.newPage();
  await third.goto(fake.url);
  await third.waitForSelector('.lines li');
});

/* ---------- money that was received ---------- */

await flow('money received: survives a reload and is counted', {}, async (page) => {
  await listen(page);
  await partPaid(page);
  await page.reload();
  await page.waitForSelector('.due-amount');
  assert.match(await text(page, '.due-amount'), /8\.000/);
  await listen(page);
  await finish(page);
  assert.deepEqual((await given(page)).payments.map((p) => p.amount), [10_000, 8_000]);
});

for (const how of ['clear', 'last line', 'sign out', 'close']) {
  await flow(`money received: is given back before the cart ends, ${how}`, {}, async (page) => {
    await listen(page);
    await partPaid(page);
    await splitTo(page, 3_000, 'VietQR');
    await tap(page, 'finish');
    await look(page);
    if (how === 'clear' || how === 'last line') {
      await toCart(page);
      assert.match(await text(page, '.cart-foot'), /13\.000/);
      await press(page, how === 'clear' ? named('clear') : '.cart .stepper button');
    } else if (how === 'sign out') {
      await tap(page, 'menu');
      await press(page, '.menu-row >> nth=-1');
      await page.waitForSelector('.settle li');
      assert.match(await text(page, '#toast'), /trước khi đăng xuất/);
    } else {
      await go(page, 'close');
      await page.waitForSelector('[data-focus=settle]');
      assert.equal(await count(page, '[data-focus=start]'), 0);
      await tap(page, 'settle');
    }
    await page.waitForSelector('.settle li');
    assert.match(await text(page, 'h1'), /13\.000/);
    await tap(page, 'given-0');
    await page.reload();   // what was given back stays so
    await page.waitForSelector('.settle li');
    assert.match(await text(page, 'h1'), /\D3\.000/);
    await tap(page, 'given-0');
    await page.waitForFunction(() => !document.querySelector('.settle'));
    await nothingLeft(page);
    if (how === 'close') await page.waitForSelector(named('start'));
    else {
      await listen(page);
      await add(page);
      await toPay(page);
      assert.match(await text(page, '.due-amount'), /18\.000/);
      await finish(page);
      assert.equal((await given(page)).payments.length, 1);
    }
  });
}

await flow('money received: the customer may still pay the rest', {}, async (page) => {
  await partPaid(page);
  await toCart(page);
  await tap(page, 'clear');
  await tap(page, 'go-on');
  await finish(page);
  assert.equal(await sold(page), 1);
});

for (const [who, changes] of [
  ['another cashier', { user: { id: 'u2', name: 'Bình', tenant: 'pho-nho', tenants: ['pho-nho'], roles: [], manager: false } }],
  ['another shift', { shift: { name: 'SHF-2', cashier: 'Nguyễn Thị Lan', mine: true, businessDate: '2026-12-26', openedAt: '2026-12-26T01:00:00Z', openingCash: 0, counts: 0 } }],
  ['no shift', { phase: 'no-shift', shift: null }],
  ['another shop', { user: { id: 'u1', name: 'Nguyễn Thị Lan', tenant: 'tiem-banh-moc', tenants: ['pho-nho', 'tiem-banh-moc'], roles: [], manager: false } }],
]) {
  await flow(`money received: does not pass to ${who}`, {}, async (page) => {
    await partPaid(page);
    await page.reload();   // as every real sign-in does
    await page.waitForSelector('.paid li');
    await set(page, changes);
    await page.waitForSelector('.settle li');
    assert.match(await text(page), /Nguyễn Thị Lan[\s\S]*SHF-2612-00007[\s\S]*\d\d:\d\d/);
    for (const route of ['', 'pay', 'close', 'receipts']) { await go(page, route); await look(page, 100); assert.equal(await count(page, '.settle li'), 1, route); }
    assert.equal(await count(page, '[data-focus=go-on], [data-focus=back]'), 0);
    await tap(page, 'given-0');
    await page.waitForFunction(() => !document.querySelector('.settle'));
    await nothingLeft(page);
  });
}

await flow('money received: in another window keeps the shift open', {}, async (page, context) => {
  await partPaid(page);
  const second = await context.newPage();
  await second.goto(`${fake.url}#/close`);
  await second.waitForSelector('.note.bad');
  assert.match(await text(second), /10\.000/);
  assert.equal(await count(second, '[data-focus=start]'), 0);
  await finish(page);
  await second.waitForSelector('[data-focus=start]');
});

/* ---------- VietQR ---------- */

const code = (page) => page.locator('.qr path').getAttribute('d');
const note = async (page) => (await page.locator('.transfer-text dd').last().innerText()).trim();

await flow('code: names the receipt, also after going back', {}, async (page) => {
  await add(page);
  await toPay(page);
  await tap(page, 'method-VietQR');
  await page.waitForSelector('.qr');
  const number = await note(page);
  await tap(page, 'back');
  await page.evaluate(() => fakeTill.sell({ key: 'another', lines: [{ row: 'a', item: 'COCA', qty: 1, options: [] }], payments: [{ method: 'Cash', amount: 18_000 }] }));
  await toPay(page);
  await tap(page, 'method-VietQR');
  await page.waitForSelector('.qr');
  assert.equal(await note(page), number);
  await finish(page);
  assert.ok((await text(page, '.tags')).includes(number));
});

await flow('code: none without a number, and a way to try again', {}, async (page) => {
  await add(page);
  await toPay(page);
  await page.evaluate(() => fakeTill.failNext('reserveNumber', 'till.storage-failed'));
  await tap(page, 'method-VietQR');
  await page.waitForSelector('[data-focus=number-again]');
  assert.equal(await count(page, '.qr'), 0);
  assert.ok(await page.locator('[data-focus=finish]').isDisabled());
  await tap(page, 'number-again');
  await page.waitForSelector('.qr');
});

await flow('code: after a change of the cart the former amount is named, also after a reload and when it is cleared', {}, async (page) => {
  await add(page);
  await toPay(page);
  await tap(page, 'method-VietQR');
  await page.waitForSelector('.qr');
  const former = await code(page);
  await look(page, 1300);
  assert.doesNotMatch(await text(page), /Đã hiện mã/);
  await tap(page, 'back');
  await add(page);
  await toPay(page);
  assert.match(await text(page), /Đã hiện mã với số tiền 18\.000/);
  await tap(page, 'method-VietQR');
  await page.waitForSelector('.qr');
  assert.notEqual(await code(page), former);
  await page.reload();
  await page.waitForSelector('.due-amount');
  assert.match(await text(page), /Đã hiện mã với số tiền 18\.000/);
  await toCart(page);
  await tap(page, 'clear');
  await look(page, 200);
  assert.match(await text(page, '#toast'), /Khách có thể đã chuyển/);
});

await flow('code: its number is given to nobody else when the cart is cleared', {}, async (page) => {
  await add(page);
  await toPay(page);
  await tap(page, 'method-VietQR');
  await page.waitForSelector('.qr');
  const number = await note(page);
  await toCart(page);
  await tap(page, 'clear');
  await look(page);
  assert.notEqual(await page.evaluate(() => fakeTill.nextNumber()), number);
});

/* ---------- returns ---------- */

await flow('return: "I have transferred the money" is unsaid when the refund changes', { query: '?manager=1' }, async (page) => {
  await add(page);
  await add(page);
  await toPay(page);
  await finish(page);
  await page.evaluate(() => { location.hash = `#/return/${fakeTill.stored[0].id}`; });
  const more = '.return-lines .stepper button:last-child';
  await press(page, more);
  await tap(page, 'm-VietQR');
  await page.locator('[data-focus=sent]').check();
  await press(page, more);
  await page.waitForFunction(() => /36\.000/.test(document.querySelector('.return-foot').innerText));
  assert.equal(await page.locator('[data-focus=sent]').isChecked(), false);
});

await flow('return: a receipt that differs gives back what the server has', { query: '?differs=1&manager=1' }, async (page) => {
  await page.evaluate(() => { location.hash = `#/receipt/${fakeTill.stored[0].id}`; });
  await page.waitForSelector('.differs');
  assert.match(await text(page, '.differs'), /141\.800[\s\S]*109\.800/);
  await tap(page, 'take-back');
  await tap(page, 'all');
  await page.waitForSelector('[data-focus=refund]');
  assert.match(await text(page, '.return-foot'), /109\.800/);
});

/* ---------- people, shifts and registers ---------- */

await flow('the name comes first', { query: '?phase=confirm-user' }, async (page) => {
  assert.match(await text(page, 'h1'), /Nguyễn Thị Lan/);
  await go(page, 'receipts');
  await look(page);
  assert.equal(await count(page, '.tile, .row, [data-focus=menu]'), 0);
  await go(page, '');
  await tap(page, 'me-yes');
  await page.waitForSelector('.tile');
});

await flow('"this is not me" signs out', { query: '?phase=confirm-user' }, async (page) => {
  await tap(page, 'me-no');
  await page.waitForSelector('#main.screen-signIn');
});

await flow('receipts that are not mine: kept, asked no more, and mine after all', { query: '?unsigned=2' }, async (page) => {
  await tap(page, 'unsigned-no');
  await look(page);
  assert.equal(await count(page, '[data-focus=unsigned-no]'), 0);
  await tap(page, 'status');
  await tap(page, 'denied-yes');
  await page.waitForFunction(() => fakeTill.stored.every((r) => r.sync === 'sent'));
});

await flow('closing: typing survives a change of the till, and nothing hints at the expected amount', { query: '?history=5' }, async (page) => {
  await go(page, 'close');
  await tap(page, 'start');
  await page.fill('#counted', '900000');
  await set(page, { online: false });
  assert.equal(await page.inputValue('#counted'), '900.000');
  await set(page, { online: true });
  await tap(page, 'save-count');
  await tap(page, 'close-now');
  await look(page);
  assert.doesNotMatch(await text(page, '#app'), /Phải có|Thiếu|Dư/);
});

await flow('register: taking one from another device warns first', { query: '?phase=no-register&manager=1' }, async (page) => {
  await press(page, '.choice');
  await page.waitForSelector('dialog[open]');
  assert.match(await text(page, 'dialog'), /trùng số/);
  await press(page, 'dialog .primary');
  await page.waitForSelector('#opening-cash');
});

await flow('register: unsent receipts are named and led to', { query: '?phase=no-register&manager=1&registerKept=1&waiting=2' }, async (page) => {
  await press(page, '.choice >> nth=1');
  await page.waitForSelector('[data-focus=go-status]');
  assert.match(await text(page), /Còn 2 phiếu của quầy K2/);
  await tap(page, 'go-status');
  await page.waitForSelector('.status-card');
});

await flow('newer files: reload when idle, once, and only asked for during an order', {}, async (page) => {
  await page.evaluate(() => { window.former = true; });
  await Promise.all([page.waitForEvent('load'), page.evaluate(() => { setTimeout(() => fakeTill.set({ outdated: 'ready' }), 50); })]);
  await page.waitForSelector('.tile');
  await page.evaluate(() => { window.former = true; sessionStorage.removeItem('astra-pos.renewed'); });
  await add(page);
  await set(page, { outdated: 'ready' });
  await look(page);
  assert.ok(await page.evaluate(() => window.former));
  assert.match(await text(page, '#banner'), /thực đơn mới/);
});

/* ---------- the start ---------- */

const again = '#load-again, [data-focus=start-again]';
const signInPage = (page) => page.waitForSelector('.screen-signIn .btn');

for (const [file, how] of [['app.js', 'held'], ['store.js', 'held'], ['pos.css', 'held'], ['cart.js', 'refused']]) {
  const world = await serveRealTill();
  await flow(`start: ${file} ${how} is told, with a way to try again`, { world, locale: file === 'store.js' ? 'en-GB' : 'vi-VN' }, async (page, context) => {
    await context.route('**/sw.js', (route) => route.abort());   // its copy of the files would hide the fault
    world[how === 'held' ? 'hold' : 'gone'] = file;
    await page.goto(world.url, { waitUntil: 'commit' });
    await page.waitForSelector(again, { timeout: 15_000 });
    assert.match(await text(page), file === 'store.js' ? /could not be loaded/ : /Chưa mở được/);
    if (how === 'held') await world.release();   // late, it still counts
    else { world.gone = ''; await page.click(again); }
    await signInPage(page);
    assert.equal(await count(page, again), 0);
  });
  world.close();
}

for (const [locale, says, other] of [
  ['vi-VN', /không an toàn.*https.*localhost.*quản trị viên/s, /not secure.*https.*localhost.*administrator/s],
  ['en-GB', /not secure.*https.*localhost.*administrator/s, /không an toàn.*https.*localhost.*quản trị viên/s],
]) {
  const world = await serveRealTill();
  await flow(`start: an address that is not secure is told before anybody taps, ${locale}`, { world, locale }, async (page) => {
    const asked = [];
    page.on('request', (request) => { if (!new URL(request.url()).pathname.startsWith('/pos/')) asked.push(request.url()); });
    const address = new URL(world.url);
    address.hostname = 'till.test';
    await page.goto(address.href);
    await page.waitForSelector('#main h1');
    assert.equal(await page.evaluate(() => window.isSecureContext), false);
    assert.match(await text(page), says);
    assert.ok((await text(page)).includes(address.origin));
    assert.equal(await count(page, '#main .btn'), 1);   // the other language, and no way to a sign-in that cannot work
    await tap(page, 'language');
    assert.match(await text(page), other);
    await look(page, 11_000);   // no watch over the start replaces it later
    assert.match(await text(page), other);
    assert.deepEqual(asked, []);
  });
  await flow(`start: the same till at a secure address offers to sign in, ${locale}`, { world, locale }, async (page) => {
    await page.goto(world.url);
    await signInPage(page);
    assert.doesNotMatch(await text(page), /https/);
  });
  world.close();
}

{
  const world = await serveRealTill();
  await flow('start: a storage that does not answer is told, and still waited for', { world }, async (page) => {
    await page.addInitScript(() => {
      const open = indexedDB.open.bind(indexedDB);
      const waiting = [];
      window.answer = () => { for (const go of waiting.splice(0)) go(); };
      IDBFactory.prototype.open = (...what) => {
        const request = {};
        waiting.push(() => {
          const real = open(...what);
          Object.defineProperties(request, { result: { get: () => real.result }, error: { get: () => real.error }, transaction: { get: () => real.transaction } });
          for (const event of ['onupgradeneeded', 'onerror', 'onsuccess', 'onblocked']) real[event] = (e) => request[event]?.(e);
        });
        return request;
      };
    });
    await page.goto(world.url);
    await page.waitForSelector('[data-focus=start-again]', { timeout: 15_000 });
    assert.match(await text(page), /Bộ nhớ của máy chưa trả lời/);
    await page.evaluate(() => window.answer());
    await signInPage(page);
  });
  world.close();
}

/* ---------- the real till: a day with a bad connection ---------- */

async function signIn(page, world, who) {
  world.who = who;
  await press(page, '.screen-signIn .btn');
  await tap(page, 'me-yes');
}

async function signOut(page) {
  await tap(page, 'menu');
  await press(page, '.menu-row >> nth=-1');
  await look(page);
  if (await count(page, 'dialog[open] .primary')) await page.locator('dialog[open] .primary').click();
  await signInPage(page);
}

async function buy(page) {
  await press(page, '[data-item=LATTE]');
  await press(page, 'label:has-text("Vừa")');
  await press(page, 'label:has-text("Ít đá")');
  await press(page, '.dialog-footer .btn:first-child');
  await finish(page);
}

/** A manager binds the device, and the cashier An opens a shift. */
async function openShop(page, world) {
  await page.goto(world.url);
  await signIn(page, world, 'mai');
  await press(page, '.choice');
  await page.waitForSelector('#opening-cash');
  await signOut(page);
  await signIn(page, world, 'an');
  await page.fill('#opening-cash', '500000');
  await press(page, '.btn.big');
  await page.waitForSelector('.tile');
}

const until = async (what, ready) => {
  for (let i = 0; i < 180; i++) { if (ready()) return; await new Promise((resolve) => { setTimeout(resolve, 500); }); }
  throw new Error(`never: ${what}`);
};

async function realFlow(name, run, locale = 'vi-VN') {
  if (!name.includes(only)) return;
  const world = await serveRealTill();
  await flow(name, { world, size: 'tablet', locale }, async (page, context) => { await openShop(page, world); return run(page, world, context); });
  world.close();
}

await realFlow('real till: sales without a connection arrive once each, and the shift closes', async (page, world) => {
  await buy(page);
  await until('the first sale', () => world.receipts().length === 1);
  await page.evaluate(() => navigator.serviceWorker.ready);
  await look(page, 2500);
  world.down = true;
  for (let i = 0; i < 2; i++) { await tap(page, 'new'); await buy(page); }
  await page.reload();
  await page.waitForSelector('.receipt-page');
  await go(page, '');
  await buy(page);
  assert.match(await text(page, '.chip'), /3/);
  world.down = false;
  await until('all sales', () => world.receipts().length === 4);
  assert.equal(new Set(world.receipts().map((r) => r.data.receipt_number)).size, 4);
  await page.waitForFunction(() => /Có mạng/.test(document.querySelector('.chip').innerText), null, { timeout: 90_000 });
  await go(page, 'close');
  await tap(page, 'start');
  await page.fill('#counted', '720000');
  await tap(page, 'save-count');
  await tap(page, 'close-now');
  await page.waitForSelector('h1:has-text("Đã đóng ca")');
  assert.match(await text(page), /khớp/i);
});

for (const locale of ['vi-VN', 'en-GB']) {
  await realFlow(`real till: a test invoice of a sale and of its return is no real one, also on another device, ${locale}`, async (page, world) => {
    await buy(page);
    await until('the sale', () => world.receipts().length === 1);
    const other = await browser.newContext({ viewport: SIZES.tablet, locale });   // which never saw the sale
    try {
      const second = await other.newPage();
      second.setDefaultTimeout(30_000);
      await second.goto(world.url);
      await signIn(second, world, 'mai');
      await press(second, '.choice:has-text("K1")');
      await second.fill('#opening-cash', '500000');
      await press(second, '.btn.big');
      await second.waitForSelector('.tile');
      const sale = world.receipts()[0].name;
      await go(second, `return/${sale}`);
      await tap(second, 'all');
      await tap(second, 'm-Cash');
      await tap(second, 'refund');
      await press(second, 'dialog[open] .primary');
      await until('the return', () => world.returns().length === 1);
      const back = world.returns()[0].name;
      for (const status of ['Issued (test)', 'Refused', 'Issued']) {
        for (const id of [sale, back]) world.server.put('shop', 'PosInvoice', id, { status, number: INVOICE.number, lookup_code: INVOICE.lookup });
        for (const [where, id] of [[page, sale], [second, sale], [second, back]]) {
          await go(where, 'receipts');
          await where.waitForSelector('.screen-receipts');
          await go(where, `receipt/${id}`);
          await where.waitForSelector('.screen-receipt [data-focus=print]');
          await look(where, 1500);
          await seesInvoice(where, status, locale);
        }
      }
    } finally {
      await other.close();
    }
  }, locale);
}

await realFlow('real till: no buyer of a cleared cart reaches the server', async (page, world) => {
  await add(page);
  await toPay(page);
  await setBuyer(page, 'Khách A');
  await tap(page, 'back');
  await tap(page, 'clear');
  await buy(page);
  await until('the sale', () => world.receipts().length === 1);
  assert.doesNotMatch(JSON.stringify(world.receipts()[0]), /Khách A/);
});

await realFlow('real till: another cashier can leave, and the one with the money goes on', async (page, world) => {
  await partPaid(page);
  await page.evaluate(() => sessionStorage.clear());   // the tab was closed with the cart open
  await page.goto('about:blank');
  await page.goto(world.url);
  await page.waitForSelector('.tile, .pay');
  world.who = 'binh';
  await tap(page, 'banner');
  await tap(page, 'me-yes');
  await page.waitForSelector('.settle li');
  assert.match(await text(page), /hãy đăng xuất để An đăng nhập/);
  await signOut(page);
  await signIn(page, world, 'an');
  await page.waitForSelector('.tile, .pay');
  await go(page, 'pay');
  await page.waitForSelector('.paid li');
  await finish(page);
  await until('the sale', () => world.receipts().length === 1);
  assert.deepEqual(world.receipts()[0].data.payments.map((p) => Number(p.amount)), [10_000, 8_000]);
});

await realFlow('real till: a returned part of An is not used up by a manager', async (page, world) => {
  await partPaid(page);
  await page.evaluate(() => sessionStorage.clear());   // the tab was closed with the cart open
  await page.goto('about:blank');
  await page.goto(world.url);
  await page.waitForSelector('.tile, .pay');
  await tap(page, 'banner');
  await page.waitForSelector('[data-focus=me-yes]');
  await tap(page, 'me-no');
  await signInPage(page);
  await signIn(page, world, 'mai');
  await page.waitForSelector('.settle li');
  assert.match(await text(page), /An/);
  await tap(page, 'given-0');
  await page.waitForSelector('h1:has-text("đang mở ca")');
});

/** A manager gives back the only sale, with something in the way of the last request. */
async function takeBack(page, world, fault) {
  await buy(page);
  await until('the sale', () => world.receipts().length === 1);
  await tap(page, 'new');
  await signOut(page);
  await signIn(page, world, 'mai');
  await page.waitForSelector('h1:has-text("đang mở ca")');
  await go(page, 'receipts');
  await press(page, '.row');
  await tap(page, 'take-back');
  await tap(page, 'all');
  await tap(page, 'm-Cash');
  let first = true;
  world.fault = ({ submits }) => { if (!submits || !first) return null; first = false; return fault; };
  await tap(page, 'refund');
  await press(page, 'dialog .primary');
  await page.waitForSelector('h1:has-text("Chưa biết")');
  assert.match(await text(page), /Đừng trả tiền cho khách/);
  assert.equal(await count(page, '.big-sum, [data-focus=print]'), 0);
}

for (const [fault, saved] of [['lost', 0], ['unanswered', 1]]) {
  await realFlow(`real till: a return whose request is ${fault} hands out money only when it is known`, async (page, world) => {
    await takeBack(page, world, fault);
    assert.equal(world.returns().length, saved);
    await page.reload().catch(() => { /* without a connection the service worker answers */ });
    await page.waitForSelector('h1:has-text("Chưa biết")');
    world.down = false;
    await page.waitForSelector('.big-sum', { timeout: 90_000 });
    assert.equal(world.returns().length, 1);
  });
}

await realFlow('real till: a return that is refused for good is not saved', async (page, world) => {
  await takeBack(page, world, 'lost');
  world.fault = ({ submits }) => (submits ? { status: 422, body: { error: 'validation', code: 'validation.failed', details: [{ code: 'pos.return.too-many-pieces', field: 'lines', message: 'đã trả nhiều hơn số đã bán' }] } } : null);
  world.down = false;
  await page.waitForSelector('h1:has-text("không được nhận")', { timeout: 90_000 });
  assert.match(await text(page), /chưa được lưu/);
  assert.equal(world.returns().length, 0);
});

await realFlow('real till: a return that may be saved is not called refused', async (page, world) => {
  await takeBack(page, world, 'unanswered');
  world.fault = () => ({ status: 403, body: { error: 'không có quyền', code: 'permission.create' } });
  world.down = false;
  await page.waitForSelector('h1:has-text("chưa xác nhận")', { timeout: 90_000 });
  assert.doesNotMatch(await text(page), /chưa được lưu/);
  world.fault = () => null;
  await tap(page, 'check');
  await page.waitForSelector('.big-sum', { timeout: 90_000 });
  assert.equal(world.returns().length, 1);
});

await browser.close();
fake.server.close();
if (failed.length) { console.log(`\n${failed.length} failed:\n  ${failed.join('\n  ')}`); process.exitCode = 1; } else console.log('all passed');
