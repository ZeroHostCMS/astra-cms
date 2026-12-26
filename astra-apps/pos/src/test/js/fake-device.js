// A device with several tabs, any of which can die between two steps: what it was waiting for then never comes, what
// it had stored stays, and its locks are free.
import { createHash } from 'node:crypto';
import { createTill } from '../../main/resources/META-INF/resources/pos/till.js';
import { StorageFailed } from '../../main/resources/META-INF/resources/pos/errors.js';
import { STORES } from '../../main/resources/META-INF/resources/pos/store.js';
import { FakeServer } from './fake-server.js';

export const HOME = 'https://till.test/pos/';
const NEVER = new Promise(() => { });

/** The same numbers for the same seed, so that a sequence that fails can be played again. */
export function dice(seed) {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

export class World {
  time = Date.parse('2026-12-25T03:00:00Z');   // 10:00 in the shop

  constructor(seed = 1) {
    this.chance = dice(seed);
    this.server = new FakeServer(() => this.time);
    this.device = new Device(this);
  }

  /** Lets everything that can happen by itself happen. */
  async settle() {
    for (let quiet = 0; quiet < 6;) {
      const before = this.device.steps;
      await new Promise((resolve) => setImmediate(resolve));
      quiet = this.device.steps === before ? quiet + 1 : 0;
    }
  }

  async advance(ms) {
    this.time += ms;
    for (const tab of this.device.tabs) tab.tick();
    await this.settle();
  }
}

export class Device {
  data = Object.fromEntries(STORES.map((s) => [s, new Map()]));
  writing = Promise.resolve();
  held = new Map();     // lock name -> those who have it or wait for it, the holder first
  tabs = new Set();
  steps = 0;
  skew = 0;             // how far its clock is off
  slept = 0;            // while it sleeps, the time that a page can measure stands still
  full = false;         // no transaction can be stored any more
  stored = new Set();   // the id of every receipt that was ever in the outbox

  constructor(world) { this.world = world; }

  records(store) { return [...this.data[store].values()]; }

  async open(url = HOME, session = new Map(), dieIn = Infinity) {
    const tab = new Tab(this, url, session, dieIn);
    this.tabs.add(tab);
    tab.till = await Promise.race([createTill(tab.surroundings()), tab.died]);
    return tab;
  }
}

export class Tab {
  dead = false;
  assigned = null;
  looked = 0;           // how often it asked for newer files of the till
  work = [];
  listeners = [];

  constructor(device, url, session, dieIn) {
    this.device = device;
    this.url = url;
    this.session = session;
    this.dieIn = dieIn;   // steps
    this.died = new Promise((resolve) => { this.whenDead = () => resolve(null); });
  }

  kill() {
    if (this.dead) return;
    this.dead = true;
    this.device.tabs.delete(this);
    for (const line of this.device.held.values()) for (const waiter of line.filter((w) => w.tab === this)) waiter.leave();
    this.whenDead();
  }

  /** Kills this tab and opens the page again as a reload does: the storage of the tab stays. */
  async reload() {
    this.kill();
    return this.device.open(this.url, this.session);
  }

  /** What the tab waits for goes through here. It may not live to see it. */
  async step() {
    this.device.steps++;
    if (--this.dieIn <= 0) this.kill();
    if (this.dead) await NEVER;
  }

  tick() { for (const run of this.work) run(); }

  /** Asks to sign in, and comes back to the page from the end of the last session; `assigned` is then the form. */
  async toForm(tenant) {
    await this.till.signIn(tenant);
    this.kill();
    return this.device.open(this.device.world.server.leave(this.assigned), this.session);
  }

  /** Signs in, up to the question whether the name is right. */
  async identify(who, tenant) {
    const form = await this.toForm(tenant);
    form.kill();
    const back = await this.device.open(this.device.world.server.authorize(form.assigned, who), form.session);
    await this.device.world.settle();
    return back;
  }

  async signIn(who, tenant) {
    const back = await this.identify(who, tenant);
    if (back.till.state.phase === 'confirm-user') await back.till.confirmUser();
    await this.device.world.settle();
    return back;
  }

  store() {
    const { device } = this;
    const run = (writes, work) => {
      const before = writes ? device.writing : Promise.resolve();
      const turn = before.then(async () => {
        await this.step();
        const draft = Object.fromEntries(STORES.map((s) => [s, new Map(device.data[s])]));
        const result = await work({
          get: async (store, key) => { await this.step(); return structuredClone(draft[store].get(key)); },
          all: async (store) => { await this.step(); return structuredClone([...draft[store].values()]); },
          put: async (store, key, value) => {
            await this.step();
            if (!writes) throw new Error('read only');
            draft[store].set(key, structuredClone(value));
          },
          remove: async (store, key) => { await this.step(); draft[store].delete(key); },
        });
        if (!writes) return result;
        await this.step();
        if (this.dead) await NEVER;   // killed by somebody else since that step
        if (device.full) throw new StorageFailed('full');
        device.data = draft;
        for (const id of draft.outbox.keys()) device.stored.add(id);
        await this.step();   // it is stored, and the tab may never learn of it
        return result;
      });
      // The next one starts when this one has ended or its tab has died, and never before those ahead of it have.
      if (writes) device.writing = before.then(() => Promise.race([turn.catch(() => { }), this.died]));
      return turn;
    };
    return { read: (work) => run(false, work), write: (work) => run(true, work) };
  }

  /** What createTill needs of the browser. */
  surroundings() {
    const { device, session } = this;
    const { world } = device;
    return {
      store: this.store(),
      now: () => world.time + device.skew,
      elapsed: () => world.time - device.slept,
      chance: world.chance,
      random: (bytes) => bytes.map(() => Math.floor(world.chance() * 256)),
      sha256: async (text) => new Uint8Array(createHash('sha256').update(text).digest()),
      persist: async () => true,
      tabStorage: { getItem: (k) => session.get(k) ?? null, setItem: (k, v) => { session.set(k, v); }, removeItem: (k) => { session.delete(k); } },
      location: { url: () => new URL(this.url), assign: (url) => { this.assigned = url; }, replace: (url) => { this.url = url; } },
      fetch: async (...args) => {
        await this.step();
        try { return await world.server.fetch(...args); } finally { await this.step(); }
      },
      locks: { request: (name, options, work) => this.lock(name, options, work) },
      channel: {
        postMessage: () => { for (const tab of device.tabs) if (tab !== this) for (const listener of tab.listeners) listener({ data: 'changed' }); },
        addEventListener: (_, listener) => { this.listeners.push(listener); },
      },
      after: () => () => { },
      every: (_, run) => { this.work.push(run); },
      onWake: () => { },
      lookForFiles: () => { this.looked++; },
      onNewFiles: (run) => { this.newFiles = run; },
    };
  }

  async lock(name, { ifAvailable }, work) {
    await this.step();
    if (this.dead) await NEVER;   // killed by somebody else since that step
    const { held } = this.device;
    if (!held.has(name)) held.set(name, []);
    const line = held.get(name);
    if (line.length && ifAvailable) return work(null);
    const me = { tab: this };
    const myTurn = new Promise((resolve) => { me.start = resolve; });
    me.leave = () => {
      const place = line.indexOf(me);
      if (place < 0) return;
      line.splice(place, 1);
      if (place === 0) line[0]?.start();
    };
    line.push(me);
    if (line[0] === me) me.start();
    await myTurn;
    try { return await work({ name }); } finally { me.leave(); }
  }
}

/** A device whose register is bound and whose cashier has opened a shift. */
export async function sellingWorld(seed) {
  const world = new World(seed);
  let tab = await world.device.open();
  tab = await tab.signIn('mai', 'shop');
  await tab.till.bindRegister('K1');
  tab = await tab.signIn('an', 'shop');
  await tab.till.openShift({ openingCash: 500_000 });
  await world.settle();
  return { world, tab, server: world.server, device: world.device };
}

export const latte = (qty = 1) => [{ row: `r${qty}`, item: 'LATTE', qty, options: ['SIZE:L'] }];
export const cash = (amount, tendered) => [{ method: 'Cash', amount, ...(tendered ? { tendered } : {}) }];
export const oneLatte = () => ({ lines: latte(), payments: cash(55_000, 100_000) });
