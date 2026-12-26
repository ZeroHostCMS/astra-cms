import assert from 'node:assert/strict';
import test from 'node:test';
import { World, cash, latte, oneLatte, sellingWorld } from './fake-device.js';
import { fingerprint } from './fake-server.js';

const code = (wanted) => (e) => { assert.equal(e.code, wanted, e.stack); assert.ok(e.message); return true; };
const names = (docs) => docs.map((d) => d.data.receipt_number).sort();
const posts = (server) => server.requests.filter((r) => r.method === 'POST' && r.path === '/api/doc/PosSale');
const isLate = (r) => typeof r.body === 'string' && r.body.includes('"late":true');

test('a manager binds the device, a cashier signs in, opens a shift and sells', async () => {
  const { world, tab, server } = await sellingWorld();
  const { state } = tab.till;
  assert.equal(state.phase, 'selling');
  assert.deepEqual(state.user, { id: 'u-an', name: 'An', tenant: 'shop', tenants: ['other', 'shop'], roles: ['cashier'], manager: false });
  assert.deepEqual(state.bank, { bin: '970436', account: '123', holder: 'CONG TY' });
  assert.equal(state.book.items.length, 2);
  const receipt = await tab.till.sell(oneLatte());
  assert.equal(receipt.printedNumber, 'K1-261225-0001');
  assert.equal(receipt.sync, 'waiting');
  assert.equal(receipt.payments[0].change, 45_000);
  assert.deepEqual([receipt.lines[0].title, receipt.lines[0].optionTitles], ['Latte', ['Lớn']]);
  await world.settle();
  assert.deepEqual(names(server.receipts()), ['K1-261225-0001']);
  assert.equal((await tab.till.receipts())[0].sync, 'sent');
  assert.equal(tab.till.state.outbox.waiting, 0);
});

test('five sales without a connection, a reload in between, and then each is on the server once', async () => {
  const { world, tab, server } = await sellingWorld();
  server.fault = () => 'down';
  for (let i = 0; i < 3; i++) await tab.till.sell(oneLatte());
  const next = await tab.reload();
  assert.equal(next.till.state.phase, 'selling');
  assert.equal(next.till.state.online, false);
  for (let i = 0; i < 2; i++) await next.till.sell(oneLatte());
  await world.settle();
  assert.equal(next.till.state.outbox.waiting, 5);
  server.fault = () => null;
  await world.advance(120_000);
  assert.deepEqual(names(server.receipts()), [1, 2, 3, 4, 5].map((n) => `K1-261225-000${n}`));
});

test('an answer that is lost after the server has saved leads to the same request again', async () => {
  const { world, tab, server } = await sellingWorld();
  server.fault = (r) => (r.path.startsWith('/api/doc/PosSale') ? 'lost' : null);
  await tab.till.sell(oneLatte());
  await world.settle();
  assert.equal(server.receipts().length, 1);
  assert.equal(tab.till.state.outbox.waiting, 1);
  server.fault = () => null;
  await world.advance(120_000);
  const [first, second] = posts(server);
  assert.equal(second.body, first.body);
  assert.equal(server.receipts().length, 1);
  assert.equal(tab.till.state.outbox.waiting, 0);
});

test('a sale that cannot be stored is not a sale, and uses no number', async () => {
  const { tab, server, device, world } = await sellingWorld();
  device.full = true;
  await assert.rejects(tab.till.sell(oneLatte()), code('till.storage-failed'));
  device.full = false;
  assert.equal((await tab.till.sell(oneLatte())).printedNumber, 'K1-261225-0001');
  await world.settle();
  assert.equal(server.receipts().length, 1);
});

test('the number, the counter and the request are stored together before the sale is given out', async () => {
  let given = 0;
  // The tab dies after every possible number of steps; whatever is left on the device must agree with itself.
  for (let steps = 1; steps < 40; steps++) {
    const { tab, device } = await sellingWorld();
    tab.dieIn = steps;
    const receipt = await Promise.race([tab.till.sell(oneLatte()), tab.died]);
    const counter = device.data.counters.get('shop/K1/2026-12-25') ?? 0;
    const kept = [...device.records('outbox'), ...device.records('sent')];
    assert.equal(kept.length, counter, `after ${steps} steps`);
    if (receipt) {
      given++;
      assert.equal(kept[0].id, receipt.id);
    }
  }
  assert.ok(given > 0 && given < 39, 'some died before the sale and some after it');
});

test('two tabs never give out one number', async () => {
  const { world, tab, server, device } = await sellingWorld();
  const other = await device.open(undefined, new Map(tab.session));
  await world.settle();
  const receipts = await Promise.all(Array.from({ length: 20 }, (_, i) => (i % 2 ? tab : other).till.sell(oneLatte())));
  assert.equal(new Set(receipts.map((r) => r.printedNumber)).size, 20);
  await world.advance(60_000);
  assert.equal(server.receipts().length, 20);
  assert.equal(posts(server).length, 20, 'only one tab sends');
});

test('the same cart is sold once', async () => {
  const { world, tab, server } = await sellingWorld();
  const sale = { ...oneLatte(), key: 'c-1' };
  const [a, b] = await Promise.all([tab.till.sell(sale), tab.till.sell(sale)]);
  assert.equal(a.id, b.id);
  await world.settle();
  const again = await (await tab.reload()).till.sell(sale);
  assert.equal(again.id, a.id);
  assert.equal(server.receipts().length, 1);
  const [last] = world.device.tabs;
  assert.equal((await last.till.sold('c-1')).id, a.id);
  assert.equal(await last.till.sold('c-2'), null);
});

test('one refused sale needs attention and does not hold up the others', async () => {
  const { world, tab, server } = await sellingWorld();
  server.fault = () => 'down';
  const bad = await tab.till.sell(oneLatte());
  await tab.till.sell(oneLatte());
  server.fault = (r) => (r.headers['Idempotency-Key'] !== bad.id ? null
    : { status: 422, body: { code: 'validation.failed', error: 'validation', errors: [], details: [{ code: 'pos.sale.line-differs', field: 'lines[0].net', message: 'câu của máy chủ' }] } });
  await world.advance(120_000);
  assert.equal(server.receipts().length, 1);
  assert.deepEqual(tab.till.state.outbox, { waiting: 0, attention: 1, overdue: 0, others: [], unconfirmed: null, denied: null });
  const shown = await tab.till.receipt(bad.id);
  assert.deepEqual([shown.sync, shown.error.code, shown.error.message], ['attention', 'pos.sale.line-differs', 'câu của máy chủ']);
  await assert.rejects(tab.till.startCounting(), code('till.outbox-not-empty'));
  server.fault = () => null;
  await tab.till.retry(bad.id);
  assert.equal(server.receipts().length, 2);
});

test('an error in the server repeats one sale later and lets the next one through', async () => {
  const { world, tab, server } = await sellingWorld();
  server.fault = () => 'down';
  const bad = await tab.till.sell(oneLatte());
  await tab.till.sell(oneLatte());
  server.fault = (r) => (r.headers['Idempotency-Key'] === bad.id ? { status: 500, body: '<html>oops' } : null);
  await world.advance(120_000);
  assert.equal(server.receipts().length, 1);
  assert.equal(tab.till.state.outbox.waiting, 1);
  server.fault = () => null;
  await world.advance(300_000);
  assert.equal(server.receipts().length, 2);
});

test('503 with Retry-After repeats the same request, no sooner', async () => {
  const { world, tab, server } = await sellingWorld();
  let busy = true;
  let tries = 0;
  server.fault = (r) => {
    if (r.path !== '/api/doc/PosSale' || r.method !== 'POST') return null;
    tries++;
    return busy ? { status: 503, headers: { 'Retry-After': '20' }, body: { error: 'x', code: 'pos.sale.busy', params: {} } } : null;
  };
  await tab.till.sell(oneLatte());
  await world.settle();
  await world.advance(10_000);
  assert.equal(tries, 1);
  assert.equal(tab.till.state.online, true);
  busy = false;
  await world.advance(11_000);
  assert.equal(server.receipts().length, 1);
});

test('what is no answer of the server is taken for no answer', async () => {
  const { world, tab, server } = await sellingWorld();
  const strangers = [{ status: 200, body: '<html>Wi-Fi</html>' }, { status: 502, body: 'Bad gateway' }, { status: 403, body: '<html>' }, { status: 404, body: 'default backend' }];
  for (const answer of strangers) {
    server.fault = () => answer;
    await tab.till.sell(oneLatte());
    await world.advance(70_000);
    assert.equal(tab.till.state.online, false, `status ${answer.status}`);
    assert.equal(tab.till.state.outbox.attention, 0);
  }
  server.fault = () => null;
  await world.advance(120_000);
  assert.equal(server.receipts().length, strangers.length);
});

test('an answer that does not hold the receipt, or that says the server is in trouble, leaves the sale waiting', async () => {
  const { world, tab, server } = await sellingWorld();
  const answers = [{ status: 200, body: { ok: true } }, { status: 201, body: { name: 'another', docstatus: 1, data: {} } }, { status: 503, body: { code: 'some.trouble', error: 'x' } },
    { status: 500, body: { code: 'internal', error: 'x' } }, { status: 429, body: { code: 'slow.down', error: 'x' } }];
  for (const answer of answers) {
    server.fault = (r) => (r.method === 'POST' ? answer : null);
    await tab.till.sell(oneLatte());
    await world.advance(70_000);
    const { waiting, attention } = tab.till.state.outbox;
    assert.deepEqual([waiting, attention], [answers.indexOf(answer) + 1, 0], JSON.stringify(answer));
  }
  server.fault = () => null;
  await world.advance(400_000);
  assert.equal(server.receipts().length, answers.length);
});

test('a receipt that the server cannot take now holds up no other', async () => {
  const { world, tab, server } = await sellingWorld();
  let stuck = null;
  server.fault = (r) => {
    if (r.method !== 'POST') return null;
    stuck ??= r.headers['Idempotency-Key'];
    return r.headers['Idempotency-Key'] === stuck ? { status: 500, body: { code: 'internal', error: 'x' } } : null;
  };
  await tab.till.sell(oneLatte());
  await world.settle();
  for (let sent = 1; sent <= 3; sent++) {
    await tab.till.sell(oneLatte());
    await world.settle();
    assert.equal(server.receipts().length, sent, 'at once, while the first one pauses');
  }
  assert.equal(tab.till.state.outbox.waiting, 1);
});

test('a cart that comes back after a crash at any step is never sold twice', async () => {
  let crashes = 0;
  for (let step = 1; step < 80; step++) {
    const { world, tab, server } = await sellingWorld();
    const sale = { ...oneLatte(), key: 'cart' };
    tab.dieIn = step;
    tab.till.sell(sale).catch(() => { });
    await world.settle();
    if (tab.dead) crashes++;
    const next = await world.device.open(undefined, tab.session);
    await world.settle();
    // What the screen does with a cart that it finds.
    if (!await next.till.sold('cart')) await next.till.sell(sale);
    await world.advance(400_000);
    assert.equal(server.receipts().length, 1, `died at step ${step}`);
    next.kill();
  }
  assert.ok(crashes > 10, `${crashes} crashes`);
});

test('nobody is signed in by an address that this tab did not ask for', async () => {
  const world = new World();
  const tab = await world.device.open();
  const form = await tab.toForm();
  const url = new URL(world.server.authorize(form.assigned, 'binh'));
  url.searchParams.set('state', 'of-somebody-else');
  form.kill();
  const back = await world.device.open(url.href, form.session);
  await world.settle();
  assert.equal(back.till.state.phase, 'signed-out');
  assert.equal(back.till.state.problem.code, 'till.sign-in-failed');
  assert.ok(!back.url.includes('code='));
});

test('a sale for a shift that was closed meanwhile is sent as late, and every repeat is the late one', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.fault = () => 'down';
  const receipt = await tab.till.sell(oneLatte());
  server.closeShift(server.all('shop', 'PosShift')[0].name);
  // The late version is lost on its way back, after the server has saved it.
  server.fault = (r) => (isLate(r) ? 'lost' : r.method === 'GET' && r.path.startsWith('/api/doc/PosSale/') ? 'down' : null);
  await world.advance(120_000);
  assert.equal(JSON.parse(device.records('outbox')[0].lateBody).late, true);
  server.fault = () => null;
  await world.advance(120_000);
  assert.deepEqual(names(server.receipts()), [`${receipt.printedNumber}-L`]);
  const late = posts(server).filter(isLate);
  assert.ok(late.length > 1 && late.every((r) => r.body === late[0].body));
  assert.equal((await tab.till.receipts())[0].late, true);
  assert.equal(tab.till.state.phase, 'no-shift', 'the till has learned that the shift is closed');
});

test('late is stored before the late version is sent', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.fault = () => 'down';
  await tab.till.sell(oneLatte());
  server.closeShift(server.all('shop', 'PosShift')[0].name);
  let stored;
  server.fault = (r) => {
    if (isLate(r)) stored = device.records('outbox')[0].lateBody === r.body;
    return null;
  };
  await world.advance(120_000);
  assert.equal(stored, true);
});

test('a key used for other content is looked up before anybody is bothered', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.fault = () => 'down';
  const mine = await tab.till.sell(oneLatte());
  const lost = await tab.till.sell(oneLatte());
  // The first is on the server in its late version, the second under its key as something else.
  const record = device.data.outbox.get(mine.id);
  server.closeShift(record.shift);
  server.sale('shop', { ...JSON.parse(record.body), late: true }, { id: 'u-an' }, mine.id, true, 'the late version');
  server.keys.set(`shop/${lost.id}`, 'something else');
  server.fault = () => null;
  await world.advance(120_000);
  assert.equal((await tab.till.receipt(mine.id)).sync, 'sent');
  const shown = await tab.till.receipt(lost.id);
  assert.deepEqual([shown.sync, shown.error.code], ['attention', 'doc.idempotency.conflict']);
  const sentSoFar = posts(server).length;
  await world.advance(3_600_000);
  assert.equal(posts(server).length, sentSoFar, 'and never repeated by itself');
});

/** Puts something under the name of a stored sale, as somebody with the right to do so could. */
function instead(server, record, change) {
  const body = { ...JSON.parse(record.body), late: true };
  change(body);
  server.sale('shop', body, { id: 'u-mai', manager: true }, record.id, true, 'sent by somebody else');
}

const DIFFERENT = {
  'another payment': (b) => { b.payments = [{ method: 'VietQR', amount: 55_000, confirmed: true }]; },
  'another option': (b) => { b.lines[0].options = 'SIZE:M'; },
  'another item': (b) => { b.lines[0].item = 'BREAD'; },
  'the pieces and the price exchanged': (b) => { b.lines[0].quantity = 5; b.lines[0].unit_price = 11_000; },
  'a line more': (b) => { b.lines.push({ item: 'BREAD', quantity: 1, unit_price: 0, discount: 0, net: 0 }); },
  'another total': (b) => { b.total = 50_000; b.payments = [{ method: 'Cash', amount: 50_000, tendered: 100_000 }]; },
};

for (const [what, change] of Object.entries(DIFFERENT)) {
  test(`a receipt under whose name the server has ${what} is kept and shown, also after a reload and when a manager sends it`, async () => {
    const { world, tab, server, device } = await sellingWorld();
    server.fault = () => 'down';
    const sold = await tab.till.sell(oneLatte());
    const before = device.data.outbox.get(sold.id);
    instead(server, before, change);
    server.fault = () => null;
    await world.advance(120_000);
    const kept = (t) => {
      assert.equal(device.data.outbox.get(sold.id).body, before.body);
      assert.equal(device.records('sent').length, 0);
      assert.equal(t.till.state.outbox.attention + t.till.state.outbox.others.length, 1);
    };
    kept(tab);
    let next = await tab.reload();
    await world.advance(8 * 24 * 3600_000);
    kept(next);
    next = await (next.till.state.phase === 'signed-out' || next.till.state.signInNeeded ? next.signIn('an') : next);
    const [shown] = await next.till.receipts({ sync: 'attention' });
    assert.deepEqual([shown.id, shown.total, shown.error.code], [sold.id, 55_000, 'doc.idempotency.conflict']);
    await next.till.retry(sold.id);
    kept(next);
    next = await next.signIn('mai');
    assert.deepEqual(await next.till.sendFor('u-an'), { sent: 0, left: 1 });
    kept(next);
  });
}

test('after a conflict the receipt waits as long as it cannot be looked up', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.fault = () => 'down';
  const sold = await tab.till.sell(oneLatte());
  instead(server, device.data.outbox.get(sold.id), () => { });
  server.fault = (r) => (r.path === `/api/doc/PosSale/${sold.id}` ? { status: 503, body: { code: 'x', error: 'x' } } : null);
  await world.advance(120_000);
  assert.deepEqual([tab.till.state.outbox.waiting, tab.till.state.outbox.attention], [1, 0]);
  server.fault = () => null;
  await world.advance(400_000);
  assert.equal((await tab.till.receipt(sold.id)).sync, 'sent', 'the same content, but for being late');
});

test('the number promised for a transfer is the one of the receipt, after a reload, a cancelled payment and beside another tab', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.fault = () => 'down';
  const other = await device.open(undefined, new Map(tab.session));
  const promised = await tab.till.reserveNumber('a');
  assert.equal(promised, 'K1-261225-0001');
  const theirs = await other.till.reserveNumber('b');
  const cashSale = await other.till.sell({ ...oneLatte(), key: 'c' });
  assert.deepEqual([theirs, cashSale.printedNumber], ['K1-261225-0002', 'K1-261225-0003']);
  assert.equal(await tab.till.reserveNumber('a'), promised, 'the payment was cancelled and begun again');
  const next = await tab.reload();
  assert.equal(await next.till.reserveNumber('a'), promised);
  assert.equal((await next.till.sell({ ...oneLatte(), key: 'a' })).printedNumber, promised);
  assert.equal(await next.till.reserveNumber('a'), promised, 'also once it is sold');
  // Given up. That customer may still pay, so nobody else gets a receipt with the number of their transfer.
  await other.till.releaseNumber('b');
  await next.till.releaseNumber('a');
  assert.equal((await next.till.sell({ ...oneLatte(), key: 'd' })).printedNumber, 'K1-261225-0004');
  assert.equal(await next.till.reserveNumber('b'), 'K1-261225-0005');
  assert.equal((await next.till.sell({ ...oneLatte(), key: 'b' })).printedNumber, 'K1-261225-0005');
  server.fault = () => null;
  await world.advance(400_000);
  assert.deepEqual(names(server.receipts()).sort(), [1, 3, 4, 5].map((n) => `K1-261225-000${n}`));
});

test('a promise that dies with its tab at any step loses no number and gives none out twice', async () => {
  for (let step = 1; step < 40; step++) {
    const { world, tab, server, device } = await sellingWorld();
    tab.dieIn = step;
    const promised = await Promise.race([tab.till.reserveNumber('a'), tab.died]);
    tab.kill();
    const next = await device.open(undefined, tab.session);
    await next.till.sell({ ...oneLatte(), key: 'b' });
    const mine = await next.till.reserveNumber('a');
    if (promised) assert.equal(mine, promised, `step ${step}`);
    await next.till.sell({ ...oneLatte(), key: 'a' });
    await world.advance(120_000);
    assert.deepEqual(names(server.receipts()).sort(), ['K1-261225-0001', 'K1-261225-0002'], `step ${step}`);
    next.kill();
  }
});

/** Counts and closes the shift that is open. */
async function close(tab) {
  await tab.till.startCounting();
  await tab.till.count(500_000);
  await tab.till.closeShift();
}

test('a promise is kept in the next shift of the day', async () => {
  const { world, tab, server } = await sellingWorld();
  const promised = await tab.till.reserveNumber('old');
  await tab.till.sell(oneLatte());
  await world.settle();
  await close(tab);
  await tab.till.openShift({ openingCash: 0 });
  assert.equal(await tab.till.reserveNumber('old'), promised);
  assert.equal((await tab.till.sell({ ...oneLatte(), key: 'old' })).printedNumber, promised);
  await world.settle();
  assert.equal(server.receipts().length, 2);
});

test('a promise is void once another device has had the register', async () => {
  const { world, tab, server } = await sellingWorld();
  await tab.till.reserveNumber('old');
  await close(tab);
  server.put('shop', 'PosSale', 'elsewhere', { printed_number: 'K1-261225-0001', receipt_number: 'K1-261225-0001', register: 'K1', business_date: '2026-12-25', shift: 'x', lines: [], payments: [], total: 0 }, 'u-binh', 1);
  server.get('shop', 'PosRegister', 'K1').data.device = 'another';
  let next = await tab.signIn('mai');
  await next.till.bindRegister('K1');
  next = await next.signIn('an');
  await next.till.openShift({ openingCash: 0 });
  assert.equal(await next.till.reserveNumber('old'), 'K1-261225-0002');
  await next.till.sell({ ...oneLatte(), key: 'old' });
  await world.settle();
  assert.equal(next.till.state.outbox.attention, 0);
});

test('selling goes on when the session has ended, and sending waits for the cashier', async () => {
  const { world, tab, server } = await sellingWorld();
  server.sessionsEnd = true;
  await world.advance(16 * 60_000);
  assert.deepEqual([tab.till.state.phase, tab.till.state.signInNeeded, tab.till.state.user.name], ['selling', true, 'An']);
  assert.equal((await tab.till.sell(oneLatte())).sync, 'blocked');
  await assert.rejects(tab.till.startCounting(), code('till.sign-in'));
  // A tab that was closed has no session at all, and the shift is still there.
  tab.kill();
  let next = await world.device.open();
  assert.equal(next.till.state.phase, 'selling');
  await next.till.sell(oneLatte());
  server.sessionsEnd = false;
  next = await next.signIn('an');
  assert.equal(next.till.state.signInNeeded, false);
  await next.till.confirmReceipts(next.till.state.outbox.unconfirmed.ids);
  await world.settle();
  assert.equal(server.receipts().length, 2);
});

/** One sale that An made and two that somebody made in An's name after the browser was closed. */
async function madeInTheirName() {
  const { world, tab, server, device } = await sellingWorld();
  server.fault = () => 'down';
  const own = await tab.till.sell(oneLatte());
  tab.kill();
  const nobody = await device.open();
  const ids = [];
  for (const qty of [1, 2]) ids.push((await nobody.till.sell({ lines: latte(qty), payments: cash(55_000 * qty) })).id);
  await world.settle();
  assert.deepEqual([nobody.till.state.outbox.unconfirmed, nobody.till.state.outbox.waiting], [null, 3], 'nobody is there to ask');
  server.fault = () => null;
  await world.advance(400_000);
  assert.equal(server.receipts().length, 0);
  return { world, server, device, own, ids, nobody };
}
const onServer = (server) => server.receipts().map((r) => r.name).sort();

test('a sale made while nobody was signed in is sent only when the cashier says that it is theirs', async () => {
  const { world, server, device, own, ids, nobody } = await madeInTheirName();
  let tab = await nobody.signIn('an');
  await world.advance(400_000);
  assert.deepEqual(onServer(server), [own.id], 'what the cashier sold needs no question');
  assert.deepEqual(tab.till.state.outbox.unconfirmed, { ids, count: 2, total: 165_000 });
  assert.deepEqual((await tab.till.receipts({ ids })).map((r) => [r.id, r.sync]).sort(), [...ids].sort().map((id) => [id, 'blocked']));
  await tab.till.sync();
  await tab.till.retry(ids[0]);
  await assert.rejects(tab.till.startCounting(), code('till.outbox-not-empty'));
  tab = await tab.reload();   // the question is not answered by looking away
  await world.advance(400_000);
  assert.equal(server.receipts().length, 1);
  // A tab without a session sells one more while the question is on the screen: it was not asked about.
  const unseen = await (await device.open()).till.sell(oneLatte());
  await tab.till.confirmReceipts(ids);
  await world.settle();
  assert.deepEqual(onServer(server), [own.id, ...ids].sort());
  assert.deepEqual(tab.till.state.outbox.unconfirmed, { ids: [unseen.id], count: 1, total: 55_000 });
});

test('what the cashier denies stays, until a manager sends it or the cashier changes their mind', async () => {
  const { world, server, device, own, ids, nobody } = await madeInTheirName();
  let tab = await nobody.signIn('an');
  await tab.till.denyReceipts(ids);
  assert.deepEqual([tab.till.state.outbox.unconfirmed, tab.till.state.outbox.denied], [null, { ids, count: 2, total: 165_000 }]);
  tab = await tab.reload();
  await world.advance(8 * 24 * 3600_000);
  assert.equal(device.records('outbox').length, 2);
  tab = await tab.signIn('an');
  await tab.till.confirmReceipts([ids[0]]);
  await world.settle();
  assert.deepEqual(onServer(server), [own.id, ids[0]].sort());
  // Somebody else cannot answer for them.
  tab = await tab.signIn('binh');
  await tab.till.confirmReceipts(ids);
  assert.equal(device.data.outbox.get(ids[1]).unsigned, 'denied');
  await world.advance(400_000);
  assert.equal(server.receipts().length, 2);
  tab = await tab.signIn('mai');
  await world.advance(400_000);
  assert.equal(server.receipts().length, 2, 'nor does a manager by signing in');
  assert.deepEqual(await tab.till.sendFor('u-an'), { sent: 1, left: 0 });
  assert.deepEqual(onServer(server), [own.id, ...ids].sort());
});

test('a receipt that a manager could not send still needs the word of the cashier', async () => {
  const { world, server, own, ids, nobody } = await madeInTheirName();
  let tab = await nobody.signIn('an');
  await world.settle();
  await tab.till.denyReceipts(ids);
  tab = await tab.signIn('mai');
  server.fault = (r) => (r.method === 'POST' && r.path === '/api/doc/PosSale' ? 'down' : null);
  assert.deepEqual(await tab.till.sendFor('u-an'), { sent: 0, left: 2 });
  server.fault = () => null;
  tab = await tab.signIn('an');
  await world.advance(400_000);
  assert.deepEqual(onServer(server), [own.id]);
});

test('every sign-in asks for the password, and a reload asks for nothing', async () => {
  const { world, tab, server } = await sellingWorld();
  const next = await tab.reload();
  await world.advance(120_000);
  assert.deepEqual([next.till.state.signInNeeded, next.assigned], [false, null]);
  const form = await next.toForm();
  assert.equal(new URL(form.assigned).searchParams.get('prompt'), 'login');
  // Somebody took the question out of the address, and the last cashier's session answered.
  server.typedAgo = 3600;
  form.session.clear();
  const other = await (await form.reload()).signIn('an');
  assert.equal(other.till.state.signInNeeded, true);
  assert.equal(other.till.state.problem.code, 'till.sign-in-failed');
});

test('the last session is ended before the form, which would otherwise be tied to the last cashier', async () => {
  const { tab, server } = await sellingWorld();
  const token = (t) => JSON.parse(t.session.get('astra-pos.session')).id;
  const hint = () => server.farewells.at(-1).hint;
  let mine = token(tab);
  let form = await tab.toForm();
  assert.match(form.assigned, /\/auth\?/);
  assert.equal(hint(), mine, 'with the last ID token nobody is asked whether to sign out');
  assert.equal(form.session.get('astra-pos.session'), undefined, 'the tokens are of no use any more');
  // The cashier goes back from the form, and it is their shift.
  assert.deepEqual([form.till.state.phase, form.till.state.signInNeeded], ['selling', true]);
  // Signed out without a connection: the identity provider has not heard of it yet.
  let next = await form.signIn('an');
  server.fault = () => 'down';
  mine = token(next);
  await next.till.sync().catch(() => { });
  await next.till.signOut();
  server.fault = () => null;
  form = await next.toForm();
  assert.equal(hint(), mine);
  assert.equal(form.session.get('astra-pos.left'), undefined, 'used once');
  // Ended by the server, and then a closed tab, which leaves nothing.
  next = await form.signIn('an');
  mine = token(next);
  server.accepted.clear();
  server.refreshable.clear();
  await next.till.sync().catch(() => { });
  form = await next.toForm();
  assert.equal(hint(), mine);
  next = await form.signIn('an');
  next.session.clear();
  await (await next.reload()).toForm();
  assert.equal(hint(), null);
});

test('whoever signs in says first that it is them, and until then nothing is sold, shown or sent', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.fault = (r) => (r.path === '/api/doc/PosSale' ? 'down' : null);
  const mine = await tab.till.sell(oneLatte());
  await world.settle();
  server.fault = () => null;
  let next = await tab.identify('an');
  for (const again of [false, true]) {
    if (again) next = await next.reload();
    await world.advance(20 * 60_000);
    assert.deepEqual([next.till.state.phase, next.till.state.user.name], ['confirm-user', 'An']);
    const { till } = next;
    for (const no of [() => till.sell(oneLatte()), () => till.reserveNumber('a'), () => till.sync(), () => till.sendFor('u-an'), () => till.startCounting(), () => till.chooseTenant('other')]) {
      await assert.rejects(no(), code('till.wrong-phase'));
    }
    assert.equal(till.state.user.tenant, 'shop');
    assert.deepEqual(await till.receipts(), []);
    await assert.rejects(till.receipt(mine.id), code('till.receipt-unknown'));
    assert.equal(server.receipts().length, 0);
  }
  // It is somebody else. Nobody goes on in the name of An, also when the page is opened anew.
  const stranger = new Map(next.session);
  await next.till.signOut();
  assert.deepEqual([next.till.state.phase, next.till.state.user], ['signed-out', null]);
  next.kill();
  let other = await device.open(undefined, stranger);
  other.session.clear();
  other = await other.reload();
  assert.equal(other.till.state.phase, 'signed-out');
  next = await other.identify('an');
  await next.till.confirmUser();
  await world.settle();
  assert.equal(server.receipts().length, 1);
  assert.equal((await next.reload()).till.state.phase, 'selling', 'asked once');
});

test('a tab that is closed before anybody has said who they are leaves nobody to sell', async () => {
  const { tab } = await sellingWorld();
  let next = await tab.identify('binh');
  assert.equal(next.till.state.phase, 'confirm-user');
  next.session.clear();
  next = await next.reload();
  assert.deepEqual([next.till.state.phase, next.till.state.user], ['signed-out', null]);
});

test('a sale made in another shop while nobody was signed in is asked about as well', async () => {
  const { world, tab, server, device } = await sellingWorld();
  tab.session.clear();
  const nobody = await tab.reload();
  const sale = await nobody.till.sell(oneLatte());
  const next = await nobody.signIn('an', 'other');
  const { unconfirmed } = next.till.state.outbox;
  assert.deepEqual([next.till.state.user.tenant, unconfirmed.ids], ['other', [sale.id]]);
  assert.equal((await next.till.receipts({ ids: unconfirmed.ids })).length, 1);
  assert.equal((await next.till.receipts()).length, 0);
  await next.till.confirmReceipts(unconfirmed.ids);
  await world.settle();
  assert.deepEqual([server.receipts().length, device.records('outbox').length], [1, 0]);
});

test('a token that the server refuses early is renewed, and the sale is sent', async () => {
  const { world, tab, server } = await sellingWorld();
  server.accepted.clear();
  await tab.till.sell(oneLatte());
  await world.settle();
  assert.equal(server.receipts().length, 1);
});

test('another user never sends the sales of the cashier; a manager does when asked to', async () => {
  const { world, tab, server } = await sellingWorld();
  server.fault = () => 'down';
  for (let i = 0; i < 3; i++) await tab.till.sell(oneLatte());
  server.fault = () => null;
  tab.session.clear();
  let next = await (await tab.reload()).signIn('binh');
  await world.advance(120_000);
  assert.equal(server.receipts().length, 0);
  assert.deepEqual(next.till.state.outbox, { waiting: 0, attention: 0, overdue: 0, others: [{ cashier: 'u-an', name: 'An', count: 3 }], unconfirmed: null, denied: null });
  assert.equal(next.till.state.phase, 'no-shift');
  assert.deepEqual([next.till.state.shift.cashier, next.till.state.shift.mine], ['An', false]);
  await assert.rejects(next.till.sell(oneLatte()), code('pos.sale.not-your-shift'));
  await assert.rejects(next.till.sendFor('u-an'), code('till.wrong-phase'));
  next = await next.signIn('mai');
  await world.advance(120_000);
  assert.equal(server.receipts().length, 0, 'nor a manager by accident');
  assert.deepEqual(await next.till.sendFor('u-an'), { sent: 3, left: 0 });
  assert.deepEqual(server.receipts().map((r) => r.owner), ['u-an', 'u-an', 'u-an']);
});

test('signing out leaves the unsent sales where they are', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.fault = () => 'down';
  await tab.till.sell(oneLatte());
  await world.settle();
  await tab.till.signOut();
  assert.equal(tab.till.state.phase, 'signed-out');
  assert.equal(device.records('outbox').length, 1);
  assert.equal((await tab.reload()).till.state.phase, 'signed-out');
});

test('no token is ever stored beside the sales', async () => {
  const { world, tab, device } = await sellingWorld();
  await tab.till.sell(oneLatte());
  await world.advance(600_000);
  const stored = JSON.stringify(Object.values(device.data).map((m) => [...m]));
  assert.doesNotMatch(stored, /access-|refresh-|id-\d/);
  assert.match(JSON.stringify([...tab.session]), /access-/);
});

test('a device that lost its data in the shift finds a free number before anything is given out', async () => {
  const { world, tab, server, device } = await sellingWorld();
  await tab.till.sell(oneLatte());
  await world.settle();
  // A manager gave something back on this till, which the cashier cannot see: its number is taken.
  const shift = server.all('shop', 'PosShift')[0];
  server.put('shop', 'PosSale', 'r', { kind: 'Return', shift: shift.name, register: 'K1', business_date: '2026-12-25', printed_number: 'K1-261225-0002', receipt_number: 'K1-261225-0002', lines: [], payments: [], total: 0 }, 'u-mai', 1);
  tab.kill();
  for (const store of Object.values(device.data)) store.clear();
  let next = await (await device.open()).signIn('an', 'shop');
  // The register is bound to what the device is called now, by a manager elsewhere.
  server.get('shop', 'PosRegister', 'K1').data.device = device.data.meta.get('device');
  await next.till.sync();
  assert.equal(next.till.state.phase, 'selling');
  server.fault = () => 'down';
  await assert.rejects(next.till.sell(oneLatte()), code('till.offline'));
  assert.equal(device.records('outbox').length, 0);
  server.fault = () => null;
  const receipt = await next.till.sell(oneLatte());
  assert.deepEqual([receipt.printedNumber, receipt.sync], ['K1-261225-0003', 'sent']);
  server.fault = () => 'down';
  assert.equal((await next.till.sell(oneLatte())).printedNumber, 'K1-261225-0004', 'and from then on it sells without a connection');
  await world.settle();
});

test('closing: no sale can come between, and a lost answer is no second closing', async () => {
  const { world, tab, server } = await sellingWorld();
  await tab.till.sell(oneLatte());
  await tab.till.startCounting();
  assert.equal(tab.till.state.phase, 'counting');
  await assert.rejects(tab.till.sell(oneLatte()), code('till.wrong-phase'));
  assert.deepEqual(await tab.till.count(500_000), { countsLeft: 1 });
  await tab.till.stopCounting();
  await tab.till.sell(oneLatte());
  await world.settle();
  await tab.till.startCounting();
  await assert.rejects(tab.till.closeShift(), code('pos.shift.receipts-after-count'));
  assert.deepEqual(await tab.till.count(610_000), { countsLeft: 0 });
  server.fault = (r) => (r.path.endsWith('/submit') ? 'lost' : null);
  await assert.rejects(tab.till.closeShift(), code('till.offline'));
  server.fault = () => null;
  assert.deepEqual(await tab.till.closeShift(), { expected: 610_000, counted: 610_000, difference: 0, sales: 2, salesTotal: 110_000, returns: 0, returnsTotal: 0, cash: 110_000, vietqr: 0, late: 0, drafts: 0 });
  assert.equal(tab.till.state.phase, 'no-shift');
});

test('closing counts transfers, and what was given back, with its VAT', async () => {
  const { world, tab, server } = await sellingWorld();
  const transfer = (amount) => [{ method: 'VietQR', amount, confirmed: true }];
  const sold = await tab.till.sell({ lines: latte(3), payments: transfer(165_000) });
  await tab.till.sell(oneLatte());
  await world.settle();
  const manager = await tab.signIn('mai');
  const [{ data: { lines: [line] } }] = server.receipts();
  await world.advance(60_000);
  const back = await manager.till.giveBack({ key: 'b1', original: sold.id, lines: [{ row: line.row_id, qty: 1 }], payments: transfer(55_000) });
  assert.deepEqual(back.original, { id: sold.id, printedNumber: sold.printedNumber });
  assert.equal(back.tax, Math.floor(sold.tax / 3));
  assert.deepEqual((await manager.till.receipt(back.id)).original, back.original);
  assert.deepEqual((await manager.till.receipts()).map((r) => r.original), [back.original, null, null]);
  await manager.till.startCounting();
  await manager.till.count(555_000);
  assert.deepEqual(await manager.till.closeShift(), { expected: 555_000, counted: 555_000, difference: 0, sales: 2, salesTotal: 220_000, returns: 1, returnsTotal: 55_000,
    cash: 55_000, vietqr: 110_000, late: 0, drafts: 0 });
});

test('a count whose answer was lost is looked up, and not counted twice', async () => {
  const { tab, server } = await sellingWorld();
  await tab.till.startCounting();
  const counts = () => server.all('shop', 'PosShift')[0].data.counts ?? 0;
  server.fault = (r) => (r.method === 'PUT' ? 'lost' : null);
  await assert.rejects(tab.till.count(500_000), code('till.offline'));
  assert.equal(counts(), 1);
  server.fault = () => null;
  const next = await tab.reload();
  const puts = server.requests.filter((r) => r.method === 'PUT').length;
  assert.deepEqual(await next.till.count(500_000), { countsLeft: 1 });
  assert.equal(server.requests.filter((r) => r.method === 'PUT').length, puts);
  // One that never arrived is sent.
  server.fault = (r) => (r.method === 'PUT' ? 'down' : null);
  await assert.rejects(next.till.count(400_000), code('till.offline'));
  server.fault = () => null;
  assert.deepEqual(await next.till.count(400_000), { countsLeft: 0 });
  await assert.rejects(next.till.count(NaN), code('till.unexpected'));
  assert.equal(counts(), 2);
});

test('counting needs a connection', async () => {
  const { tab, server } = await sellingWorld();
  server.fault = () => 'down';
  await tab.till.sell(oneLatte());
  await assert.rejects(tab.till.startCounting(), code('till.offline'));
  assert.equal(tab.till.state.phase, 'selling');
});

test('the numbers go on in the next shift of the day', async () => {
  const { world, tab } = await sellingWorld();
  await tab.till.sell(oneLatte());
  await tab.till.startCounting();
  await tab.till.count(555_000);
  await tab.till.closeShift();
  await tab.till.openShift({ openingCash: 0 });
  assert.equal((await tab.till.sell(oneLatte())).printedNumber, 'K1-261225-0002');
  await world.settle();
});

test('opening a shift whose answer is lost goes on with that shift', async () => {
  const world = new World();
  let tab = await (await world.device.open()).signIn('mai', 'shop');
  await tab.till.bindRegister('K1');
  tab = await tab.signIn('an');
  world.server.fault = (r) => (r.path === '/api/doc/PosShift' && r.method === 'POST' ? 'lost' : null);
  await tab.till.openShift({ openingCash: 1 });
  assert.equal(tab.till.state.phase, 'selling');
  assert.equal(world.server.all('shop', 'PosShift').length, 1);
  assert.equal(world.device.data.meta.get('shop/shift').guessed, false);
});

test('a return is confirmed or pending, and never made twice', async () => {
  const { world, tab, server } = await sellingWorld();
  const sold = await tab.till.sell({ lines: latte(2), payments: cash(110_000) });
  await world.settle();
  await assert.rejects(tab.till.giveBack({ original: sold.id, lines: [], payments: [] }), code('pos.return.not-allowed'));
  const manager = await tab.signIn('mai');
  assert.equal(manager.till.state.phase, 'selling');
  const back = { original: sold.id, lines: [{ row: 'r2', qty: 1 }], key: 'k-1' };
  const preview = await manager.till.previewReturn(back);
  assert.equal(preview.total, 55_000);
  assert.equal(server.receipts().length, 1);
  server.fault = (r) => (r.query.get('submit') || (r.method === 'GET' && r.path.startsWith('/api/doc/PosSale/') && !r.path.endsWith(sold.id)) ? 'lost' : null);
  await assert.rejects(manager.till.giveBack({ ...back, payments: cash(55_000) }), code('till.return-pending'));
  await assert.rejects(manager.till.giveBack({ ...back, key: 'k-2', payments: cash(55_000) }), code('till.return-pending'));
  server.fault = () => null;
  const receipt = await manager.till.giveBack({ ...back, payments: cash(55_000) });
  assert.deepEqual([receipt.kind, receipt.sync, receipt.total], ['Return', 'sent', 55_000]);
  assert.equal((await manager.till.giveBack({ ...back, payments: cash(55_000) })).id, receipt.id, 'and pressing again changes nothing');
  assert.equal(server.receipts().length, 2);
  await assert.rejects(manager.till.giveBack({ original: sold.id, lines: [{ row: 'r2', qty: 2 }], payments: cash(110_000) }), code('pos.return.too-many-pieces'));
  await assert.rejects(manager.till.giveBack({ ...back, key: 'k-3', payments: cash(54_000) }), code('pos.payment.total-differs'));
  assert.equal(manager.till.state.outbox.attention, 0, 'a refused return leaves nothing behind');
});

test('the clock of the device: its offset is measured, and promotions follow the shop', async () => {
  const { world, tab, server, device } = await sellingWorld();
  device.skew = 3 * 3600_000;
  await world.advance(61_000);
  const bread = [{ row: 'a', item: 'BREAD', qty: 1, options: [] }];
  // Dates of the device, which is 3 hours ahead of the shop. Bread is at half price from 14:00 to 16:00.
  const at = new Date('2026-12-25T10:30:00Z');
  assert.equal(tab.till.price(bread, at).total, 7_500);
  assert.equal(tab.till.price(bread, new Date('2026-12-25T07:30:00Z')).total, 15_000);
  assert.equal(tab.till.state.clockAhead, 10_800);
  await tab.till.sell({ lines: bread, payments: cash(7_500), at });
  await world.settle();
  const [sale] = server.receipts();
  assert.equal(sale.data.clock_offset, 10_800);
  assert.equal(sale.data.device_time, '2026-12-25T14:30:00+07:00', 'the moment that was priced');
  assert.ok(!('tax_rate' in sale.data.lines[0]), 'exempt is no rate, not a rate of 0');
});

test('payments that do not fit are refused before anything is stored', async () => {
  const { tab, device } = await sellingWorld();
  const pay = (payments) => tab.till.sell({ lines: latte(), payments });
  await assert.rejects(pay(cash(50_000)), code('pos.payment.total-differs'));
  await assert.rejects(pay(cash(55_000, 50_000)), code('pos.payment.tendered-too-little'));
  await assert.rejects(pay([{ method: 'VietQR', amount: 55_000 }]), code('pos.payment.not-confirmed'));
  await assert.rejects(tab.till.sell({ lines: [], payments: [] }), code('pos.cart.empty'));
  assert.equal(device.records('outbox').length, 0);
});

test('what a buyer enters for an invoice is sent, and forgotten once the server has it', async () => {
  const { world, tab, server, device } = await sellingWorld();
  await tab.till.sell({ ...oneLatte(), buyer: { name: 'Người mua', taxCode: ' 0312345678 ', email: '' } });
  await world.settle();
  const { data } = server.receipts()[0];
  assert.deepEqual([data.buyer_name, data.buyer_tax_code, 'buyer_email' in data], ['Người mua', '0312345678', false]);
  assert.equal(device.records('sent').length, 1);
  assert.doesNotMatch(JSON.stringify(device.records('sent')), /Người mua|0312345678/);
});

test('the status of an invoice comes with its number, so that a test is not taken for a real one', async () => {
  const { world, tab, server } = await sellingWorld();
  const { id } = await tab.till.sell(oneLatte());
  await world.settle();
  assert.equal((await tab.till.receipt(id)).invoice, null);
  const { data } = server.put('shop', 'PosInvoice', id, { status: 'Issued (test)', number: '00000123', lookup_code: 'X7K2M9QA' }, 'u-an');
  assert.deepEqual((await tab.till.receipt(id)).invoice, { status: 'Issued (test)', number: '00000123', lookup: 'X7K2M9QA' });
  data.status = 'Issued';
  assert.equal((await tab.till.receipt(id)).invoice.status, 'Issued');
});

test('sent receipts are forgotten after some days, unsent ones never', async () => {
  const { world, tab, server, device } = await sellingWorld();
  await tab.till.sell(oneLatte());
  await world.settle();
  server.fault = () => 'down';
  await tab.till.sell(oneLatte());
  await world.advance(30 * 24 * 3600_000);
  assert.deepEqual([device.records('sent').length, device.records('outbox').length], [0, 1]);
});

test('a register that was bound to another device stops selling here, and its sales are still sent', async () => {
  const { world, tab, server } = await sellingWorld();
  server.fault = () => 'down';
  await tab.till.sell(oneLatte());
  await world.settle();
  server.fault = () => null;
  server.get('shop', 'PosRegister', 'K1').data.device = 'another';
  await world.advance(120_000);
  assert.equal(tab.till.state.phase, 'no-register');
  assert.equal(server.receipts().length, 1);
});

test('the server tells a fingerprint of the device, and is sent its name', async () => {
  const { tab, server, device } = await sellingWorld();
  const name = device.data.meta.get('device');
  const sent = server.requests.filter((r) => /PosRegister|PosShift/.test(r.path) && r.body?.includes('"device"')).map((r) => JSON.parse(r.body).device);
  assert.deepEqual(sent, [name, name], 'one to bind the register, one to open the shift');
  assert.deepEqual([server.get('shop', 'PosRegister', 'K1'), server.all('shop', 'PosShift')[0]].map((d) => d.data.device), [fingerprint(name), fingerprint(name)]);
  assert.equal(fingerprint('till-1'), 'sha256:9a3f2388d98dcb32d88bde2189048aebe5148e0f65254b4dcfa7123f3571fdc6', 'as the server makes it');
  assert.deepEqual((await tab.till.registers()).map((r) => [r.name, r.bound, r.boundHere]), [['K2', false, false], ['K1', true, true]]);
});

for (const [saved, as] of [['its fingerprint', fingerprint], ['its name, from before there were fingerprints', (name) => name]]) {
  test(`a device knows its register and its open shift by ${saved}`, async () => {
    const { world, tab, server, device } = await sellingWorld();
    const stored = as(device.data.meta.get('device'));
    server.get('shop', 'PosRegister', 'K1').data.device = stored;
    server.all('shop', 'PosShift')[0].data.device = stored;
    device.data.meta.delete('shop/shift');   // the shift is taken over from the server
    const next = await tab.reload();
    await next.till.sync();
    assert.equal(next.till.state.phase, 'selling');
    assert.deepEqual((await next.till.registers()).map((r) => [r.name, r.boundHere]), [['K2', false], ['K1', true]]);
    server.fault = () => 'down';
    assert.equal((await next.till.sell(oneLatte())).printedNumber, 'K1-261225-0001', 'it has its counters, so it needs no connection');
    server.fault = () => null;
    await world.advance(120_000);
    assert.equal(server.receipts().length, 1);
  });

  test(`a manager moves a device that is bound by ${saved} to another register, and the former is free`, async () => {
    const world = new World();
    const { server } = world;
    const manager = await (await world.device.open()).signIn('mai');
    await manager.till.bindRegister('K1');
    server.get('shop', 'PosRegister', 'K1').data.device = as(world.device.data.meta.get('device'));
    const version = server.get('shop', 'PosRegister', 'K1').version;
    await manager.till.bindRegister('K1');
    assert.equal(server.get('shop', 'PosRegister', 'K1').version, version, 'bound already, so nothing is written');
    await manager.till.bindRegister('K2');
    assert.deepEqual((await manager.till.registers()).map((r) => [r.name, r.bound, r.boundHere]), [['K2', true, true], ['K1', false, false]]);
    assert.equal(manager.till.state.register.name, 'K2');
  });
}

test('receipts are found by the last digits, on the device and on the server', async () => {
  const { world, tab, device } = await sellingWorld();
  for (let i = 0; i < 3; i++) await tab.till.sell(oneLatte());
  await world.settle();
  device.data.sent.clear();
  assert.deepEqual((await tab.till.receipts({ text: '2' })).map((r) => r.printedNumber), ['K1-261225-0002']);
  assert.equal((await tab.till.receipts({ limit: 2 })).length, 2);
});

test('a state is never changed, only replaced, and the book stays the same object', async () => {
  const { tab, world } = await sellingWorld();
  const before = tab.till.state;
  let changes = 0;
  tab.till.addEventListener('change', () => { changes++; });
  await tab.till.sell(oneLatte());
  await world.settle();
  assert.ok(changes > 0 && tab.till.state !== before && Object.isFrozen(before.outbox));
  assert.equal(tab.till.state.book, before.book);
});

test('whoever works in several shops says which one, and is asked once', async () => {
  const world = new World();
  let tab = await (await world.device.open()).signIn('an');
  assert.deepEqual([tab.till.state.phase, tab.till.state.user.tenant, tab.till.state.user.tenants], ['no-register', null, ['other', 'shop']]);
  await tab.till.chooseTenant('shop');
  assert.equal(tab.till.state.user.tenant, 'shop');
  tab.session.clear();
  tab = await (await tab.reload()).signIn('an');
  assert.equal(tab.till.state.user.tenant, 'shop');
});

test('sales of one shop are sent while the cashier works in another', async () => {
  const { world, tab, server } = await sellingWorld();
  server.fault = () => 'down';
  await tab.till.sell(oneLatte());
  await world.settle();
  server.fault = (r) => (r.path === '/api/doc/PosSale' ? 'down' : null);
  await world.advance(120_000);
  await tab.till.chooseTenant('other');
  assert.equal(tab.till.state.outbox.waiting, 1);
  server.fault = () => null;
  await world.advance(120_000);
  assert.deepEqual([server.receipts('shop').length, server.receipts('other').length], [1, 0]);
});

test('a user without a shop is told so', async () => {
  const world = new World();
  const tab = await (await world.device.open()).signIn('nobody');
  assert.equal(tab.till.state.phase, 'signed-out');
  assert.equal(tab.till.state.problem.code, 'till.no-tenant');
});

test('a sign-in that somebody else started is refused', async () => {
  const world = new World();
  const tab = await world.device.open('https://till.test/pos/?code=x&state=y');
  assert.equal(tab.till.state.problem.code, 'till.sign-in-failed');
  assert.equal(tab.url, 'https://till.test/pos/');
});

// --- One receipt and the others ---

const refusedOnTheWay = { 403: { status: 403, body: '<html>blocked</html>' }, 502: { status: 502, body: 'x' }, 504: { status: 504, body: 'x' }, 413: { status: 413 }, 500: { status: 500 }, 'no answer': 'down' };

for (const [what, fault] of Object.entries(refusedOnTheWay)) {
  test(`a receipt that alone gets ${what} holds up nothing, and is shown after some tries`, async () => {
    const { world, tab, server } = await sellingWorld();
    server.fault = () => 'down';
    const bad = await tab.till.sell(oneLatte());
    for (let i = 0; i < 4; i++) await tab.till.sell(oneLatte());
    server.fault = (r) => (r.headers['Idempotency-Key'] === bad.id ? fault : null);
    await world.advance(120_000);
    assert.equal(server.receipts().length, 4);
    assert.equal(tab.till.state.outbox.waiting, 1, 'one bad moment is no reason to bother anybody');
    for (let i = 0; i < 20; i++) await world.advance(60_000);
    assert.deepEqual([tab.till.state.outbox.waiting, tab.till.state.outbox.attention, tab.till.state.online], [0, 1, true]);
    assert.equal((await tab.till.receipt(bad.id)).error.code, 'till.not-taken');
    // A manager can go on to count, and the receipt is sent by itself as soon as that is possible.
    const manager = await tab.signIn('mai');
    assert.deepEqual(await manager.till.sendFor('u-an'), { sent: 0, left: 1 });
    const back = await manager.signIn('an');
    for (let i = 0; i < 20; i++) await world.advance(60_000);
    server.fault = () => null;
    await world.advance(400_000);
    assert.equal(server.receipts().length, 5);
    assert.deepEqual([back.till.state.outbox.waiting, back.till.state.outbox.attention], [0, 0]);
  });
}

for (const [what, get] of [['no answer', 'down'], ['an error', { status: 500, body: { code: 'internal', error: 'x' } }], ['a page of a firewall', { status: 403, body: '<html>' }]]) {
  test(`receipts that get no answer hold up nothing, also when asking for them gets ${what}`, async () => {
    for (const many of [1, 3]) {
      const { world, tab, server } = await sellingWorld();
      server.fault = () => 'down';
      const ids = [];
      for (let i = 0; i < many + 4; i++) ids.push((await tab.till.sell(oneLatte())).id);
      const bad = new Set(ids.slice(0, many));
      server.asked = 0;
      server.fault = (r) => (bad.has(r.headers['Idempotency-Key']) ? (server.asked++, 'down') : bad.has(r.path.split('/').pop()) ? get : null);
      for (let i = 0; i < 10; i++) await world.advance(60_000);
      assert.equal(server.receipts().length, 4);
      for (let i = 0; i < 60; i++) await world.advance(60_000);
      assert.equal(tab.till.state.outbox.attention, many, 'and a manager can close the shift');
      const asked = server.asked;
      for (let i = 0; i < 60; i++) await world.advance(5_000);
      assert.ok(server.asked - asked < many * 4, 'and the till does not ask all the time');
      server.fault = () => null;
      await world.advance(400_000);
      assert.equal(server.receipts().length, many + 4);
    }
  });
}

test('sending by hand reaches the others at once, although one gets no answer at all', async () => {
  const { tab, server } = await sellingWorld();
  server.fault = () => 'down';
  const bad = await tab.till.sell(oneLatte());
  for (let i = 0; i < 4; i++) await tab.till.sell(oneLatte());
  const manager = await (async () => { server.fault = (r) => (r.path.startsWith('/api/doc/PosSale') ? 'down' : null); return tab.signIn('mai'); })();
  server.fault = (r) => (r.headers['Idempotency-Key'] === bad.id || r.path.endsWith(bad.id) ? 'down' : null);
  assert.deepEqual(await manager.till.sendFor('u-an'), { sent: 4, left: 1 });
});

test('a manager closes a shift with a receipt that gets no answer, and it arrives as a late one', async () => {
  const { world, tab, server } = await sellingWorld();
  let bad;
  server.fault = (r) => (r.headers['Idempotency-Key'] && r.headers['Idempotency-Key'] === (bad ??= r.headers['Idempotency-Key']) ? { status: 502, body: 'x' } : null);
  await tab.till.sell(oneLatte());
  await tab.till.sell(oneLatte());
  for (let i = 0; i < 20; i++) await world.advance(60_000);
  await assert.rejects(tab.till.startCounting(), code('till.outbox-not-empty'));
  const manager = await tab.signIn('mai');
  await close(manager);
  server.fault = () => null;
  const back = await manager.signIn('an');
  await world.advance(400_000);
  assert.deepEqual(server.receipts().map((r) => r.data.late).sort(), [false, true]);
  assert.equal(back.till.state.outbox.attention, 0);
});

test('a server in trouble says nothing about any receipt', async () => {
  const troubles = [['nothing answers', 200, () => 'down'], ['the gateway answers', 200, () => ({ status: 502, body: 'x' })], ['the server has errors', 200, () => ({ status: 500 })],
    ['only writing fails', 200, (r) => (r.method === 'GET' || !r.path.startsWith('/api/') ? null : { status: 504, body: 'x' })], ['only receipts fail, for a while', 50, (r) => (r.path === '/api/doc/PosSale' ? { status: 500 } : null)]];
  for (const [what, minutes, fault] of troubles) {
    const { world, tab, server } = await sellingWorld();
    server.fault = fault;
    for (let i = 0; i < 5; i++) await tab.till.sell(oneLatte());
    for (let i = 0; i < minutes; i++) await world.advance(60_000);
    assert.deepEqual([tab.till.state.outbox.waiting, tab.till.state.outbox.attention], [5, 0], what);
    server.fault = () => null;
    await world.advance(400_000);
    assert.equal(server.receipts().length, 5, what);
  }
});

test('after a long outage all receipts are sent within a minute', async () => {
  const { world, tab, server } = await sellingWorld();
  server.fault = (r) => (r.path.startsWith('/api/doc/PosSale') ? 'down' : null);   // the rest of the server answers
  for (let i = 0; i < 3; i++) await tab.till.sell(oneLatte());
  for (let i = 0; i < 90; i++) await world.advance(20_000);
  server.fault = () => null;
  for (let i = 0; i < 12; i++) await world.advance(5_000);
  assert.equal(server.receipts().length, 3);
});

test('somebody is told when receipts wait long although the server answers, whatever the reason', async () => {
  const causes = {
    'receipts get no answer': (w) => { w.server.fault = (r) => (r.path.startsWith('/api/doc/PosSale') ? 'down' : null); },
    'receipts are answered with an error': (w) => { w.server.fault = (r) => (r.path === '/api/doc/PosSale' ? { status: 500 } : null); },
    'somebody is always busy': (w) => { w.server.fault = (r) => (r.path === '/api/doc/PosSale' ? { status: 503, body: { code: 'pos.sale.busy', error: 'x' } } : null); },
    'another tab holds the turn and does nothing': (w) => { w.tab.lock('astra-pos-send/u-an', {}, () => new Promise(() => { })); },
  };
  for (const [what, cause] of Object.entries(causes)) {
    const w = await sellingWorld();
    cause(w);
    await w.world.settle();
    for (let i = 0; i < 2; i++) await w.tab.till.sell(oneLatte());
    for (let i = 0; i < 28; i++) await w.world.advance(60_000);
    assert.equal(w.tab.till.state.outbox.overdue, 0, what);
    for (let i = 0; i < 4; i++) await w.world.advance(60_000);
    assert.equal(w.tab.till.state.outbox.overdue, 2, what);
    w.server.fault = () => null;
    if (what.startsWith('another')) continue;
    await w.world.advance(400_000);
    assert.deepEqual([w.tab.till.state.outbox.waiting, w.tab.till.state.outbox.overdue], [0, 0], what);
  }
  // Without a connection there is nothing to tell but that, also in the moment when it comes back.
  const { world, tab, server } = await sellingWorld();
  server.fault = () => 'down';
  await tab.till.sell(oneLatte());
  const seen = [];
  tab.till.addEventListener('change', () => seen.push(tab.till.state.outbox.overdue));
  for (let i = 0; i < 90; i++) await world.advance(60_000);
  server.fault = () => null;
  await world.advance(400_000);
  assert.deepEqual([tab.till.state.outbox.waiting, Math.max(...seen)], [0, 0]);
});

test('a sale that was saved unheard is found, whatever refuses it later', async () => {
  for (const code403 of ['permission.create', 'tenant.not-a-member', 'something.new']) {
    const { world, tab, server } = await sellingWorld();
    server.fault = (r) => (r.path.startsWith('/api/doc/PosSale') ? 'lost' : null);
    await tab.till.sell(oneLatte());
    await world.settle();
    server.fault = (r) => (r.path === '/api/doc/PosSale' ? { status: 403, body: { code: code403, error: 'x' } } : null);
    await world.advance(400_000);
    assert.deepEqual([tab.till.state.outbox.waiting, tab.till.state.outbox.attention, server.receipts().length], [0, 0, 1], code403);
  }
});

test('a sale with a guessed number that was saved unheard keeps that number', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.fault = (r) => (r.path.startsWith('/api/doc/PosSale') ? 'lost' : null);
  const sold = await tab.till.sell(oneLatte());
  await world.settle();
  assert.equal(server.receipts().length, 1);
  tab.kill();
  device.data.outbox.set(sold.id, { ...device.data.outbox.get(sold.id), guessed: true });
  server.fault = (r) => (r.path === '/api/doc/PosSale' ? { status: 422, body: { code: 'pos.sale.receipt-number-taken', error: 'x' } } : null);
  const next = await tab.reload();
  await world.advance(400_000);
  assert.deepEqual([device.records('outbox').length, (await next.till.receipt(sold.id)).printedNumber], [0, sold.printedNumber]);
});

test('signing in in a second tab ends the session of the first, and no sale is lost', async () => {
  const { world, tab, server, device } = await sellingWorld();
  const second = await device.open();
  const manager = await second.identify('mai');   // who never says that it is them
  await world.advance(400_000);                   // the token of the first tab has expired
  await tab.till.sync().catch(() => { });
  assert.deepEqual([tab.till.state.phase, tab.till.state.user], ['signed-out', null]);
  manager.kill();
  const next = await tab.signIn('an');
  await next.till.sell(oneLatte());
  await world.settle();
  assert.equal(server.receipts().length, 1);
});

test('a receipt without another one to compare with is shown after an hour in which the server wrote other things', async () => {
  const { world, tab, server } = await sellingWorld();
  server.fault = (r) => (r.path === '/api/doc/PosSale' ? { status: 502, body: 'x' } : null);
  await tab.till.sell(oneLatte());
  for (let i = 0; i < 50; i++) await world.advance(60_000);
  assert.equal(tab.till.state.outbox.waiting, 1);
  for (let i = 0; i < 40; i++) await world.advance(60_000);
  assert.equal(tab.till.state.outbox.attention, 1);
});

test('an answer that was lost is asked for, and the receipt is not sent again', async () => {
  const { world, tab, server } = await sellingWorld();
  server.fault = (r) => (r.path === '/api/doc/PosSale' ? 'lost' : null);
  await tab.till.sell(oneLatte());
  await world.settle();
  assert.deepEqual([posts(server).length, tab.till.state.outbox.waiting], [1, 0]);
});

test('sales that were refused are sent by themselves once the shop has been set right', async () => {
  const { world, tab, server } = await sellingWorld();
  server.fault = (r) => (r.path === '/api/doc/PosSale' ? { status: 422, body: { code: 'pos.settings.incomplete', error: 'x' } } : null);
  await tab.till.sell(oneLatte());
  await tab.till.sell(oneLatte());
  await world.settle();
  assert.equal(tab.till.state.outbox.attention, 2);
  server.fault = () => null;
  await world.advance(16 * 60_000);
  assert.equal(server.receipts().length, 2);
});

// --- Who sells ---

test('nobody sells in the name of somebody who was signed in earlier', async () => {
  const end = async (tab, world, server) => {
    server.accepted.clear();
    server.refreshable.clear();
    await tab.till.sync().catch(() => { });
    await world.settle();
    return tab;
  };
  for (const who of ['binh', 'mai']) {
    for (const leaves of [true, false]) {
      const { world, tab, server, device } = await sellingWorld();
      if (leaves) await tab.till.signOut();
      let next = await end(await tab.signIn(who, 'shop'), world, server);
      for (const again of [false, true]) {
        if (again) { next.session.clear(); next = await next.reload(); }
        assert.deepEqual([next.till.state.phase, next.till.state.user, next.till.state.signInNeeded], ['signed-out', null, false], who);
        await assert.rejects(next.till.sell(oneLatte()), code('till.wrong-phase'));
        await assert.rejects(next.till.reserveNumber('a'));
      }
      assert.equal(device.records('outbox').length, 0);
      // The cashier comes back, and then goes on when their own session ends.
      next = await end(await next.signIn('an', 'shop'), world, server);
      assert.deepEqual([next.till.state.phase, next.till.state.user.name, next.till.state.signInNeeded], ['selling', 'An', true]);
      await next.till.sell(oneLatte());
    }
  }
});

test('between a sign-in and the answer of the server the last cashier does not go on', async () => {
  const { world, tab, server } = await sellingWorld();
  const form = await tab.toForm();
  form.kill();
  server.fault = (r) => (r.path === '/api/iam/me' ? 'down' : null);
  const next = await world.device.open(server.authorize(form.assigned, 'binh'), form.session);
  await world.settle();
  assert.equal(next.till.state.user, null);
  await assert.rejects(next.till.sell(oneLatte()), code('till.wrong-phase'));
});

test('signing out works on a full device, and is stored when there is space again', async () => {
  const { world, tab, device } = await sellingWorld();
  device.full = true;
  await tab.till.signOut();
  assert.deepEqual([tab.till.state.phase, tab.session.size], ['signed-out', 0]);
  device.full = false;
  await world.advance(6_000);
  assert.equal((await tab.reload()).till.state.phase, 'signed-out');
});

test('a cashier sees only their own receipts on the device, a manager all, and nobody none', async () => {
  const { world, tab, server } = await sellingWorld();
  const sold = await tab.till.sell(oneLatte());
  await world.settle();
  server.fault = (r) => (r.path === '/api/doc/PosSale' ? { status: 500 } : null);
  const waits = await tab.till.sell(oneLatte());
  await world.settle();
  await tab.till.signOut();
  assert.deepEqual(await tab.till.receipts(), []);
  let next = await tab.signIn('binh');
  for (const ids of [undefined, [sold.id, waits.id]]) assert.deepEqual(await next.till.receipts({ ids }), []);
  for (const { id } of [sold, waits]) await assert.rejects(next.till.receipt(id), code('till.receipt-unknown'));
  assert.deepEqual(next.till.state.outbox.others, [{ cashier: 'u-an', name: 'An', count: 1 }]);
  next = await next.signIn('mai');
  assert.equal((await next.till.receipts()).length, 2);
  assert.equal((await next.till.receipt(waits.id)).cashier, 'An');
});

test('the open shift is asked for without reading those that were closed', async () => {
  const { world, tab, server } = await sellingWorld();
  await close(tab);
  server.requests.length = 0;
  const again = await tab.reload();
  await world.advance(400_000);
  const asked = server.requests.filter((r) => r.method === 'GET' && r.path === '/api/doc/PosShift').map((r) => [...r.query.keys()].sort().join());
  assert.ok(asked.length > 0 && asked.every((keys) => keys === 'limit,open_register'), asked.join(' | '));
  assert.equal(again.till.state.phase, 'no-shift');
});

// --- Returns ---

test('a return that was refused after a reload is not in the way of anything', async () => {
  for (const how of ['retry', 'another']) {
    const { world, tab, server } = await sellingWorld();
    const sold = await tab.till.sell({ lines: latte(2), payments: cash(110_000) });
    await world.settle();
    let manager = await tab.signIn('mai');
    const back = { original: sold.id, lines: [{ row: 'r2', qty: 1 }], payments: cash(55_000) };
    server.fault = (r) => (r.query.get('submit') ? 'down' : null);
    await assert.rejects(manager.till.giveBack({ ...back, key: 'k-1' }), code('till.return-pending'));
    const no = { status: 422, body: { code: 'pos.return.too-old', error: 'x' } };
    server.fault = (r) => (r.query.get('submit') ? no : null);
    manager = await manager.reload();
    await world.advance(400_000);
    const [refused] = await manager.till.receipts({ sync: 'attention' });
    assert.deepEqual([refused.error.code, refused.refused], ['pos.return.too-old', true]);
    if (how === 'retry') {
      await assert.rejects(manager.till.retry(refused.id), code('pos.return.too-old'));
      assert.equal(manager.till.state.outbox.attention, 0);
    }
    server.fault = () => null;
    assert.equal((await manager.till.giveBack({ ...back, key: 'k-2' })).sync, 'sent');
    assert.equal(manager.till.state.outbox.attention, 0);
    assert.equal(server.receipts().length, 2);
  }
});

test('a refused return is never sent by itself, because its customer got no money', async () => {
  const { world, tab, server } = await sellingWorld();
  const sold = await tab.till.sell(oneLatte());
  await world.settle();
  const manager = await tab.signIn('mai');
  server.fault = (r) => (r.query.get('submit') ? 'down' : null);
  await assert.rejects(manager.till.giveBack({ original: sold.id, lines: [{ row: 'r1', qty: 1 }], payments: cash(55_000) }), code('till.return-pending'));
  server.fault = (r) => (r.query.get('submit') ? { status: 422, body: { code: 'pos.return.window-over', error: 'x' } } : null);
  await world.advance(400_000);
  server.fault = () => null;
  for (let i = 0; i < 3; i++) await world.advance(16 * 60_000);
  await manager.till.sync();
  assert.deepEqual([server.receipts().length, manager.till.state.outbox.attention], [1, 1]);
});

test('a return that alone gets no answer stays undecided, however long that takes, and is sent by itself in the end', async () => {
  const { world, tab, server } = await sellingWorld();
  const sold = await tab.till.sell(oneLatte());
  await world.settle();
  const manager = await tab.signIn('mai');
  const back = { original: sold.id, lines: [{ row: 'r1', qty: 1 }], payments: cash(55_000), key: 'k' };
  server.fault = (r) => (r.query.get('submit') ? { status: 502, body: 'x' } : null);
  await assert.rejects(manager.till.giveBack(back), code('till.return-pending'));
  for (let i = 0; i < 90; i++) await world.advance(60_000);
  const [stuck] = await manager.till.receipts({ sync: 'attention' });
  assert.deepEqual([stuck.error.code, stuck.refused], ['till.not-taken', false]);
  await assert.rejects(manager.till.giveBack({ ...back, key: 'other' }), code('till.return-pending'));
  await assert.rejects(manager.till.giveBack(back), code('till.return-pending'));
  assert.equal((await manager.till.receipts({ ids: [stuck.id] })).length, 1, 'it is not dropped, because it may arrive');
  for (let i = 0; i < 90; i++) await world.advance(60_000);
  assert.equal(manager.till.state.outbox.attention, 1);
  server.fault = () => null;
  await world.advance(400_000);
  const arrived = await manager.till.receipt(stuck.id);
  assert.deepEqual([arrived.sync, arrived.refused], ['sent', false]);
});

test('a return that the server may have saved is not called refused, whatever the server answers now', async () => {
  const { world, tab, server } = await sellingWorld();
  const sold = await tab.till.sell(oneLatte());
  await world.settle();
  const manager = await tab.signIn('mai');
  server.fault = (r) => (r.query.get('submit') ? 'lost' : r.method === 'GET' && r.path.startsWith('/api/doc/PosSale/') && !r.path.endsWith(sold.id) ? 'down' : null);
  await assert.rejects(manager.till.giveBack({ original: sold.id, lines: [{ row: 'r1', qty: 1 }], payments: cash(55_000) }), code('till.return-pending'));
  server.fault = (r) => (r.query.get('submit') ? { status: 403, body: { code: 'permission.create', error: 'x' } }
    : r.method === 'GET' && r.path.startsWith('/api/doc/PosSale/') && !r.path.endsWith(sold.id) ? { status: 403, body: { code: 'permission.read', error: 'x' } } : null);
  await world.advance(400_000);
  const [stuck] = await manager.till.receipts({ sync: 'attention' });
  assert.deepEqual([stuck.error.code, stuck.refused], ['permission.create', false]);
});

test('a refused sale needs attention, but is not called a refused return', async () => {
  const { world, tab, server } = await sellingWorld();
  server.fault = (r) => (r.query.get('submit') ? { status: 422, body: { code: 'pos.sale.total', error: 'x' } } : null);
  const sold = await tab.till.sell(oneLatte());
  assert.equal(sold.refused, false);
  await world.advance(400_000);
  const [left] = await tab.till.receipts({ sync: 'attention' });
  assert.deepEqual([left.id, left.refused], [sold.id, false]);
});

test('while a return is undecided nobody on the device can make another one of that receipt', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.addManager('tam', 'u-tam', 'Tâm');
  const sold = await tab.till.sell({ lines: latte(2), payments: cash(110_000) });
  await world.settle();
  const first = await tab.signIn('mai');
  const back = { original: sold.id, lines: [{ row: 'r2', qty: 1 }], payments: cash(55_000) };
  server.fault = (r) => (r.query.get('submit') ? 'lost' : r.method === 'GET' && r.path.startsWith('/api/doc/PosSale/') && r.path !== `/api/doc/PosSale/${sold.id}` ? 'down' : null);
  await assert.rejects(first.till.giveBack({ ...back, key: 'k-1' }), code('till.return-pending'));
  assert.equal(server.receipts().length, 2, 'it was saved, and the till does not know');
  const second = await first.signIn('tam');
  server.fault = () => null;
  await assert.rejects(second.till.giveBack({ ...back, key: 'k-2' }), code('till.return-pending'));
  await assert.rejects(second.till.giveBack(back), code('till.return-pending'));
  assert.equal(server.receipts().length, 2);
  // The second manager can find out what became of it.
  const [pending] = device.records('outbox');
  await second.till.retry(pending.id);
  assert.equal((await second.till.receipt(pending.id)).sync, 'sent');
  assert.equal(server.receipts().length, 2);
});

for (const [what, no, get] of [['the manager may not any more', { status: 403, body: { code: 'permission.create', error: 'x' } }], ['the shop does not know them', { status: 403, body: { code: 'tenant.not-a-member', error: 'x' } }],
  ['nothing may be read any more', { status: 403, body: { code: 'permission.create', error: 'x' } }, { status: 403, body: { code: 'permission.read', error: 'x' } }],
  ['it is refused and hidden', { status: 403, body: { code: 'permission.create', error: 'x' } }, { status: 404, body: { code: 'doc.not-found', error: 'x' } }],
  ['the key is taken and the receipt hidden', { status: 409, body: { code: 'doc.idempotency.conflict', error: 'x' } }, { status: 404, body: { code: 'doc.not-found', error: 'x' } }],
  ['another check comes before the look for it', { status: 422, body: { code: 'pos.return.too-many-pieces', error: 'x' } }]]) {
  test(`a return that was saved unheard is not taken for refused when ${what}`, async () => {
    for (const how of ['retry', 'background', 'dies']) {
      const { world, tab, server, device } = await sellingWorld();
      server.addManager('tam', 'u-tam', 'Tâm');
      const sold = await tab.till.sell({ lines: latte(2), payments: cash(110_000) });
      await world.settle();
      let manager = await tab.signIn('mai');
      const back = { original: sold.id, lines: [{ row: 'r2', qty: 1 }], payments: cash(55_000) };
      const isReturn = (r) => r.query.get('submit') === 'true';
      let sent = false;
      server.fault = (r) => {
        if (!isReturn(r)) return sent ? 'down' : null;
        sent = true;
        if (how === 'dies') manager.kill();
        return 'lost';
      };
      await Promise.race([assert.rejects(manager.till.giveBack({ ...back, key: 'a' }), code('till.return-pending')), manager.died]);
      server.fault = (r) => (isReturn(r) ? no : r.path.startsWith('/api/doc/PosSale/') && !r.path.endsWith(sold.id) ? get ?? null : null);
      if (how === 'dies') manager = await device.open(undefined, manager.session);
      if (how === 'retry') await manager.till.retry(device.records('outbox')[0].id);
      else await world.advance(400_000);
      assert.equal(device.records('outbox').length, get ? 1 : 0, 'found as soon as it can be');
      if (device.records('outbox').length) {
        const other = await manager.signIn('tam');
        await assert.rejects(other.till.giveBack({ ...back, key: 'b' }), code('till.return-pending'));
        server.fault = () => null;
        manager = await other.signIn('mai');
        await world.advance(400_000);
      }
      assert.deepEqual([device.records('outbox').length, server.receipts().filter((r) => r.data.kind === 'Return').length], [0, 1], how);
    }
  });
}

test('a return that never arrived is refused for good by the rules, also when it was sent before', async () => {
  const { world, tab, server, device } = await sellingWorld();
  const sold = await tab.till.sell(oneLatte());
  await world.settle();
  const manager = await tab.signIn('mai');
  const back = { original: sold.id, lines: [{ row: 'r1', qty: 1 }], payments: cash(55_000), key: 'a' };
  server.fault = (r) => (r.query.get('submit') ? 'down' : null);
  await assert.rejects(manager.till.giveBack(back), code('till.return-pending'));
  server.fault = (r) => (r.query.get('submit') ? { status: 422, body: { code: 'pos.return.window-over', error: 'x' } } : null);
  await assert.rejects(manager.till.giveBack(back), code('pos.return.window-over'));
  assert.equal(device.records('outbox').length, 0);
});

test('a refused return keeps nobody from counting, and is not reported as unsent', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.addManager('tam', 'u-tam', 'Tâm');
  const sold = await tab.till.sell(oneLatte());
  await world.settle();
  const manager = await tab.signIn('mai');
  server.fault = (r) => (r.query.get('submit') ? 'down' : null);
  await assert.rejects(manager.till.giveBack({ original: sold.id, lines: [{ row: 'r1', qty: 1 }], payments: cash(55_000) }), code('till.return-pending'));
  let next = await manager.signIn('an');
  await assert.rejects(next.till.startCounting(), code('till.outbox-not-empty'));
  next = await next.signIn('tam');
  server.fault = (r) => (r.query.get('submit') ? { status: 422, body: { code: 'pos.return.window-over', error: 'x' } } : null);
  assert.deepEqual(await next.till.sendFor('u-mai'), { sent: 0, left: 0 });
  assert.equal(device.records('outbox').length, 1, 'its manager can still see why');
  next = await next.signIn('an');
  await next.till.startCounting();
  assert.equal(next.till.state.phase, 'counting');
});

test('two tabs that give back the same receipt at one moment make one return', async () => {
  const { world, tab, server, device } = await sellingWorld();
  const sold = await tab.till.sell({ lines: latte(2), payments: cash(110_000) });
  await world.settle();
  const one = await tab.signIn('mai');
  const two = await device.open(undefined, new Map(one.session));
  await world.settle();
  const back = { original: sold.id, lines: [{ row: 'r2', qty: 1 }], payments: cash(55_000) };
  server.fault = (r) => (r.query.get('submit') ? 'down' : null);
  await Promise.allSettled([one.till.giveBack({ ...back, key: 'a' }), two.till.giveBack({ ...back, key: 'b' })]);
  assert.equal(device.records('outbox').length, 1);
});

test('a receipt that differs on the server shows both, also without a connection, and what the server has can be given back', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.fault = () => 'down';
  const sold = await tab.till.sell(oneLatte());
  assert.equal((await tab.till.receipt(sold.id)).onServer, null);
  instead(server, device.data.outbox.get(sold.id), DIFFERENT['another total']);
  server.fault = () => null;
  await world.advance(120_000);
  server.fault = () => 'down';
  const next = await tab.reload();
  for (const shown of [await next.till.receipt(sold.id), (await next.till.receipts())[0]]) {
    assert.deepEqual([shown.total, shown.onServer.total, shown.onServer.id, shown.onServer.sync, shown.onServer.onServer], [55_000, 50_000, sold.id, 'sent', null]);
    assert.ok(Object.isFrozen(shown.onServer.lines));
  }
  server.fault = () => null;
  const manager = await next.signIn('mai');
  const { onServer } = await manager.till.receipt(sold.id);
  const back = { original: sold.id, lines: [{ row: onServer.lines[0].row, qty: 1 }], key: 'k' };
  const preview = await manager.till.previewReturn(back);
  const given = await manager.till.giveBack({ ...back, payments: cash(preview.total) });
  assert.deepEqual([given.sync, given.original.id], ['sent', sold.id]);
  assert.equal((await manager.till.receipt(sold.id)).sync, 'attention', 'the receipt of the device is still unexplained');
});

// --- The clock, the menu and the register ---

const BREAD = [{ row: 'a', item: 'BREAD', qty: 1, options: [] }];

test('a wrong clock charges the right price, and somebody is told', async () => {
  const { world, tab, server, device } = await sellingWorld();
  assert.equal(tab.till.state.clockAhead, null);
  device.skew = 5 * 3600_000;                // 10:00 in the shop, 15:00 on the device: no happy hour yet
  await world.advance(5_000);
  assert.equal(tab.till.state.clockAhead, 5 * 3600);
  assert.equal(tab.till.price(BREAD).total, 15_000);
  const receipt = await tab.till.sell({ lines: BREAD, payments: cash(15_000) });
  assert.match(receipt.time, /^2026-12-25T10:/);
  assert.ok(!tab.till.state.book.old);
  await world.settle();
  assert.equal(server.receipts()[0].data.clock_offset, 5 * 3600);
  // Set right without a connection. The till must not correct it a second time.
  server.fault = () => 'down';
  device.skew = 0;
  await world.advance(4.5 * 3600_000);       // 14:30
  assert.equal(tab.till.price(BREAD).total, 7_500);
  assert.equal(tab.till.state.clockAhead, null);
});

test('a clock that was set back without a connection is remembered over a reload', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.fault = () => 'down';
  device.skew = -3 * 3600_000;
  await world.advance(6_000);
  const next = await tab.reload();
  const { time } = await next.till.sell(oneLatte());
  assert.match(time, /^2026-12-25T10:0/);
  assert.equal(JSON.parse(device.records('outbox')[0].body).clock_offset, -3 * 3600);
  server.fault = () => null;
  await world.advance(120_000);
  assert.equal(next.till.state.clockAhead, -3 * 3600);
});

test('without a connection the right time survives a clock that is set back and right again, reloads and sleep', async () => {
  const HOUR = 3600_000;
  const steps = {
    back: async (w) => { w.device.skew -= 3 * HOUR; await w.world.advance(6_000); },
    right: async (w) => { w.device.skew = 20_000; await w.world.advance(6_000); },   // by hand
    reload: async (w) => { w.tab = await w.tab.reload(); await w.world.settle(); },
    sleep: async (w) => { w.device.slept += HOUR; await w.world.advance(HOUR); await w.world.advance(6_000); },
  };
  for (const story of ['back', 'back right', 'back reload', 'back right reload', 'back reload right', 'sleep', 'sleep back', 'back sleep', 'back sleep right', 'back reload sleep right',
    'back sleep reload', 'back right sleep', 'back right back', 'back right back reload right']) {
    const w = await sellingWorld();
    w.server.fault = () => 'down';
    for (const step of story.split(' ')) await steps[step](w);
    const { time } = await w.tab.till.sell(oneLatte());
    assert.ok(Math.abs(Date.parse(time) - w.world.time) < 30_000, `${story}: ${time}`);
    // The server confirms it, and from then on that counts.
    w.server.fault = () => null;
    await w.world.advance(120_000);
    const { clock_offset: sent } = w.server.receipts()[0].data;
    assert.ok(Math.abs(sent - w.device.skew / 1000) <= 21, `${story}: ${sent}`);
    const next = await w.tab.reload();
    w.server.fault = () => 'down';
    const later = await next.till.sell(oneLatte());
    assert.ok(Math.abs(Date.parse(later.time) - w.world.time) < 3_000, `${story}, then confirmed: ${later.time}`);
  }
});

test('the price that was told holds when the clock is measured before the customer has paid', async () => {
  const { world, tab, server, device } = await sellingWorld();
  device.skew = 5 * 3600_000;
  const at = new Date(world.time + device.skew);
  const { total } = tab.till.price(BREAD, at);
  assert.equal(total, 7_500, 'the till does not know yet that the clock is wrong');
  await world.advance(5_000);
  assert.equal(tab.till.price(BREAD).total, 15_000);
  await tab.till.sell({ lines: BREAD, payments: cash(total), at });
  await world.settle();
  assert.equal(server.receipts().length, 1);
});

test('a menu that this page cannot calculate is left alone until there are newer files', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.book = { version: 'book-2', content: { ...server.book.content, rules: 2 } };
  await world.advance(16 * 60_000);
  assert.deepEqual([tab.till.state.outdated, tab.till.state.book.version, tab.till.state.problem], ['waiting', 'book-1', null]);
  assert.equal(tab.looked, 1);
  assert.equal(tab.till.price(latte()).total, 55_000);
  await tab.till.sell(oneLatte());
  tab.newFiles();
  assert.equal(tab.till.state.outdated, 'ready');
  // A page with newer files stores it, while this one is still open.
  device.data.books.set('shop', { content: server.book.content });
  device.data.meta.set('shop/book', { version: 'book-2', fetchedAt: world.time });
  await world.advance(16 * 60_000);
  assert.deepEqual([tab.till.state.outdated, tab.till.state.book.version], ['ready', 'book-1']);
  assert.equal(tab.till.price(latte()).total, 55_000);
  await tab.till.sell(oneLatte());
  await world.settle();
  assert.equal(server.receipts().length, 2);
  // The menu goes back to rules that it knows.
  server.book = { version: 'book-3', content: { ...server.book.content, rules: 1 } };
  await world.advance(16 * 60_000);
  assert.deepEqual([tab.till.state.outdated, tab.till.state.book.version], [null, 'book-3']);
});

test('a device without any menu that it understands says what to do', async () => {
  const world = new World();
  world.server.book = { version: 'book-2', content: { ...world.server.book.content, rules: 2 } };
  const manager = await (await world.device.open()).signIn('mai', 'shop');
  await assert.rejects(manager.till.bindRegister('K1'), code('till.outdated'));
  assert.equal(manager.till.state.outdated, 'waiting');
});

test('settings that say nothing about signing in are not kept', async () => {
  for (const settings of ['{}', '{"issuer":"x","posClientId":"astra-pos"}', '{"issuer":"https://id.test"}']) {
    const world = new World();
    world.server.fault = (r) => (r.path === '/api/iam/config' ? { status: 200, body: settings } : null);
    const tab = await world.device.open();
    await assert.rejects(tab.till.signIn(), code('till.sign-in-failed'));
    assert.equal(tab.assigned, null);
    world.server.fault = () => null;
    await tab.till.signIn();
    assert.match(tab.assigned, /^https:\/\/id\.test\/realms\/astra\//);
  }
});

test('a device keeps its register until the receipts of it are sent', async () => {
  const { world, tab, server } = await sellingWorld();
  server.fault = (r) => (r.path === '/api/doc/PosSale' ? 'down' : null);
  await tab.till.sell(oneLatte());
  server.closeShift(server.all('shop', 'PosShift')[0].name);
  const manager = await tab.signIn('mai');
  await world.advance(16 * 60_000);
  await assert.rejects(manager.till.bindRegister('K2'), code('till.register-has-receipts'));
  server.fault = () => null;
  assert.deepEqual(await manager.till.sendFor('u-an'), { sent: 1, left: 0 });
  await manager.till.bindRegister('K2');
  assert.equal(manager.till.state.register.name, 'K2');
});

test('what lies here from another shop is not shown, counted or sent in this one', async () => {
  const { world, tab, server, device } = await sellingWorld();
  server.fault = () => 'down';
  await tab.till.sell(oneLatte());
  const [record] = device.records('outbox');
  device.data.outbox.set('foreign', { ...record, id: 'foreign', tenant: 'other', cashier: 'u-x', cashierName: 'Ẩn danh', state: 'attention', error: { code: 'x' } });   // of a shift with the same name
  server.fault = () => null;
  await world.advance(120_000);
  assert.deepEqual(tab.till.state.outbox.others, []);
  await tab.till.startCounting();
  await tab.till.stopCounting();
  const manager = await tab.signIn('mai');
  assert.deepEqual(await manager.till.sendFor('u-x'), { sent: 0, left: 0 });
  assert.equal(device.data.outbox.get('foreign').state, 'attention');
});
