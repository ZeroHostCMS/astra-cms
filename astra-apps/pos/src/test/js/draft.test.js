import assert from 'node:assert/strict';
import { test } from 'node:test';
import { claimDraft, newDraft } from '../../main/resources/META-INF/resources/pos/draft.js';

class Storage {
  map = new Map();
  get length() { return this.map.size; }
  key(i) { return [...this.map.keys()][i]; }
  getItem(k) { return this.map.get(k) ?? null; }
  setItem(k, v) { this.map.set(k, v); }
  removeItem(k) { this.map.delete(k); }
}

/** Locks of one browser; `close` drops those of one window. */
class Locks {
  held = new Map();
  window(id) {
    return { request: async (name, _options, use) => {
      if (this.held.has(name)) return use(null);
      this.held.set(name, id);
      return use({ name });
    } };
  }
  close(id) { for (const [name, owner] of this.held) if (owner === id) this.held.delete(name); }
}

const wait = async () => {};
const withLine = () => ({ ...newDraft('t1'), lines: [{ row: 'a', item: 'COCA', qty: 2, options: [], title: 'Coca', optionTitles: [] }] });

const received = (...amounts) => ({ paid: amounts.map((amount) => ({ method: 'Cash', amount, at: '2026-12-25T02:00:00.000Z' })), taken: { shift: 'SHF-1', by: 'u-an', name: 'An' } });

test('a cart comes back with its key when its window is gone', async () => {
  const storage = new Storage();
  const locks = new Locks();
  const first = await claimDraft({ storage, locks: locks.window(1), wait });
  assert.equal(first.restored, false);
  const draft = withLine();
  assert.equal(first.save(draft), true);
  locks.close(1);
  const next = await claimDraft({ storage, locks: locks.window(2), wait });
  assert.equal(next.restored, true);
  assert.equal(next.draft.key, draft.key);
  assert.deepEqual(next.draft.lines, draft.lines);
});

test('a second window does not take the cart of one that is still open', async () => {
  const storage = new Storage();
  const locks = new Locks();
  (await claimDraft({ storage, locks: locks.window(1), wait })).save(withLine());
  const second = await claimDraft({ storage, locks: locks.window(2), wait });
  assert.equal(second.restored, false);
  assert.deepEqual(second.draft.lines, []);
});

test('an empty cart leaves nothing behind, but money already received does', async () => {
  const storage = new Storage();
  const { save } = await claimDraft({ storage, locks: undefined, wait });
  save(withLine());
  save({ ...newDraft(), ...received(1000) });
  assert.equal(storage.length, 1);
  save(newDraft());
  assert.equal(storage.length, 0);
});

test('damaged content is ignored, and a refusing storage is reported', async () => {
  const storage = new Storage();
  storage.setItem('astra-pos.cart.x', '{"key":');
  storage.setItem('astra-pos.cart.z', JSON.stringify({ key: 'k', lines: [], paid: received(1000).paid }));   // whose money is it?
  storage.setItem('astra-pos.cart.y', '{"key":"k","lines":[{"qty":-1}],"paid":[]}');
  const { restored, save } = await claimDraft({ storage, locks: undefined, wait });
  assert.equal(restored, false);
  storage.setItem = () => { throw new Error('full'); };
  assert.equal(save(withLine()), false);
});

test('nothing about the buyer is written, and a stored cart has every field of a new one', async () => {
  const storage = new Storage();
  const { save } = await claimDraft({ storage, locks: undefined, wait });
  save({ ...withLine(), buyer: { name: 'Khách A' }, invoice: true, payAt: new Date(), later: 'a field that nobody thought about' });
  const written = [...storage.map.values()].join();
  assert.doesNotMatch(written, /Khách A|buyer|payAt|later/);
  assert.equal(JSON.parse(written).invoice, true, 'that there was one');
  storage.setItem('astra-pos.cart.old', JSON.stringify({ key: 'k', lines: withLine().lines, ...received(1000) }));   // as if some of the fields had been added since
  const { draft } = await claimDraft({ storage, locks: undefined, wait });
  assert.deepEqual(Object.keys(newDraft()).filter((field) => !(field in draft)), []);
});

test('a cart with money received is taken up first, and that of another window is told of', async () => {
  const storage = new Storage();
  const locks = new Locks();
  const first = await claimDraft({ storage, locks: locks.window(1), wait });
  const second = await claimDraft({ storage, locks: locks.window(2), wait });
  const paid = { ...withLine(), ...received(1000, 500) };
  first.save(paid);
  assert.deepEqual([first.elsewhere(), second.elsewhere()], [0, 1500]);
  await new Promise((resolve) => { setTimeout(resolve, 5); });
  second.save(withLine());   // newer, but without money
  locks.close(1);
  locks.close(2);
  assert.equal((await claimDraft({ storage, locks: locks.window(3), wait })).draft.key, paid.key);
});
