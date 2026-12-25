// Receipts on their way to the server. A receipt that was handed out is in here until the server has it, and the server
// has it once: it is named by an identifier made on the device, and every repeat is the same request to the letter.
//
// A tab can die between any two steps. Whatever it was doing, the receipt is then still in here, and is sent again.
import { StorageFailed, Unreachable, SignInNeeded } from './errors.js';

/** How long a receipt that the server has can be found on the device. */
const KEEP_SENT = 7 * 24 * 3600 * 1000;
/** A lost device guesses the next number when one is taken. More than so many tries mean that something else is wrong. */
const MOST_NUMBERS = 200;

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
 *     same: (record: Waiting, data: Object) => boolean}} rules   same: whether a document of the server says what the receipt says
 * @param {(what: 'changed'|'closed') => void} tell   closed: the server said that a shift is
 */
export function createOutbox({ store, now, elapsed, chance, locks }, ask, rules, tell) {
  /** When to try a receipt again. Only in memory: after a restart everything is tried at once. */
  const pauses = new Map();
  /** For browsers without Web Locks: at least this tab sends one thing at a time. */
  let alone = Promise.resolve();

  function pause(id, atLeast) {
    const tries = (pauses.get(id)?.tries ?? 0) + 1;
    pauses.set(id, { tries, until: elapsed() + Math.max(atLeast ?? 0, backoff(tries, chance)) });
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
   * @param {{now?: boolean, only?: string, vouched?: boolean}} [how]   now: also what is pausing, and after another tab instead of not at all;
   *     vouched: a manager sends, also what the cashier has not confirmed
   * @returns {Promise<{sends: boolean, reached: boolean}>} sends: false when another tab is sending
   */
  async function flush(cashier, how = {}) {
    const result = await exclusively(cashier, how.now, async () => {
      const records = await store.read((tx) => tx.all('outbox'));
      const wanted = records.filter((r) => r.cashier === cashier && (!how.only || r.id === how.only) && r.state === 'waiting' && (how.vouched || !r.unsigned))
        .sort((a, b) => a.seq - b.seq);
      for (const { id } of wanted) {
        if (!how.now && (pauses.get(id)?.until ?? 0) > elapsed()) continue;
        try {
          await send(id);
        } catch (e) {
          if (e instanceof Unreachable || e instanceof SignInNeeded) return { sends: true, reached: false };
          if (e instanceof StorageFailed) return { sends: true, reached: true };   // what was sent will be sent again
          throw e;
        }
      }
      return { sends: true, reached: true };
    });
    return result ?? { sends: false, reached: true };
  }

  async function send(id) {
    let record = await store.read((tx) => tx.get('outbox', id));
    for (let numbers = 0; record?.state === 'waiting';) {
      const answer = await ask(record, 'POST', '/api/doc/PosSale?submit=true', { body: record.lateBody ?? record.body, headers: { 'Idempotency-Key': record.id } });
      if (answer.ok && has(record, answer.data)) return settle(record.id, answer.data);
      if (answer.codes.includes('pos.shift.closed') && record.lateBody === null && record.receipt.kind === 'Sale') {
        // Stored before it is sent: from the first late request on, every repeat has to be a late one.
        record = await change(record.id, (r) => ({ ...r, lateBody: r.lateBody ?? JSON.stringify({ ...JSON.parse(r.body), late: true }) }));
        tell('closed');
        continue;
      }
      if (answer.codes.includes('pos.sale.receipt-number-taken') && record.guessed && numbers++ < MOST_NUMBERS) {
        record = await renumber(record);
        continue;
      }
      if (answer.codes.some((c) => MAYBE_THERE.includes(c))) {
        const there = await ask(record, 'GET', `/api/doc/PosSale/${record.id}`);
        // That name may hold something else, sent by somebody else: the receipt then exists only here, and stays.
        if (there.ok && has(record, there.data) && rules.same(record, there.data.data)) return settle(record.id, there.data);
        if (there.status >= 500) return pause(record.id, there.retryAfter);
        return refuse(record.id, answer);
      }
      const passes = answer.ok || answer.status >= 500 || answer.status === 408 || answer.status === 429 || answer.code === null || ONLY_NOW.includes(answer.code);
      return passes ? pause(record.id, answer.retryAfter) : refuse(record.id, answer);
    }
  }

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
    tell('changed');
  }

  async function refuse(id, answer) {
    await change(id, (r) => ({ ...r, state: 'attention', error: { code: answer.code, params: answer.params, message: answer.message } }));
    pauses.delete(id);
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
      for (const r of await tx.all('outbox')) if (r.state === 'attention' && which(r)) await tx.put('outbox', r.id, { ...r, state: 'waiting', error: null });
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
      if (r?.receipt.kind === 'Return' && r.state === 'attention') await tx.remove('outbox', id);
    }),

    /** Forgets receipts that the server has had for some days, and never any other. */
    clean: () => store.write(async (tx) => {
      for (const { id, sentAt } of await tx.all('sent')) if (now() - sentAt > KEEP_SENT) await tx.remove('sent', id);
    }),
  };
}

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
 * A number can be promised to a cart before it is sold, because the customer writes it into a transfer. A promise is kept
 * with the counter it took. One that is given back has no key, and the next receipt takes its number, so that none is lost.
 * One below the first counter of the shift is void: another device may have used that number meanwhile.
 */
const promisesFor = async (tx, shift) => ((await tx.get('meta', 'promises')) ?? [])
  .filter((p) => p.of !== counterKey(shift) || p.counter >= (shift.firstCounter ?? 1));

/** Takes the number promised to a cart, else one that was given back, else the next. */
export async function takeCounter(tx, shift, key) {
  const promises = await promisesFor(tx, shift);
  const here = promises.filter((p) => p.of === counterKey(shift));
  const taken = (key && here.find((p) => p.key === key)) || here.filter((p) => p.key === null).sort((a, b) => a.counter - b.counter)[0];
  if (!taken) return nextCounter(tx, shift);
  await tx.put('meta', 'promises', promises.filter((p) => p !== taken));
  return taken.counter;
}

/** Promises a number to a cart; the same one however often it asks. */
export async function promiseCounter(tx, shift, key) {
  const counter = await takeCounter(tx, shift, key);
  // Those of another day are of no use any more.
  const others = (await promisesFor(tx, shift)).filter((p) => p.of === counterKey(shift) || !p.of.startsWith(`${shift.tenant}/${shift.register}/`));
  await tx.put('meta', 'promises', [...others, { key, of: counterKey(shift), counter }]);
  return counter;
}

export async function giveBackCounter(tx, key) {
  const promises = (await tx.get('meta', 'promises')) ?? [];
  if (promises.some((p) => p.key === key)) await tx.put('meta', 'promises', promises.map((p) => (p.key === key ? { ...p, key: null } : p)));
}

/** Counters up to {@code counter} were given out, by this device or an earlier one. */
export async function raiseCounter(tx, register, counter) {
  if (counter > await lastCounter(tx, register)) await tx.put('counters', counterKey(register), counter);
}

/** From about 2 seconds up to 5 minutes, spread so that the tills of a shop do not all come back at one moment. */
export function backoff(tries, chance) {
  return Math.min(300_000, 2_000 * 2 ** Math.min(tries - 1, 10)) * (0.5 + chance() / 2);
}
