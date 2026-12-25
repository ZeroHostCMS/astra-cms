// Receipts on their way to the server. A receipt that was handed out is in here until the server has it, and the server
// has it once: it is named by an identifier made on the device, and every repeat is the same request to the letter.
//
// A tab can die between any two steps. Whatever it was doing, the receipt is then still in here, and is sent again.
import { StorageFailed, Unreachable, SignInNeeded } from './errors.js';

/** How long a receipt that the server has can be found on the device. */
const KEEP_SENT = 7 * 24 * 3600 * 1000;
/** A lost device guesses the next number when one is taken. More than so many tries mean that something else is wrong. */
const MOST_NUMBERS = 200;
/** So often in a row a receipt may get no answer that is of use, before a person is told. */
const TRIES = 8;
/** With no other receipt to compare it with, it takes this long to say that the receipt is the reason and not the server. */
const LONG = 3600_000;
/** After so many receipts in a row without an answer a round ends, because each may take as long as a timeout. */
const SILENT = 3;
const SILENT_NOW = 10;
/** So many receipts in a row for which the server does not even answer the question where they are, when somebody waits for the round. */
const DOWN_NOW = 2;
/** When it may as well be the server, a receipt pauses no longer than this, so that all go on soon after it is back. */
const SHORT = 30_000;
/** Refusals of the rules for receipts. They come after the server has looked for the receipt, so it did not have it. */
const BY_THE_RULES = /^(pos|doctype)\./;

/** The server may already have the receipt; only looking for it can tell. */
const MAYBE_THERE = ['doc.idempotency.conflict', 'doc.already-exists', 'pos.sale.already-submitted'];
/** Somebody else was changing the same thing at that moment. */
const ONLY_NOW = ['doc.concurrent-modification', 'doc.idempotency.busy', 'pos.sale.busy'];

/**
 * @typedef {Object} Waiting      a record of the outbox
 * @property {string} id          the receipt's identifier and the Idempotency-Key
 * @property {number} seq         receipts are sent in this order
 * @property {string} tenant
 * @property {string} cashier     who made it: only with their token it is sent, or by a manager for them
 * @property {string} cashierName
 * @property {string} shift
 * @property {string} register
 * @property {string} businessDate
 * @property {number} counter
 * @property {string} body        the request, exactly as it is sent
 * @property {?string} lateBody   what is sent instead since the server said that the shift is closed
 * @property {boolean} guessed    the number may be taken, because the device had lost its data in this shift
 * @property {'waiting'|'attention'} state
 * @property {boolean} [trying]   needs attention, because the server takes others and not this one, and is still sent again and
 *                                again: nobody knows whether it arrived. Without it, attention means that the server refused it
 * @property {boolean} [tried]    a return that was sent before, and what the server said is not known. Later refusals can then come from
 *                                something that never looked whether it has it
 * @property {?Object} [onServer] what the server has under this identifier, when that is something else
 * @property {null|'asked'|'denied'} unsigned   made while nobody was signed in: the cashier has not said yet whether it is theirs, or has
 *                                said that it is not. Until they say yes, only a manager sends it for them
 * @property {?{code: string, params: Object, message: ?string}} error
 * @property {Object} receipt     as the screen shows it
 */

/**
 * @param {Object} env
 * @param {import('./store.js').Store} env.store
 * @param {() => number} env.now
 * @param {() => number} env.elapsed   milliseconds of a clock that nobody can set
 * @param {() => number} env.chance    from 0 up to 1
 * @param {{request: Function}} [env.locks]   Web Locks
 * @param {(record: Waiting, method: string, path: string, options?: Object) => Promise<import('./api.js').Answer>} ask
 *     asks the server in the name of whoever may send this record
 * @param {{number: (register: string, businessDate: string, counter: number) => string, total: (record: Waiting, data: Object) => boolean,
 *     same: (record: Waiting, data: Object) => boolean, shown: (record: Waiting, doc: Object) => ?Object, wroteAt: () => number}} rules
 *     same: whether a document of the server says what the receipt says; shown: such a document as a receipt; wroteAt: when, by
 *     `elapsed`, the server last answered a request that writes something else than a receipt
 * @param {(what: 'changed'|'closed') => void} tell   closed: the server said that a shift is
 */
export function createOutbox({ store, now, elapsed, chance, locks }, ask, rules, tell) {
  /** When to try a receipt again. Only in memory: after a restart everything is tried at once. */
  const pauses = new Map();
  /** How many receipts the server has taken or refused. While it grows, the server works. */
  let decided = 0;
  /** For browsers without Web Locks: at least this tab sends one thing at a time. */
  let alone = Promise.resolve();

  function pause(id, atLeast) {
    const tries = (pauses.get(id)?.tries ?? 0) + 1;
    pauses.set(id, { ...pauses.get(id), tries, until: elapsed() + Math.max(atLeast ?? 0, backoff(tries, chance)) });
  }

  /**
   * The server works, and said nothing of use about this receipt. Something in it may be the reason, such as an address that a
   * firewall dislikes. A person is told once others got through since, or after a long time in which the server wrote other
   * things: a server in trouble says nothing about a receipt. It is sent again all the same.
   */
  async function strike(record, atLeast) {
    pause(record.id, atLeast);
    await count(record);
  }

  async function count(record) {
    const p = pauses.get(record.id);
    p.strikes = (p.strikes ?? 0) + 1;
    p.first ??= { at: elapsed(), decided };
    const alone = decided > p.first.decided || (elapsed() - p.first.at >= LONG && rules.wroteAt() > p.first.at);
    if (record.state !== 'waiting' || p.strikes < TRIES || !alone) return;
    await change(record.id, (r) => (r.state === 'waiting' ? { ...r, state: 'attention', trying: true, error: { code: 'till.not-taken', params: {}, message: null } } : r));
  }

  /** Runs {@code work} while no other tab sends for this cashier. Without {@code wait}, answers null when one does. */
  async function exclusively(cashier, wait, work) {
    if (locks) return locks.request(`astra-pos-send/${cashier}`, wait ? {} : { ifAvailable: true }, (lock) => (lock ? work() : null));
    const turn = alone.then(work);
    alone = turn.catch(() => { });
    return turn;
  }

  /**
   * Sends what waits, in order; one that fails does not hold up the others.
   * @param {string} cashier
   * @param {{now?: boolean, only?: string, tenant?: string, vouched?: boolean, again?: boolean}} [how]   now: also what is pausing, and after another
   *     tab instead of not at all; vouched: a manager sends, also what the cashier has not confirmed; again: also sales that were
   *     refused, because the reason may be gone
   * @returns {Promise<{sends: boolean, reached: boolean}>} sends: false when another tab is sending
   */
  async function flush(cashier, how = {}) {
    const result = await exclusively(cashier, how.now, async () => {
      const records = await store.read((tx) => tx.all('outbox'));
      const strikes = (r) => pauses.get(r.id)?.strikes ?? 0;
      const wanted = records.filter((r) => r.cashier === cashier && (!how.only || r.id === how.only) && (!how.tenant || r.tenant === how.tenant)
        && isOpen(r, how.again) && (how.vouched || !r.unsigned)).sort((a, b) => strikes(a) - strikes(b) || a.seq - b.seq);
      let silent = 0;
      let down = 0;
      for (const { id } of wanted) {
        if (!how.now && (pauses.get(id)?.until ?? 0) > elapsed()) continue;
        try {
          await send(id, how.again);
          silent = down = 0;
        } catch (e) {
          if (e instanceof StorageFailed) return { sends: true, reached: true };   // what was sent will be sent again
          if (e instanceof SignInNeeded) return { sends: true, reached: false };
          if (!(e instanceof Unreachable)) throw e;
          if (await isOnlyThis(id)) down = 0;
          else if (++down >= (how.now ? DOWN_NOW : 1)) return { sends: true, reached: false };   // the next round begins with another one
          if (++silent >= (how.now ? SILENT_NOW : SILENT)) break;
        }
      }
      return { sends: true, reached: true };
    });
    return result ?? { sends: false, reached: true };
  }

  /**
   * Whether a receipt is sent. A return that was refused is not: its customer was told so, and got no money. Nor is a sale
   * whose name holds something else on the server, which no correction of the shop's settings changes.
   */
  const isOpen = (r, again) => r.state === 'waiting' || r.trying === true
    || (again === true && r.receipt.kind === 'Sale' && !MAYBE_THERE.includes(r.error?.code));

  /** After a request without an answer: whether the server answers when it is asked for the same receipt. */
  async function isOnlyThis(id) {
    let record;
    try {
      record = await store.read((tx) => tx.get('outbox', id));
      if (!record) return true;
      const there = await ask(record, 'GET', `/api/doc/PosSale/${id}`);
      // Asking is enough when only the answer was lost.
      if (there.ok && has(record, there.data) && rules.same(record, there.data.data)) await settle(id, there.data);
      else if (there.status >= 500) throw new Unreachable();
      else await strike(record);
      return true;
    } catch (e) {
      if (e instanceof Unreachable) {
        pause(id);
        await count(record);
        const p = pauses.get(id);
        if (p.first.decided === decided) p.until = Math.min(p.until, elapsed() + SHORT);
      } else if (!(e instanceof SignInNeeded || e instanceof StorageFailed)) throw e;
      return false;
    }
  }

  async function send(id, again) {
    let record = await store.read((tx) => tx.get('outbox', id));
    for (let numbers = 0; record && isOpen(record, again);) {
      const { tried } = record;
      // Stored before it is sent: the tab may die before the answer.
      if (record.receipt.kind === 'Return' && !tried) record = await note(record.id, { tried: true });
      if (!record) return;
      const answer = await ask(record, 'POST', '/api/doc/PosSale?submit=true', { body: record.lateBody ?? record.body, headers: { 'Idempotency-Key': record.id } });
      if (answer.ok && has(record, answer.data)) return settle(record.id, answer.data);
      if (answer.codes.includes('pos.shift.closed') && record.lateBody === null && record.receipt.kind === 'Sale') {
        // Stored before it is sent: from the first late request on, every repeat has to be a late one.
        record = await change(record.id, (r) => ({ ...r, lateBody: r.lateBody ?? JSON.stringify({ ...JSON.parse(r.body), late: true }) }));
        tell('closed');
        continue;
      }
      if (answer.codes.includes('pos.sale.receipt-number-taken') && record.guessed && numbers < MOST_NUMBERS) {
        if (numbers++ === 0 && await isThere(record)) return;   // taken by this very sale, whose answer was lost
        record = await renumber(record);
        continue;
      }
      if (answer.codes.some((c) => MAYBE_THERE.includes(c))) {
        const there = await ask(record, 'GET', `/api/doc/PosSale/${record.id}`);
        // That name may hold something else, sent by somebody else: the receipt then exists only here, and stays.
        if (there.ok && has(record, there.data) && rules.same(record, there.data.data)) return settle(record.id, there.data);
        if (there.status >= 500) return pause(record.id, there.retryAfter);
        if (record.receipt.kind === 'Return') return doubt(record.id, answer);
        return refuse(record.id, answer, there.ok && there.data?.docstatus === 1 ? rules.shown(record, there.data) : null);
      }
      if (answer.status === 408 || answer.status === 429 || ONLY_NOW.includes(answer.code)) return pause(record.id, answer.retryAfter);
      const explained = !answer.ok && answer.status < 500 && answer.code !== null;
      if (!explained) return strike(record, answer.retryAfter);
      if (tried) {
        const there = await ask(record, 'GET', `/api/doc/PosSale/${record.id}`);
        if (there.ok && has(record, there.data) && rules.same(record, there.data.data)) return settle(record.id, there.data);
        if (there.status !== 404 || !BY_THE_RULES.test(answer.code)) return doubt(record.id, answer);
      }
      // Not every refusal comes from something that has looked for the sale. When nobody can say now, it stays and is asked again.
      if (record.receipt.kind === 'Sale' && await isThere(record)) return;
      return refuse(record.id, answer);
    }
  }

  /** Whether the server has a sale that it has just refused, which is then settled. */
  async function isThere(record) {
    let there;
    try {
      there = await ask(record, 'GET', `/api/doc/PosSale/${record.id}`);
    } catch (e) {
      if (e instanceof Unreachable) return false;
      throw e;
    }
    if (!(there.ok && has(record, there.data) && rules.same(record, there.data.data))) return false;
    await settle(record.id, there.data);
    return true;
  }

  /**
   * Refused now, but an earlier request may have saved this return. Until that is known it stays, keeps others from giving
   * back the same goods, and is sent again.
   */
  async function doubt(id, answer) {
    await change(id, (r) => ({ ...r, state: 'attention', trying: true, error: { code: answer.code, params: answer.params, message: answer.message } }));
    pause(id, answer.retryAfter);
  }

  const note = (id, what) => store.write(async (tx) => {
    const record = await tx.get('outbox', id);
    if (record) await tx.put('outbox', id, { ...record, ...what });
    return record && { ...record, ...what };
  });

  /** Whether the server's document is this receipt, and counts. */
  function has(record, doc) {
    return doc?.name === record.id && doc.docstatus === 1 && doc.data?.printed_number === record.receipt.printedNumber && rules.total(record, doc.data);
  }

  async function change(id, how) {
    const changed = await store.write(async (tx) => {
      const record = await tx.get('outbox', id);
      if (!record) return null;
      const next = how(record);
      await tx.put('outbox', id, next);
      return next;
    });
    tell('changed');
    return changed;
  }

  /** The way out of the outbox: in the same transaction the receipt is among those the server has. */
  async function settle(id, doc) {
    await store.write(async (tx) => {
      const record = await tx.get('outbox', id);
      if (!record) return;
      // Without the request: what a buyer entered for an invoice stays no longer than it is needed.
      await tx.put('sent', id, { id, seq: record.seq, tenant: record.tenant, cashier: record.cashier, shift: record.shift, sentAt: now(),
        rows: (doc.data.lines ?? []).map((l) => l.row_id), receipt: { ...record.receipt, late: doc.data.late === true, error: null } });
      await tx.remove('outbox', id);
    });
    pauses.delete(id);
    decided++;
    tell('changed');
  }

  async function refuse(id, answer, onServer = null) {
    await change(id, (r) => ({ ...r, state: 'attention', trying: false, tried: false, onServer, error: { code: answer.code, params: answer.params, message: answer.message } }));
    pauses.delete(id);
    decided++;
  }

  /** The server refused the number and saved nothing, so the receipt can still have another one. */
  function renumber({ id }) {
    return store.write(async (tx) => {
      const record = await tx.get('outbox', id);
      if (!record) return null;
      const counter = await nextCounter(tx, record);
      const number = rules.number(record.register, record.businessDate, counter);
      const again = (body) => body && JSON.stringify({ ...JSON.parse(body), receipt_number: number });
      const next = { ...record, counter, body: again(record.body), lateBody: again(record.lateBody), receipt: { ...record.receipt, printedNumber: number } };
      await tx.put('outbox', id, next);
      return next;
    });
  }

  return {
    flush,
    change,

    /** Puts a receipt in line, inside the transaction that gave it its number. */
    async add(tx, record) {
      const seq = ((await tx.get('meta', 'seq')) ?? 0) + 1;
      await tx.put('meta', 'seq', seq);
      const waiting = { lateBody: null, state: 'waiting', error: null, unsigned: null, ...record, seq };
      await tx.put('outbox', record.id, waiting);
      return waiting;
    },

    /** Tries receipts again that the server refused, now that something may have changed. */
    revive: (which) => store.write(async (tx) => {
      for (const r of await tx.all('outbox')) if (r.state === 'attention' && which(r)) await tx.put('outbox', r.id, { ...r, state: 'waiting', trying: false, error: null });
    }),

    /** What a cashier says about receipts that were made in their name while nobody was signed in. */
    answer: (cashier, ids, theirs) => store.write(async (tx) => {
      for (const id of ids) {
        const r = await tx.get('outbox', id);
        if (r?.unsigned && r.cashier === cashier) await tx.put('outbox', id, { ...r, unsigned: theirs ? null : 'denied' });
      }
    }),

    /** Drops a return that the server refused: it saved nothing, and nobody was given money for it. Never a sale. */
    dropReturn: (id) => store.write(async (tx) => {
      const r = await tx.get('outbox', id);
      if (r && isRefusedReturn(r)) await tx.remove('outbox', id);
    }),

    /** Forgets receipts that the server has had for some days, and never any other. */
    clean: () => store.write(async (tx) => {
      for (const { id, sentAt } of await tx.all('sent')) if (now() - sentAt > KEEP_SENT) await tx.remove('sent', id);
    }),
  };
}

/** Refused for certain, unlike one that only gets no answer. */
export const isRefusedReturn = (r) => r.receipt.kind === 'Return' && r.state === 'attention' && r.trying !== true;

const counterKey = (r) => `${r.tenant}/${r.register}/${r.businessDate}`;

/** The highest counter given out so far. */
export async function lastCounter(tx, register) {
  return (await tx.get('counters', counterKey(register))) ?? 0;
}

/** Takes the next counter of a register and business date. It is gone when the transaction is stored, and never before. */
export async function nextCounter(tx, register) {
  const counter = await lastCounter(tx, register) + 1;
  await tx.put('counters', counterKey(register), counter);
  return counter;
}

/**
 * A number can be promised to a cart before it is sold, because the customer sees it in the text of a transfer. A promise is
 * kept with the counter it took. When the cart is given up the number is left out for good: a customer who pays after all
 * must not have named the receipt of somebody else. The server does not mind numbers that are missing.
 */
const promisesIn = async (tx) => (await tx.get('meta', 'promises')) ?? [];

/** Takes the number promised to a cart, else the next. */
export async function takeCounter(tx, shift, key) {
  const promises = await promisesIn(tx);
  const taken = key && promises.find((p) => p.key === key && p.of === counterKey(shift));
  if (!taken) return nextCounter(tx, shift);
  await tx.put('meta', 'promises', promises.filter((p) => p !== taken));
  return taken.counter;
}

/** Promises a number to a cart; the same one however often it asks. */
export async function promiseCounter(tx, shift, key) {
  const counter = await takeCounter(tx, shift, key);
  // Those of another day are of no use any more.
  const others = (await promisesIn(tx)).filter((p) => p.of === counterKey(shift) || !p.of.startsWith(`${shift.tenant}/${shift.register}/`));
  await tx.put('meta', 'promises', [...others, { key, of: counterKey(shift), counter }]);
  return counter;
}

export async function forgetPromise(tx, key) {
  await tx.put('meta', 'promises', (await promisesIn(tx)).filter((p) => p.key !== key));
}

/** Another device had the register meanwhile, and may have given out what was promised here. */
export async function forgetPromisesOf(tx, tenant, register) {
  await tx.put('meta', 'promises', (await promisesIn(tx)).filter((p) => !p.of.startsWith(`${tenant}/${register}/`)));
}

/** Counters up to {@code counter} were given out, by this device or an earlier one. */
export async function raiseCounter(tx, register, counter) {
  if (counter > await lastCounter(tx, register)) await tx.put('counters', counterKey(register), counter);
}

/** From about 2 seconds up to 5 minutes, spread so that the tills of a shop do not all come back at one moment. */
export function backoff(tries, chance) {
  return Math.min(300_000, 2_000 * 2 ** Math.min(tries - 1, 10)) * (0.5 + chance() / 2);
}
