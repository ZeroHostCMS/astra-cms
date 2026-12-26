import assert from 'node:assert/strict';
import test from 'node:test';
import { StorageFailed } from '../../main/resources/META-INF/resources/pos/errors.js';
import { nextCounter } from '../../main/resources/META-INF/resources/pos/outbox.js';
import { STORES, openStore } from '../../main/resources/META-INF/resources/pos/store.js';
import { FakeIndexedDB } from './fake-indexed-db.js';

test('what was written is there for the next one who opens it', async () => {
  const db = new FakeIndexedDB();
  await openStore(db).write(async (tx) => { await tx.put('outbox', 'a', { id: 'a' }); });
  assert.deepEqual(await openStore(db).read((tx) => tx.all('outbox')), [{ id: 'a' }]);
});

test('an error in the middle leaves nothing of the transaction', async () => {
  const store = openStore(new FakeIndexedDB());
  await assert.rejects(store.write(async (tx) => {
    await tx.put('counters', 'k', 1);
    await tx.put('outbox', 'a', { id: 'a' });
    throw new Error('mine');
  }), /mine/);
  assert.deepEqual(await store.read(async (tx) => [await tx.get('counters', 'k'), await tx.all('outbox')]), [undefined, []]);
});

test('a write is not done before it is stored: a device that is full says so', async () => {
  const db = new FakeIndexedDB();
  const store = openStore(db);
  await store.read((tx) => tx.all('meta'));
  db.failCommit = true;
  await assert.rejects(store.write((tx) => tx.put('outbox', 'a', { id: 'a' })), StorageFailed);
  db.failCommit = false;
  assert.deepEqual(await store.read((tx) => tx.all('outbox')), []);
});

test('two tabs that count at one moment get different numbers', async () => {
  const db = new FakeIndexedDB();
  const tabs = [openStore(db), openStore(db)];
  const register = { tenant: 't', register: 'K1', businessDate: '2026-12-25' };
  const counters = await Promise.all(Array.from({ length: 30 }, (_, i) => tabs[i % 2].write((tx) => nextCounter(tx, register))));
  assert.deepEqual(counters.sort((a, b) => a - b), Array.from({ length: 30 }, (_, i) => i + 1));
});

test('a newer database keeps every sale, and the tab with older code goes on with it', async () => {
  const db = new FakeIndexedDB();
  const old = openStore(db);
  await old.write((tx) => tx.put('outbox', 'a', { id: 'a' }));
  await new Promise((resolve) => {
    const request = db.open('astra-pos', 2);
    request.onupgradeneeded = () => request.result.createObjectStore('something-new');
    request.onsuccess = resolve;
  });
  await old.write((tx) => tx.put('outbox', 'b', { id: 'b' }));
  assert.equal((await openStore(db).read((tx) => tx.all('outbox'))).length, 2);
});

test('a connection that the browser closed is opened again', async () => {
  const db = new FakeIndexedDB();
  const store = openStore(db);
  await store.write((tx) => tx.put('meta', 'a', 1));
  for (const c of [...db.connections]) c.close();
  assert.equal(await store.read((tx) => tx.get('meta', 'a')), 1);
  assert.deepEqual([...db.stores.keys()], STORES);
});
