// What the device remembers. A transaction covers everything in here, is written as a whole or not at all, and two
// transactions that write never overlap, not even those of two tabs: that is what keeps receipt numbers unique.
import { StorageFailed } from './errors.js';

const NAME = 'astra-pos';
/**
 * Raise it to add a store, and only ever add: a tab with older code goes on with the newer database, and nothing here
 * may touch a sale that was not sent.
 */
const VERSION = 1;

/**
 * - `meta`: one value each: the device, the shop and open shift of a tenant, the clock's offset
 * - `books`: the price book of each tenant
 * - `counters`: the highest receipt counter given out, for each tenant, register and business date
 * - `outbox`: receipts that the server has not confirmed. They leave it only when it has, and then into `sent`
 * - `sent`: receipts that the server has, to be searched on the device for some days
 */
export const STORES = ['meta', 'books', 'counters', 'outbox', 'sent'];

/**
 * @typedef {Object} Tx
 * @property {(store: string, key: string) => Promise<any>} get      undefined when there is none
 * @property {(store: string) => Promise<any[]>} all
 * @property {(store: string, key: string, value: any) => Promise<void>} put
 * @property {(store: string, key: string) => Promise<void>} remove
 *
 * @typedef {Object} Store
 * @property {<T>(work: (tx: Tx) => Promise<T>) => Promise<T>} read
 * @property {<T>(work: (tx: Tx) => Promise<T>) => Promise<T>} write   resolves when it is stored. {@code work} may wait for
 *     {@code tx} alone: a transaction ends by itself as soon as it has nothing to do
 */

/** @returns {Store} */
export function openStore(indexedDB) {
  let opened = null;

  const open = (version) => new Promise((resolve, reject) => {
    const request = indexedDB.open(NAME, version);
    request.onupgradeneeded = () => {
      for (const name of STORES) if (!request.result.objectStoreNames.contains(name)) request.result.createObjectStore(name);
    };
    request.onerror = () => reject(request.error);
    request.onsuccess = () => {
      const db = request.result;
      const forget = () => { opened = null; };
      db.onclose = forget;
      // A newer version of the till waits for this. Closing lets what is running finish, and the next use opens it again.
      db.onversionchange = () => { forget(); db.close(); };
      resolve(db);
    };
  });

  function database() {
    opened ??= open(VERSION)
      .catch((e) => { if (e?.name === 'VersionError') return open(undefined); throw e; })   // newer than this code: use it as it is
      .catch((e) => { opened = null; throw e; });
    return opened;
  }

  async function begin(mode) {
    try {
      return (await database()).transaction(STORES, mode, { durability: 'strict' });
    } catch (e) {
      if (e?.name !== 'InvalidStateError') throw e;
      opened = null;   // the browser closed it behind our back; nothing was done yet
      return (await database()).transaction(STORES, mode, { durability: 'strict' });
    }
  }

  async function run(mode, work) {
    let t;
    try { t = await begin(mode); } catch (e) { throw new StorageFailed('open', { cause: e }); }
    const ended = new Promise((resolve, reject) => {
      t.oncomplete = () => resolve();
      t.onabort = () => reject(new StorageFailed('abort', { cause: t.error }));
    });
    ended.catch(() => { });   // looked at below, perhaps after it has happened
    let result;
    try {
      result = await work(access(t));
    } catch (e) {
      try { t.abort(); } catch { /* it has ended already */ }
      await ended.catch(() => { });
      throw e instanceof DOMException ? new StorageFailed('request', { cause: e }) : e;
    }
    await ended;
    return result;
  }

  return { read: (work) => run('readonly', work), write: (work) => run('readwrite', work) };
}

function access(t) {
  const done = (request) => new Promise((resolve, reject) => {
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
  return {
    get: (store, key) => done(t.objectStore(store).get(key)),
    all: (store) => done(t.objectStore(store).getAll()),
    put: (store, key, value) => done(t.objectStore(store).put(value, key)).then(() => { }),
    remove: (store, key) => done(t.objectStore(store).delete(key)).then(() => { }),
  };
}
