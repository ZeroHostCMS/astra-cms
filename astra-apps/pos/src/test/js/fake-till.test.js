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
