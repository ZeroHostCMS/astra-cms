// Random days at a till: the connection, the tabs, the sessions, the shift and the clock fail in any order. At the end
// each sale is on the server exactly once, whatever happened.
import assert from 'node:assert/strict';
import test from 'node:test';
import { cash, dice, latte, sellingWorld } from './fake-device.js';

const DAYS = Number(process.env.TILL_DAYS ?? 150);
const STEPS = 60;

async function day(seed) {
  const { world, tab: first, server, device } = await sellingWorld(seed);
  const chance = dice(seed * 7919);
  const pick = (list) => list[Math.floor(chance() * list.length)];
  const story = [];
  const given = new Map();      // receipts that a customer was handed
  let carts = 0;
  let failed = 0;               // sales that sell() refused; none of them may exist
  let tabs = [first];
  let weather = () => null;
  server.fault = (r) => weather(r);

  const faults = {
    calm: () => () => null,
    down: () => () => 'down',
    flaky: () => () => pick([null, null, 'down', 'lost']),
    lost: () => (r) => (r.method === 'POST' && r.path === '/api/doc/PosSale' ? 'lost' : null),
    busy: () => (r) => (r.path === '/api/doc/PosSale' && r.method === 'POST' && chance() < 0.7
      ? { status: 503, headers: { 'Retry-After': '2' }, body: { error: 'x', code: pick(['doc.idempotency.busy', 'pos.sale.busy']), params: {} } } : null),
    broken: () => () => (chance() < 0.4 ? { status: pick([500, 502, 504]), body: 'oops' } : null),
    stranger: () => () => (chance() < 0.5 ? { status: 200, body: '<html>Wi-Fi</html>' } : null),
  };

  const alive = async () => {
    tabs = tabs.filter((t) => !t.dead);
    if (!tabs.length) tabs.push(await device.open(undefined, new Map(), undefined));
    return pick(tabs);
  };

  async function sell(tab) {
    const qty = 1 + Math.floor(chance() * 3);
    if (chance() < 0.25) tab.dieIn = 1 + Math.floor(chance() * 60);
    const key = `cart-${++carts}`;
    const promised = chance() < 0.4 ? await Promise.race([tab.till.reserveNumber(key).catch(() => null), tab.died]) : null;
    if (tab.dead) return;
    if (promised && chance() < 0.3) { await Promise.race([tab.till.releaseNumber(key).catch(() => { }), tab.died]); return; }
    const selling = tab.till.sell({ key, lines: latte(qty), payments: cash(55_000 * qty) }).then((r) => { given.set(r.id, r); if (promised) assert.equal(r.printedNumber, promised); }, () => { failed++; });
    if (chance() < 0.5) await Promise.race([selling, tab.died]);   // or the next thing happens meanwhile
  }

  const events = {
    sell,
    weather: async () => { const name = pick(Object.keys(faults)); story.push(name); weather = faults[name](); },
    wait: () => world.advance(Math.floor(chance() * 90_000)),
    reload: async (tab) => { tabs.push(await tab.reload()); },
    secondTab: async (tab) => { if (tabs.length < 3) tabs.push(await device.open(undefined, new Map(tab.session))); },
    die: async (tab) => { tab.dieIn = 1 + Math.floor(chance() * 40); },
    dieWhileOpening: async (tab) => {
      tab.kill();
      tabs.push(await device.open(tab.url, tab.session, 1 + Math.floor(chance() * 30)));
    },
    sessionEnds: async () => { server.refreshable.clear(); server.accepted.clear(); },
    signIn: async (tab) => {
      await Promise.race([tab.till.signIn('shop').catch(() => { }), tab.died]);
      if (tab.dead || !tab.assigned) return;
      tab.kill();
      const form = await device.open(server.leave(tab.assigned), tab.session);
      if (!form.assigned || chance() < 0.1) { form.assigned = null; tabs.push(form); return; }   // or the cashier goes back from the form
      form.kill();
      const back = await device.open(server.authorize(form.assigned, 'an'), form.session);
      tabs.push(back);
      await world.settle();
      if (chance() < 0.8) await Promise.race([back.till.confirmUser().catch(() => { }), back.died]);
    },
    itIsMe: async (tab) => { await Promise.race([tab.till.confirmUser().catch(() => { }), tab.died]); },
    clock: async () => { device.skew = Math.floor((chance() - 0.5) * 7 * 24 * 3600_000); },
    closedByManager: async () => {
      const open = server.all('shop', 'PosShift').find((s) => s.docstatus === 0);
      if (open && chance() < 0.3) server.closeShift(open.name);
    },
    openShift: async (tab) => { if (tab.till.state.phase === 'no-shift') await Promise.race([tab.till.openShift({ openingCash: 0 }).catch(() => { }), tab.died]); },
    count: async (tab) => { await Promise.race([tab.till.startCounting().catch(() => { }), tab.died]); },
    answer: async (tab) => {
      const { unconfirmed } = tab.till.state.outbox;
      if (unconfirmed) await Promise.race([tab.till[pick(['confirmReceipts', 'denyReceipts'])](unconfirmed.ids).catch(() => { }), tab.died]);
    },
    goOn: async (tab) => { await Promise.race([tab.till.stopCounting().catch(() => { }), tab.died]); },
  };
  const often = ['sell', 'sell', 'sell', 'sell', 'weather', 'wait', 'wait', 'goOn', 'openShift', 'signIn', ...Object.keys(events)];

  for (let i = 0; i < STEPS; i++) {
    const tab = await alive();
    if (tab.dead) continue;
    const name = pick(often);
    story.push(name);
    await events[name](tab);
  }

  // Everything works again, and the cashier signs in.
  weather = () => null;
  for (const t of device.tabs) t.dieIn = Infinity;
  await world.settle();
  for (const t of [...device.tabs]) t.kill();
  await world.settle();
  const last = await (await device.open()).signIn('an', 'shop');
  for (let i = 0; i < 5; i++) await world.advance(400_000);
  const asked = device.records('outbox');
  assert.ok(asked.every((r) => r.unsigned && !server.get('shop', 'PosSale', r.id)), `only what the cashier has not confirmed is left, and is nowhere else; seed ${seed}`);
  const { unconfirmed, denied } = last.till.state.outbox;
  await last.till.confirmReceipts([...unconfirmed?.ids ?? [], ...denied?.ids ?? []]);
  for (let i = 0; i < 5; i++) await world.advance(400_000);

  const say = `seed ${seed}: ${story.join(' ')}`;
  assert.deepEqual(device.records('outbox').map((r) => [r.state, r.error?.code]), [], say);
  assert.equal(last.till.state.outbox.waiting, 0, say);
  const receipts = server.receipts();
  const ids = receipts.map((r) => r.name).sort();
  assert.equal(new Set(ids).size, ids.length, say);
  assert.deepEqual(ids, [...device.stored].sort(), `what was stored is what the server has; ${say}`);
  for (const [id, r] of given) {
    const doc = server.get('shop', 'PosSale', id);
    assert.ok(doc?.docstatus === 1, `a receipt that was handed out is missing; ${say}`);
    assert.deepEqual([doc.data.total, doc.data.printed_number], [r.total, r.printedNumber], say);
  }
  const printed = receipts.map((r) => r.data.printed_number);
  assert.equal(new Set(printed).size, printed.length, `two receipts have one number; ${say}`);
  assert.equal(new Set(receipts.map((r) => r.data.receipt_number)).size, receipts.length, say);
  return { sold: given.size, stored: device.stored.size, late: receipts.filter((r) => r.data.late).length, failed };
}

test(`${DAYS} random days, and every sale is on the server exactly once`, async (t) => {
  const sum = { sold: 0, stored: 0, late: 0, failed: 0 };
  for (let seed = 1; seed <= DAYS; seed++) {
    const result = await day(seed);
    for (const k of Object.keys(sum)) sum[k] += result[k];
  }
  t.diagnostic(JSON.stringify(sum));
  assert.ok(sum.sold > DAYS * 3 && sum.late > 0 && sum.stored > sum.sold && sum.failed > 0, 'the days are worth something');
});
