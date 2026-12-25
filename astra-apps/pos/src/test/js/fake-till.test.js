// The fake till has to behave like the contract where the screen relies on it, or the screen is tested against nothing.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { FakeTill, optionsFrom } from './fake-till.js';

const lines = [{ row: 'a', item: 'COCA', qty: 2, options: [] }];
const cash = [{ method: 'Cash', amount: 36_000, tendered: 50_000 }];

test('the same key sells once', async () => {
  const till = new FakeTill({ sendAfter: 0 });
  const [one, two] = await Promise.all([till.sell({ key: 'k', lines, payments: cash }), till.sell({ key: 'k', lines, payments: cash })]);
  assert.equal(one.id, two.id);
  assert.equal(till.stored.length, 1);
  assert.equal(one.payments[0].change, 14_000);
  assert.equal((await till.sold('k')).id, one.id);
  assert.equal(await till.sold('other'), null);
});

test('payments that miss the total are refused and store nothing', async () => {
  const till = new FakeTill();
  await assert.rejects(till.sell({ key: 'k', lines, payments: [{ method: 'Cash', amount: 1 }] }), { code: 'pos.payment.total-differs' });
  assert.equal(till.stored.length, 0);
});

test('a cashier counts twice, a manager as often as needed', async () => {
  const till = new FakeTill({ phase: 'counting' });
  assert.deepEqual(await till.count(1), { countsLeft: 1 });
  assert.deepEqual(await till.count(1), { countsLeft: 0 });
  await assert.rejects(till.count(1), { code: 'pos.shift.counted-too-often' });
  assert.deepEqual(await new FakeTill({ phase: 'counting', manager: true }).count(1), { countsLeft: null });
});

test('the address chooses the situation', () => {
  assert.deepEqual(optionsFrom('?online=0&items=300&phase=no-shift'), { online: false, items: 300, phase: 'no-shift' });
});

test('a return whose connection breaks stays one return, and is not sent until the connection is back', async () => {
  const till = new FakeTill({ manager: true, history: 1 });
  const [sale] = await till.receipts();
  const back = { key: 'r-1', original: sale.id, lines: [{ row: sale.lines[0].row, qty: 1 }], payments: [] };
  till.failNext('giveBack', 'till.return-pending');
  await assert.rejects(till.giveBack(back), { code: 'till.return-pending' });
  assert.equal((await till.sold('r-1')).sync, 'waiting');
  await assert.rejects(till.giveBack(back), { code: 'till.return-pending' });
  till.set({ online: true });
  assert.equal((await till.giveBack(back)).sync, 'sent');
  assert.equal((await till.receipts()).filter((r) => r.kind === 'Return').length, 1);
});

test('a number is promised to one cart, used by its sale, and given to nobody else when the cart is given up', async () => {
  const till = new FakeTill({ sendAfter: 0 });
  const number = await till.reserveNumber('k');
  assert.equal(await till.reserveNumber('k'), number);
  assert.notEqual((await till.sell({ key: 'other', lines, payments: cash })).printedNumber, number);
  assert.equal((await till.sell({ key: 'k', lines, payments: cash })).printedNumber, number);
  const next = await till.reserveNumber('given up');
  await till.releaseNumber('given up');
  assert.notEqual(await till.reserveNumber('new'), next);
  assert.notEqual(await till.reserveNumber('given up'), next);
});

test('receipts that nobody signed for wait for an answer, and none of them is dropped', async () => {
  const till = new FakeTill({ unsigned: 2, sendAfter: 0 });
  const { ids, count } = till.state.outbox.unconfirmed;
  assert.deepEqual([count, till.state.outbox.waiting], [2, 2]);
  await till.denyReceipts([ids[0]]);
  await till.confirmReceipts([ids[1]]);
  assert.deepEqual([till.state.outbox.unconfirmed, till.state.outbox.denied.ids], [null, [ids[0]]]);
  assert.equal((await till.receipts({ ids })).length, 2);
});

test('after signing in the till waits until the user has said that the name is theirs', async () => {
  const till = new FakeTill({ signInNeeded: true });
  await till.signIn();
  assert.equal(till.state.phase, 'confirm-user');
  await till.confirmUser();
  assert.equal(till.state.phase, 'selling');
});

test('every receipt says whether it was refused for good, and what the server has instead', async () => {
  const till = new FakeTill({ manager: true, attention: 1, waiting: 1, differs: 1 });
  const receipts = await till.receipts({ limit: 200 });
  assert.ok(receipts.length >= 3);
  for (const r of receipts) assert.deepEqual([r.refused, r.onServer === null || typeof r.onServer === 'object'], [false, true]);
});
