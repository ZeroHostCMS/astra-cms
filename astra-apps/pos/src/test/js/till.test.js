import assert from 'node:assert/strict';
import test from 'node:test';
import { World, cash, latte, oneLatte, sellingWorld } from './fake-device.js';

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
  server.fault = (r) => (r.path === '/api/doc/PosSale' ? 'lost' : null);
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
  assert.deepEqual(tab.till.state.outbox, { waiting: 0, attention: 1, others: [], unconfirmed: null, denied: null });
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
  await tab.till.signIn();
  const url = new URL(world.server.authorize(tab.assigned, 'binh'));
  url.searchParams.set('state', 'of-somebody-else');
  tab.kill();
  const back = await world.device.open(url.href, tab.session);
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
  server.fault = (r) => (isLate(r) ? 'lost' : null);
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
  // Given up: the next receipt takes it, so that none is missing.
  await other.till.releaseNumber('b');
  await next.till.releaseNumber('a');
  assert.equal((await next.till.sell({ ...oneLatte(), key: 'd' })).printedNumber, theirs);
  assert.equal((await next.till.sell({ ...oneLatte(), key: 'e' })).printedNumber, 'K1-261225-0004');
  server.fault = () => null;
  await world.advance(400_000);
  assert.deepEqual(names(server.receipts()).sort(), [1, 2, 3, 4].map((n) => `K1-261225-000${n}`));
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

test('a promise is void once another device may have used the number', async () => {
  const { world, tab, server } = await sellingWorld();
  await tab.till.reserveNumber('old');
  await tab.till.startCounting();
  await tab.till.count(500_000);
  await tab.till.closeShift();
  server.put('shop', 'PosSale', 'elsewhere', { printed_number: 'K1-261225-0001', receipt_number: 'K1-261225-0001', register: 'K1', business_date: '2026-12-25', shift: 'x', lines: [], payments: [], total: 0 }, 'u-binh', 1);
  await tab.till.openShift({ openingCash: 0 });
  assert.equal(await tab.till.reserveNumber('old'), 'K1-261225-0002');
  await tab.till.sell({ ...oneLatte(), key: 'old' });
  await world.settle();
  assert.equal(tab.till.state.outbox.attention, 0);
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
  await tab.till.signIn();
  assert.equal(new URL(tab.assigned).searchParams.get('prompt'), 'login');
  tab.assigned = null;
  const next = await tab.reload();
  await world.advance(120_000);
  assert.deepEqual([next.till.state.signInNeeded, next.assigned], [false, null]);
  // Somebody took the question out of the address, and the last cashier's session answered.
  server.typedAgo = 3600;
  next.session.clear();
  const other = await (await next.reload()).signIn('an');
  assert.equal(other.till.state.signInNeeded, true);
  assert.equal(other.till.state.problem.code, 'till.sign-in-failed');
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
  assert.deepEqual(next.till.state.outbox, { waiting: 0, attention: 0, others: [{ cashier: 'u-an', name: 'An', count: 3 }], unconfirmed: null, denied: null });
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
  server.fault = (r) => (r.query.get('submit') ? 'lost' : null);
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
  const at = new Date('2026-12-25T07:30:00Z');   // 14:30 in the shop, when bread is at half price
  assert.equal(tab.till.price(bread, at).total, 7_500);
  assert.equal(tab.till.price(bread, new Date('2026-12-25T09:30:00Z')).total, 15_000);
  await tab.till.sell({ lines: bread, payments: cash(7_500), at });
  await world.settle();
  const [sale] = server.receipts();
  assert.equal(sale.data.clock_offset, 10_800);
  assert.equal(sale.data.device_time, '2026-12-25T14:30:00+07:00');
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
