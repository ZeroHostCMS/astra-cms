// As much of IndexedDB as store.js uses, with the behaviour that matters to it: a transaction is stored as a whole or
// not at all, ends by itself when it has nothing to do, and those that write wait for each other.

const later = (run) => setImmediate(run);

export class FakeIndexedDB {
  version = 0;
  stores = new Map();
  connections = new Set();
  queue = [];           // transactions; the first ones run
  failCommit = false;

  open(name, version) {
    const request = {};
    later(() => {
      const wanted = version ?? Math.max(this.version, 1);
      if (wanted < this.version) {
        request.error = new DOMException('older', 'VersionError');
        return request.onerror();
      }
      request.result = this.connect();
      if (wanted > this.version) {
        for (const c of [...this.connections]) if (c !== request.result) c.onversionchange?.();
        this.version = wanted;
        request.onupgradeneeded?.();
      }
      request.onsuccess();
    });
    return request;
  }

  connect() {
    const db = {
      closed: false,
      objectStoreNames: { contains: (n) => this.stores.has(n) },
      createObjectStore: (n) => { this.stores.set(n, new Map()); },
      close: () => { db.closed = true; this.connections.delete(db); },
      transaction: (names, mode) => {
        if (db.closed) throw new DOMException('closing', 'InvalidStateError');
        return this.begin(mode);
      },
    };
    this.connections.add(db);
    return db;
  }

  begin(mode) {
    const t = { mode, error: null, requests: [], state: 'waiting', draft: null };
    t.abort = () => {
      if (t.state === 'ended') throw new DOMException('ended', 'InvalidStateError');
      this.end(t, () => t.onabort?.());
    };
    t.objectStore = (name) => {
      const ask = (work) => {
        if (t.state === 'ended') throw new DOMException('ended', 'TransactionInactiveError');
        const request = {};
        t.requests.push(() => { request.result = work(t.draft.get(name)); request.onsuccess(); });
        return request;
      };
      return {
        get: (k) => ask((s) => structuredClone(s.get(k))),
        getAll: () => ask((s) => structuredClone([...s.values()])),
        put: (v, k) => { const copy = structuredClone(v); return ask((s) => { s.set(k, copy); }); },
        delete: (k) => ask((s) => { s.delete(k); }),
      };
    };
    this.queue.push(t);
    later(() => this.advance());
    return t;
  }

  advance() {
    const writing = this.queue.find((t) => t.mode === 'readwrite');
    for (const t of this.queue) {
      if (t.state !== 'waiting' || (t.mode === 'readwrite' && t !== writing)) continue;
      t.state = 'running';
      t.draft = new Map([...this.stores].map(([n, s]) => [n, new Map(s)]));
      later(() => this.step(t));
    }
  }

  step(t) {
    if (t.state === 'ended') return;
    const request = t.requests.shift();
    if (request) {
      request();
      later(() => this.step(t));
    } else if (this.failCommit && t.mode === 'readwrite') {
      t.error = new DOMException('full', 'QuotaExceededError');
      this.end(t, () => t.onabort());
    } else {
      if (t.mode === 'readwrite') this.stores = t.draft;
      this.end(t, () => t.oncomplete());
    }
  }

  end(t, tell) {
    t.state = 'ended';
    this.queue = this.queue.filter((other) => other !== t);
    later(() => { tell(); this.advance(); });
  }
}
