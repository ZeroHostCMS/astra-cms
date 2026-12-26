// The till without its screen: signing in, the shift, the price book, receipts and the outbox. The screen (app.js) uses
// only what is described here, shows `till.state`, and never talks to the server, IndexedDB or the service worker itself.
//
// Money is a whole number of the smallest unit of the book's currency everywhere in this file (a dong, a cent).

/**
 * @typedef {Object} CartLine
 * @property {string} row       identifies the line in its receipt; made by the screen, kept while the line is edited
 * @property {string} item      item code
 * @property {number} qty       whole pieces, 1 to 10,000
 * @property {string[]} options chosen options written `<group>:<option>`, for example `SIZE:L`
 *
 * @typedef {Object} Priced     what pricing.js returns
 * @property {number} total
 * @property {number} discount
 * @property {number} tax
 * @property {{row: string, unitPrice: number, discount: number, net: number, promotion: ?string, taxRate: ?string, tax: number}[]} lines
 *
 * @typedef {Object} Payment
 * @property {'Cash'|'VietQR'} method
 * @property {number} amount      its share of the total
 * @property {number} [tendered]  cash handed over; the change is tendered less amount
 * @property {boolean} [confirmed] for VietQR: a person says they have seen the transfer
 *
 * @typedef {Object} Buyer        only for a customer who wants an invoice in their name; every value is optional
 * @property {string} [name]
 * @property {string} [taxCode]
 * @property {string} [address]
 * @property {string} [email]
 *
 * @typedef {Object} Receipt      a sale or a return as the screen shows and prints it
 * @property {string} id          UUIDv7
 * @property {string} printedNumber
 * @property {'Sale'|'Return'} kind
 * @property {string} time        ISO 8601 with offset
 * @property {string} cashier
 * @property {'waiting'|'sent'|'attention'|'blocked'} sync   blocked: waits until its cashier signs in
 *   again and, when it was made while nobody was signed in, confirms it
 * @property {?TillError} error   why it needs attention. With `till.not-taken` it is still sent again by itself
 * @property {boolean} refused    a return that the server has refused for good: nothing was saved, no money may be given, and it is
 *   not sent again by itself. False for a return in `attention` that the server may have saved, and always for a sale
 * @property {?Receipt} onServer  what the server has under the same id when that is something else than this receipt; null otherwise.
 *   previewReturn() and giveBack() with this id and the rows of `onServer.lines` give back what the server has
 * @property {boolean} late       reached the server after its shift was closed
 * @property {?{id: string, printedNumber: ?string}} original   of a return: what it gives back. In receipts() the number is null when this
 *   device does not know it
 * @property {(CartLine & {title: string, optionTitles: string[], unitPrice: number, discount: number, net: number, promotionTitle: ?string, taxRate: ?string, tax: number})[]} lines
 * @property {number} total
 * @property {number} discount
 * @property {number} tax
 * @property {(Payment & {change: number})[]} payments
 * @property {?{status: string, number: ?string, lookup: ?string}} invoice   only from receipt(), once the server has told about it.
 *   status: as in PosInvoice. Only 'Issued' is a real invoice; others can have a number too, see realInvoice() in cart.js
 *
 * @typedef {Object} Unsigned     receipts in the name of the user, made while nobody was signed in. They are not sent, and count among
 *   `waiting`. Null when there are none and while nobody is signed in. unconfirmed: the user has not said yet whether they are
 *   theirs; denied: the user said no, and a manager sends them with sendFor(). Of all shops that the user works in, so ask for
 *   the receipts by their ids
 * @property {string[]} ids
 * @property {number} count
 * @property {number} total
 *
 * @typedef {Object} TillState    a frozen snapshot; a new one is made for every change
 * @property {'starting'|'signed-out'|'confirm-user'|'no-register'|'no-shift'|'selling'|'counting'} phase   `confirm-user` after
 *   every sign-in, until confirmUser() or signOut(): nothing is sold, shown or sent before. `no-register` also while a user of
 *   several tenants has not chosen one: user.tenant is then null
 * @property {boolean} online     the server answered lately; not navigator.onLine
 * @property {?number} clockAhead    seconds that the clock of the device is wrong, below zero when it is behind; null up to 10 minutes. The till
 *   reckons with the right time, but only as long as nobody sets the clock without a connection: somebody should correct it now
 * @property {?('waiting'|'ready')} outdated   the newest menu needs newer files of the till than this page has, so the last menu that it
 *   understands is still used. ready: the files are on the device. The screen reloads the page then, when no cart is open, and asks for
 *   it otherwise
 * @property {?{id: string, name: string, tenant: string, tenants: string[], roles: string[], manager: boolean}} user   whoever is signed
 *   in. While signInNeeded: the last one who was, when the open shift is theirs. Nobody else ever takes their place, and after
 *   signing out it is null
 * @property {boolean} signInNeeded   the session of the user has ended: selling goes on, sending waits for them
 * @property {?{name: string, title: string, takesCash: boolean, takesVietqr: boolean}} register   the one this device is bound to
 * @property {?{name: string, title: string, address: string}} store
 * @property {?{legalName: string, taxCode: string, address: string}} company
 * @property {?{bin: string, account: string, holder: string}} bank    where VietQR payments go; null: no VietQR
 * @property {?{name: string, cashier: string, mine: boolean, businessDate: string, openedAt: string, openingCash: number, counts: number}} shift
 *   the open one at this register. Of another cashier it is there to say whose it is: the phase is then `no-shift`, and for a
 *   manager, who can take back, count and close in it but not sell, `selling` or `counting`
 * @property {?{version: string, fetchedAt: string, old: boolean, currency: string, groups: {code: string, title: string}[],
 *   items: Object[], modifiers: Object[], promotions: Object[]}} book   as in the price book; old: fetched more than 24 hours ago
 * @property {{waiting: number, attention: number, overdue: number, others: {cashier: string, name: string, count: number}[], unconfirmed: ?Unsigned, denied: ?Unsigned}} outbox
 *   waiting and attention: of the user; overdue: how many of `waiting` could have been sent for half an hour, because the server
 *   answers and the user is signed in, and were not, whatever the reason: tell the administrator; others: how many receipts of other cashiers of this shop wait here, `cashier` being what sendFor() takes
 * @property {boolean} storageSafe   the browser promised not to clear our data
 * @property {boolean} sends         this tab is the one that sends
 * @property {?TillError} problem     went wrong without anybody waiting for it, such as a sign-in that came back with an error
 *
 * @typedef {Object} TillError    what every method throws; `message` is ready to show in the current language
 * @property {string} code        a code of the server, or one of `till.offline`, `till.sign-in`, `till.outbox-not-empty`,
 *                                `till.storage-failed`, `till.wrong-phase`, `till.return-pending`, `till.sign-in-failed`,
 *                                `till.no-tenant`, `till.receipt-unknown`, `till.not-taken`, `till.outdated`, `till.register-has-receipts`,
 *                                `till.unexpected`
 * @property {Object} params
 * @property {string} message
 *
 * @typedef {Object} Till         an EventTarget; `change` is dispatched after `state` was replaced
 * @property {TillState} state
 * @property {(language: 'vi'|'en') => void} setLanguage
 * @property {(tenant?: string) => Promise<void>} signIn          leaves the page for the identity provider. That ends the session of
 *   whoever is signed in in this browser, also in its other tabs: they have to sign in again when their token expires, which
 *   is within minutes. No sale is lost by it
 * @property {() => Promise<void>} confirmUser                    whoever signed in says that `state.user.name` is them. On a shared device it
 *   can be somebody else, and receipts and cash would be in their name
 * @property {() => Promise<void>} signOut                        never touches unsent sales
 * @property {(tenant: string) => Promise<void>} chooseTenant
 * @property {() => Promise<{name: string, title: string, store: string, bound: boolean, boundHere: boolean}[]>} registers
 * @property {(register: string) => Promise<void>} bindRegister   a manager; the others get the server's refusal. Refused while receipts of
 *   the register that this device has now are not sent. Of another device nobody can know that: warn before taking a register that is
 *   `bound` and not `boundHere`, because its unsent receipts would get the same numbers as new ones here
 * @property {(shift: {openingCash: number}) => Promise<void>} openShift
 * @property {(lines: CartLine[], at?: Date) => Priced} price     at once and without a connection; throws a TillError with the code of the rule that is broken
 * @property {(sale: {lines: CartLine[], payments: Payment[], buyer?: Buyer, at?: Date, key?: string}) => Promise<Receipt>} sell
 *   resolves when the sale is stored on the device, not when it is sent. at: when price() gave the amount that the customer was
 *   told, so that no promotion ends in between. key: a random identifier that the screen makes for each new cart; selling
 *   the same one again gives the first receipt and no second sale
 * @property {(key: string) => Promise<string>} reserveNumber     the printed number that the receipt of this cart will have, for the text of a transfer.
 *   The same key gives the same one for the whole business date, and sell() with that key uses it. Another one comes only when the
 *   register was bound to another device meanwhile, or when this device lost its data in this shift and the server refuses the number
 * @property {(key: string) => Promise<void>} releaseNumber       a cart is given up without a sale. Its number is left out and never given
 *   to another receipt: a customer may still pay with it. So reserve a number only when it is about to be shown
 * @property {(key: string) => Promise<?Receipt>} sold            the receipt that a cart became, for a screen that comes back with it after a crash
 * @property {(query?: {text?: string, sync?: string, ids?: string[], limit?: number}) => Promise<Receipt[]>} receipts   newest first: of this device, and of the server when it can be reached; text is searched in the printed number.
 *   As on the server a cashier gets only their own, a manager all, and without a user there are none;
 *   sync: only receipts in that state; ids: only these, of this device
 * @property {(id: string) => Promise<Receipt>} receipt
 * @property {(back: {original: string, lines: {row: string, qty: number, restock?: boolean}[]}) => Promise<Receipt>} previewReturn   what the server would give back; saves nothing that counts
 * @property {(back: {original: string, lines: {row: string, qty: number, restock?: boolean}[], payments: Payment[], key?: string}) => Promise<Receipt>} giveBack   a manager, online. With
 *   `till.return-pending` nobody knows yet whether the server has it: hand out no money until its receipt is `sent`. Calling again
 *   with the same key, or without one with the same lines, goes on with that return and makes no second one. While a return of a
 *   receipt is undecided, also one of another manager on this device, no other return of that receipt can be made
 * @property {() => Promise<void>} startCounting                  stops selling; needs a connection and no unsent receipt of this shift but
 *   returns that were refused, which changed nothing;
 *   a manager may go on when all that is left needs attention
 * @property {() => Promise<void>} stopCounting                            selling goes on; a count that was saved becomes void with the next receipt
 * @property {(cash: number) => Promise<{countsLeft: ?number}>} count   null: a manager, who has no limit
 * @property {() => Promise<{expected: number, counted: number, difference: number, sales: number, salesTotal: number, returns: number, returnsTotal: number,
 *   cash: number, vietqr: number, late: number, drafts: number}>} closeShift   sales and returns: how many; the others are money but for late and drafts
 * @property {() => Promise<void>} sync                           tries at once instead of at the next turn, also sales that were refused
 * @property {(id: string) => Promise<void>} retry                a receipt that needs attention. A return that is refused again is gone, and
 *   the reason is thrown, as by giveBack()
 * @property {(ids: string[]) => Promise<void>} confirmReceipts   of `unconfirmed` or `denied`: they are the user's, and are sent. With the ids that
 *   were shown, because another tab may have added one meanwhile
 * @property {(ids: string[]) => Promise<void>} denyReceipts      they are not the user's. They stay on the device
 * @property {(cashier: string) => Promise<{sent: number, left: number}>} sendFor   a manager sends the unsent sales of a cashier who does not come back
 */

import { createApi } from './api.js';
import { browser } from './browser.js';
import { Refused, SignInNeeded, StorageFailed, TillError, Unreachable } from './errors.js';
import { backoff, createOutbox, forgetPromise, forgetPromisesOf, isRefusedReturn, lastCounter, promiseCounter, raiseCounter, takeCounter } from './outbox.js';
import { RULES, price as priceCart } from './pricing.js';
import { checkPayments, receiptFrom, returnOf, saleOf, sameContent, withPayments } from './receipts.js';
import { createSession } from './session.js';
import { counterIn, fromServer, frozen, numberStart, receiptNumber, shopTime, toServer, uuidV7 } from './values.js';

const MANAGERS = ['store-manager', 'admin'];
const TICK = 5_000;
/** The server is asked for a sign of life when nothing else was for so long. */
const QUIET = 60_000;
const REFRESH = 15 * 60_000;
const OLD_BOOK = 24 * 3600_000;
const CLEAN = 24 * 3600_000;
/** What a cashier may count; the server decides, this only says what is left. */
const COUNTS = 2;
/** The keys of so many carts are remembered, far more than a double tap or a restart can be behind. */
const KEYS = 100;
/** So many seconds the clock of a device may be wrong before somebody is told; the server marks its sales from there on. */
const CLOCK_WRONG = 600;
/** Receipts that could be sent for so long and were not are told of. */
const OVERDUE = 30 * 60_000;
/** The clock and the time that passed may drift apart by so much before the clock counts as set by somebody. */
const CLOCK_SET = 5_000;
/** Whoever sets a clock by hand is off by up to so many seconds. */
const SET_BY_HAND = 60;

const isBlank = (value) => value === undefined || value === null || value === '';

/**
 * @param {Object} [env]   what the till needs of its device, see browser.js; tests bring their own
 * @returns {Promise<EventTarget & Till>}
 */
export async function createTill(env = browser()) {
  const { store, now, elapsed, random, sha256 } = env;
  const till = new EventTarget();
  let language = 'vi';
  let started = false;
  let online = false;
  let problem = null;
  let sends = false;
  let storageSafe = false;
  let state = frozen({ phase: 'starting', online: false, clockAhead: null, outdated: null, user: null, signInNeeded: false, register: null, store: null, company: null, bank: null,
    shift: null, book: null, outbox: { waiting: 0, attention: 0, overdue: 0, others: [] }, storageSafe: false, sends: false, problem: null });

  // What is in memory of the stored data. The store is right when they differ: other tabs write to it too.
  let device = null;
  let fingerprint = null;       // what the server tells of a device instead of its name
  let offset;                   // seconds that the device was ahead when that was last measured
  let confirmed;                // the same as the server last said it, whatever was concluded from jumps of the clock since
  let measuredAt;               // now() less elapsed() at that moment; it changes only when the clock is set or the device sleeps
  let tenant = null;
  let book = null;
  let shop = null;
  let shift = null;
  let last = null;              // the id of the last user who signed in, until they sign out
  let gone = false;             // signed out, and the device could not store that
  let people = {};
  let unsentRecords = [];

  let signedInFor = null;       // the tenant asked for when signing in
  let heardAt = -Infinity;      // elapsed() of the last answer
  let refreshedAt = -Infinity;
  let cleanedAt = -Infinity;
  let connected = false;        // the server answered when it was last asked for a sign of life, whatever became of a receipt since
  const sendable = new Map();   // elapsed() since when a receipt of the user could have been sent
  let lostAt = -Infinity;       // elapsed() when the connection was last lost
  let failures = 0;             // requests in a row without an answer
  let quietUntil = 0;           // no request by itself before that
  let wroteAt = -Infinity;      // elapsed() when the server last answered a request that writes, other than a receipt
  let outdated = null;          // see TillState
  let tooNew = null;            // the version of the book that this page does not understand
  const offsets = new Map();    // the offset that was used for a moment, so that price() and sell() agree about it
  let previewed = null;         // the draft on the server that shows what a return gives back

  const fail = (code, params) => new TillError(code, params, language);

  // --- The server ---

  const api = createApi(env, () => language, (contact) => {
    const before = online;
    online = contact.online;
    if (online) {
      heardAt = elapsed();
      failures = 0;
      quietUntil = 0;
      if (contact.offset !== undefined) {
        measuredAt = now() - elapsed();
        // The header counts whole seconds, so a second more or less says nothing new.
        if ([offset, confirmed].some((known) => known === undefined || Math.abs(contact.offset - known) > 1)) {
          offset = confirmed = contact.offset;
          store.write(async (tx) => { for (const key of ['offset', 'confirmed-offset']) await tx.put('meta', key, contact.offset); }).catch(() => { });   // measured again with the next answer
          show();
        }
      }
      if (!before && elapsed() - lostAt > QUIET) refreshedAt = -Infinity;   // the menu may have changed meanwhile
    } else {
      if (before) lostAt = elapsed();
      quietUntil = elapsed() + Math.min(QUIET, backoff(++failures, env.chance));
    }
    if (before !== online) show();
  });

  /** After a jump of the clock: what is known of it is stored at once, or a reload without a connection would not know it. */
  function noteClock() {
    if (!clockJumped()) return;
    const ahead = aheadNow();
    measuredAt = now() - elapsed();
    heardAt = -Infinity;   // measured again as soon as the server answers
    if (ahead === offset) return;
    offset = ahead;
    store.write((tx) => tx.put('meta', 'offset', ahead)).catch(() => { });
    show();
  }

  const clockJumped = () => measuredAt !== undefined && Math.abs(now() - elapsed() - measuredAt) > CLOCK_SET;

  /**
   * Seconds that the device is ahead now. When its clock jumps back, somebody has set it. A jump forward can as well be a device
   * that slept, and counts as set only when it leads back to what the server has confirmed: the clock is right again.
   */
  function aheadNow() {
    if (offset === undefined || !clockJumped()) return offset;
    const jump = Math.round((now() - elapsed() - measuredAt) / 1000);
    const back = offset !== confirmed && Math.abs(offset + jump - confirmed) <= SET_BY_HAND;
    return jump < 0 || back ? offset + jump : offset;
  }

  /** The right time at the moment that the clock of the device calls {@code moment}, and the offset that says so. */
  function rightTime(moment) {
    if (moment !== undefined && !offsets.has(moment)) {
      if (offsets.size >= KEYS) offsets.delete(offsets.keys().next().value);
      offsets.set(moment, aheadNow());
    }
    const ahead = moment === undefined ? aheadNow() : offsets.get(moment);
    return { at: (moment ?? now()) - (ahead ?? 0) * 1000, offset: ahead };
  }

  /** How to sign in here. It is remembered, because a session is renewed with it. */
  async function config() {
    const settings = (await store.read((tx) => tx.get('meta', 'config'))) ?? await contact();
    if (!settings) throw fail('till.sign-in-failed');
    return settings;
  }

  /** Asks for a sign of life. The answer says how to sign in; one that does not is never kept, and is null. */
  async function contact() {
    connected = false;
    const answer = await api.request('GET', '/api/iam/config');
    connected = true;
    if (!answer.ok) throw new Refused(answer);
    const { issuer, posClientId } = answer.data;
    if (typeof issuer !== 'string' || !/^https?:\/\//.test(issuer) || typeof posClientId !== 'string' || !posClientId) return null;
    const settings = { issuer, posClientId };
    await store.write((tx) => tx.put('meta', 'config', settings));
    return settings;
  }

  const session = createSession(env, config, () => language);

  /** Asks the server in the name of whoever is signed in. */
  async function ask(method, path, options) {
    const answer = await askOnce(method, path, options);
    if (method !== 'GET' && !path.startsWith('/api/doc/PosSale')) wroteAt = elapsed();
    return answer;
  }

  async function askOnce(method, path, options = {}) {
    const token = await session.token();
    if (!token) { show(); throw new SignInNeeded(); }
    let answer = await api.request(method, path, { tenant, ...options, token });
    if (answer.status !== 401) return answer;
    const other = await session.token(token);
    if (other) answer = await api.request(method, path, { tenant, ...options, token: other });
    if (other && answer.status !== 401) return answer;
    session.drop();
    show();
    throw new SignInNeeded();
  }

  async function data(method, path, body, headers) {
    const answer = await ask(method, path, { body: body === undefined ? undefined : JSON.stringify(body), headers });
    if (!answer.ok) throw new Refused(answer);
    return answer.data;
  }

  const pathOf = (doctype, name) => `/api/doc/${doctype}/${encodeURIComponent(name)}`;
  const get = (doctype, name) => data('GET', pathOf(doctype, name));
  const list = (doctype, filters) => data('GET', `/api/doc/${doctype}?${new URLSearchParams(filters)}`);

  /** Every page of a list. */
  async function everything(doctype, filters) {
    const found = [];
    for (let after = null; ;) {
      const answer = await ask('GET', `/api/doc/${doctype}?${new URLSearchParams({ ...filters, limit: 200, ...(after ? { after } : {}) })}`);
      if (!answer.ok) throw new Refused(answer);
      found.push(...answer.data);
      if (!answer.next) return found;
      after = answer.next;
    }
  }

  const outbox = createOutbox(env, (record, method, path, options) => {
    const user = session.user();
    // Nobody sends for somebody else by accident; the server would refuse all but a manager of that shop.
    if (!user || (user.id !== record.cashier && !(manages(user) && user.tenant === record.tenant))) throw new SignInNeeded();
    return ask(method, path, { ...options, tenant: record.tenant });
  }, {
    number: receiptNumber,
    total: (record, sent) => fromServer(sent.total, record.currency) === record.receipt.total,
    same: (record, sent) => sameContent(JSON.parse(record.body), sent),
    shown: (record, doc) => {
      try {
        return { ...receiptFrom(doc, { currency: record.currency, timeZone: record.timeZone, book: book?.tenant === record.tenant ? book.content : null, people }), sync: 'sent', error: null, refused: false, onServer: null };
      } catch {
        return null;   // whatever it is, it is no receipt
      }
    },
    wroteAt: () => wroteAt,
  }, (what) => {
    if (what === 'closed') refreshedAt = -Infinity;
    changed();
  });

  // --- State ---

  const manages = (user) => user.roles.some((r) => MANAGERS.includes(r));
  const publicUser = ({ id, name, tenant: at, tenants, roles }) => ({ id, name, tenant: at, tenants, roles, manager: roles.some((r) => MANAGERS.includes(r)) });
  const isLive = () => session.live() && session.user() !== null;
  /** Signed in, but they have not said yet that it is them. */
  const isAsked = () => isLive() && !session.user().confirmed;

  /**
   * The signed-in user in the tenant they work in. When their session has ended they go on in their own open shift, and nobody
   * else does: not a cashier whose shift is open while a manager was signed in last, and nobody who signed out.
   */
  function who() {
    if (isLive()) return publicUser(session.user());
    const latest = session.subject() ?? (gone ? null : last);
    return shift && latest !== null && shift.cashier.id === latest ? publicUser(shift.cashier) : null;
  }

  const canPrice = (content) => content?.rules === RULES;

  async function load() {
    const known = book;
    const found = await store.read(async (tx) => {
      const at = isLive() ? session.user().tenant : (await tx.get('meta', 'tenant')) ?? null;
      const latest = at && await tx.get('meta', `${at}/book`);
      return {
        at,
        offset: await tx.get('meta', 'offset'),
        confirmed: await tx.get('meta', 'confirmed-offset'),
        last: (await tx.get('meta', 'last-user')) ?? null,
        people: (await tx.get('meta', 'people')) ?? {},
        shop: (at && await tx.get('meta', `${at}/shop`)) || null,
        shift: (at && await tx.get('meta', `${at}/shift`)) || null,
        // A book is large and never changes, so it is read again only when there is another one.
        latest: !latest ? null : { ...latest, tenant: at, content: known?.tenant === at && known.version === latest.version ? known.content : (await tx.get('books', at)).content },
        outbox: await tx.all('outbox'),
      };
    });
    ({ at: tenant, last, people, shop, shift, outbox: unsentRecords } = found);
    // A page with newer files may have stored a book that this one cannot calculate: it goes on with its own.
    const understood = !found.latest || canPrice(found.latest.content);
    if (!understood) needFiles(found.latest.version);
    book = !understood && known?.tenant === tenant && canPrice(known.content) ? known : found.latest;
    if (offset === undefined && found.offset !== undefined) {
      ({ offset, confirmed } = found);
      measuredAt = now() - elapsed();
    }
    show();
  }

  function needFiles(version) {
    tooNew = version;
    if (outdated) return;
    outdated = 'waiting';
    env.lookForFiles();
    show();
  }

  function phaseFor(user) {
    if (!started) return 'starting';
    if (!user?.tenants.length) return 'signed-out';
    if (isAsked()) return 'confirm-user';
    if (!shop?.register) return 'no-register';
    if (shift && (shift.cashier.id === user.id || user.manager)) return shift.counting ? 'counting' : 'selling';
    return 'no-shift';
  }

  const isOverdue = (id) => sendable.has(id) && elapsed() - sendable.get(id) >= OVERDUE;

  /** Looks how long receipts wait although nothing seems to be in their way. */
  function watch() {
    const before = state.outbox.overdue;
    const ids = connected && isLive() && !isAsked() ? unsentRecords.filter((r) => r.cashier === session.user().id && r.state === 'waiting' && !r.unsigned).map((r) => r.id) : [];
    for (const id of sendable.keys()) if (!ids.includes(id)) sendable.delete(id);
    for (const id of ids) if (!sendable.has(id)) sendable.set(id, elapsed());
    if (ids.filter(isOverdue).length !== before) show();
  }

  function outboxFor(user) {
    const others = new Map();
    const own = { waiting: 0, attention: 0, overdue: 0, unconfirmed: null, denied: null };
    for (const r of unsentRecords) {
      if (r.cashier === user?.id) {
        own[r.state]++;
        if (r.state === 'waiting' && isOverdue(r.id)) own.overdue++;
        if (r.unsigned && isLive()) {
          const list = own[r.unsigned === 'denied' ? 'denied' : 'unconfirmed'] ??= { ids: [], count: 0, total: 0 };
          list.ids.push(r.id);
          list.count++;
          list.total += r.receipt.total;
        }
      } else if (r.tenant === tenant) others.set(r.cashier, { cashier: r.cashier, name: r.cashierName, count: (others.get(r.cashier)?.count ?? 0) + 1 });
    }
    return { ...own, others: [...others.values()] };
  }

  function show() {
    const user = who();
    const register = shop?.register;
    const parts = frozen(structuredClone({
      phase: phaseFor(user),
      online,
      clockAhead: Math.abs(aheadNow() ?? 0) > CLOCK_WRONG ? aheadNow() : null,
      outdated,
      user,
      signInNeeded: user !== null && !isLive(),
      register: register ? { name: register.name, title: register.title, takesCash: register.takesCash, takesVietqr: register.takesVietqr } : null,
      store: shop?.store ?? null,
      company: shop?.company ?? null,
      bank: shop?.bank ?? null,
      shift: shift && { name: shift.name, cashier: shift.cashier.name, mine: shift.cashier.id === user?.id, businessDate: shift.businessDate,
        openedAt: shift.openedAt, openingCash: shift.openingCash, counts: shift.counts },
      outbox: outboxFor(user),
      storageSafe,
      sends: isLive() && sends,
    }));
    state = Object.freeze({ ...parts, book: shownBook(), problem });
    till.dispatchEvent(new Event('change'));
  }

  let shown = null;

  /** The same object as long as nothing in it changes, so that the screen can tell. */
  function shownBook() {
    if (!book) return null;
    const old = rightTime().at - book.fetchedAt > OLD_BOOK;
    const id = JSON.stringify([book.tenant, book.version, book.fetchedAt, old]);
    if (shown?.id !== id) {
      const { currency, groups = [], items = [], modifiers = [], promotions = [] } = book.content;
      shown = { id, value: frozen(structuredClone({ version: book.version, fetchedAt: new Date(book.fetchedAt).toISOString(), old, currency, groups, items, modifiers, promotions })) };
    }
    return shown.value;
  }

  let loading = null;
  let again = false;

  /** Shows what is stored now; however often it is called meanwhile, the last look comes after the last call. */
  function reload() {
    again = true;
    loading ??= (async () => {
      try {
        while (again) {
          again = false;
          await load();
        }
      } finally {
        loading = null;   // at once: whoever calls after the last look needs another one
      }
    })();
    return loading;
  }

  /** After this tab has written. */
  function changed() {
    env.channel?.postMessage('changed');
    return reload().catch(report);
  }

  /** For what nobody waits for. */
  function report(e) {
    const error = explained(e);
    if (['till.offline', 'till.sign-in'].includes(error.code)) return;   // the state says so already
    problem = error;
    show();
  }

  function explained(e) {
    if (e instanceof TillError) return e;
    if (e instanceof Unreachable) return fail('till.offline');
    if (e instanceof SignInNeeded) return fail('till.sign-in');
    if (e instanceof StorageFailed) return fail('till.storage-failed');
    if (e instanceof Refused && e.answer.code) return new TillError(e.answer.code, e.answer.params, language, e.answer.message);
    return fail('till.unexpected');
  }

  /** What the screen calls: whatever goes wrong inside comes out as a TillError. */
  function offer(name, work) {
    till[name] = async (...args) => {
      try {
        const result = await work(...args);
        if (problem) { problem = null; show(); }
        return result;
      } catch (e) {
        throw explained(e);
      }
    };
  }

  /** One change of shift, register or menu at a time, so that an old answer never overwrites a newer one. */
  let line = Promise.resolve();
  function inTurn(work) {
    const result = line.then(work);
    line = result.catch(() => { });
    return result;
  }

  // --- What the server knows ---

  function requireUser() {
    if (isAsked()) throw fail('till.wrong-phase');
    if (!isLive() || !session.user().tenant) throw new SignInNeeded();
    return who();
  }

  const member = (user, at) => ({ ...user, tenant: at ?? null, roles: user.memberships.find((m) => m.tenant === at)?.roles ?? [] });

  /** Who the tokens belong to. The server knows cashiers only by their identifier, so their names are kept here. */
  async function identify() {
    const me = await data('GET', '/api/iam/me');
    const before = signedInFor ?? await store.read((tx) => tx.get('meta', 'tenant'));
    // Whoever works for several says which one: a sale in the wrong shop is hard to undo.
    const at = me.tenants.find((t) => t.tenant === before || me.tenants.length === 1)?.tenant;
    const user = { id: me.id, name: me.name || me.username || me.id, tenants: me.tenants.map((t) => t.tenant),
      memberships: me.tenants.map((t) => ({ tenant: t.tenant, roles: [...t.roles], timeZone: t.timeZone })) };
    await store.write(async (tx) => {
      if (at) await tx.put('meta', 'tenant', at);
      await tx.remove('meta', 'last-user');   // whoever that was, somebody else may be here now
      await tx.put('meta', 'people', { ...((await tx.get('meta', 'people')) ?? {}), [user.id]: user.name });
    });
    gone = false;
    session.setUser(member(user, at));
    // Refused for what this user was not allowed to do then: their roles may have been corrected since.
    await outbox.revive((r) => r.cashier === user.id && !isRefusedReturn(r) && /^(permission|tenant)\./.test(r.error?.code ?? ''));
    refreshedAt = -Infinity;
    if (!me.tenants.length) problem = fail('till.no-tenant');
    await changed();
  }

  const registerOf = ({ name, data: d }) => ({ name, title: d.title, store: d.store, takesCash: d.takes_cash === true, takesVietqr: d.takes_vietqr === true,
    active: d.active !== false, device: d.device || null });

  /** Fetches the menu, the register with all that is printed on a receipt, and the open shift. */
  async function refresh() {
    const user = requireUser();
    const at = tenant;
    await nameDevice();
    const bound = (await everything('PosRegister', {})).map(registerOf).filter((r) => isHere(r.device));
    const register = bound.find((r) => r.name === shop?.register?.name) ?? bound[0] ?? null;
    const next = { register, store: null, company: null, bank: null, timeZone: session.user().memberships.find((m) => m.tenant === at).timeZone };
    if (register) {
      const place = await get('Store', register.store);
      const company = await get('Company', 'company');
      const banks = await list('PosBankAccount', { active: true, limit: 200 });
      const bank = banks.find((b) => b.data.store === register.store) ?? banks.find((b) => !b.data.store);
      next.store = { name: place.name, title: place.data.title, address: place.data.address };
      next.company = { legalName: company.data.legal_name, taxCode: company.data.tax_code, address: company.data.address };
      next.bank = bank ? { bin: bank.data.bank_bin, account: bank.data.account_number, holder: bank.data.holder } : null;
      await fetchBook(at);
    }
    await store.write((tx) => tx.put('meta', `${at}/shop`, next));
    await changed();
    if (register) await fetchShift(user, at, register);
    refreshedAt = elapsed();
  }

  /** The version to use is the one that this request names, never the newest of a list. */
  async function fetchBook(at) {
    const answer = await ask('POST', '/api/doc/PosPriceBook', { body: '{}' });
    let doc = answer.ok ? answer.data : null;
    const version = doc?.name ?? (answer.code === 'pos.price-book.unchanged' ? answer.params.version : null);
    if (!version) throw new Refused(answer);
    const known = await store.read((tx) => tx.get('meta', `${at}/book`));
    if (!doc && known?.version !== version) doc = await get('PosPriceBook', version);
    if (doc && !canPrice(doc.data.content)) {
      needFiles(version);
      // The last menu goes on, and is as old as it is.
      if (!known) throw fail('till.outdated');
      return;
    }
    if (version !== tooNew) outdated = tooNew = null;
    await store.write(async (tx) => {
      if (doc) await tx.put('books', at, { content: doc.data.content });
      await tx.put('meta', `${at}/book`, { version, fetchedAt: rightTime().at });
    });
  }

  const shiftKey = (at) => `${at}/shift`;

  /** Changes the open shift as it is stored now, unless it is another one by then. */
  const changeShift = ({ name, tenant: at }, how) => store.write(async (tx) => {
    const open = await tx.get('meta', shiftKey(at));
    if (open?.name === name) await tx.put('meta', shiftKey(at), { ...open, ...how });
  });

  const forgetShift = ({ name, tenant: at }) => store.write(async (tx) => {
    if ((await tx.get('meta', shiftKey(at)))?.name === name) await tx.remove('meta', shiftKey(at));
  });

  /** Learns that the shift was closed elsewhere, or takes over one that this device does not know. */
  async function fetchShift(user, at, register) {
    const known = await store.read((tx) => tx.get('meta', shiftKey(at)));
    if (known) {
      const answer = await ask('GET', pathOf('PosShift', known.name));
      if (answer.status === 404) return;   // another cashier's, which this one may not see
      if (!answer.ok) throw new Refused(answer);
      const open = answer.data.docstatus === 0;
      await (open ? changeShift(known, { counts: Number(answer.data.data.counts ?? 0) }) : forgetShift(known));
      await changed();
      if (open) return;
    }
    // Asked by register and docstatus, the server would read every shift that the register ever had.
    const [open] = await list('PosShift', { open_register: register.name, limit: 1 });
    if (open) await takeOver(open, user, at);
  }

  /** Goes on with a shift that is open on the server. */
  async function takeOver({ name, owner, data: d }, user, at) {
    const currency = book.content.currency;
    // This device's name lies beside its counters. A shift opened under another one began before they were lost.
    const remembers = isHere(d.device);
    const local = { name, tenant: at, register: d.register, store: d.store, timeZone: shop.timeZone, currency,
      cashier: owner === user.id ? user : { id: owner, name: people[owner] ?? owner, tenant: at, tenants: [at], roles: [] },
      businessDate: d.business_date, openedAt: d.opened_at, openingCash: fromServer(d.opening_cash, currency), counts: Number(d.counts ?? 0),
      takesCash: d.takes_cash === true, takesVietqr: d.takes_vietqr === true, counting: false, firstCounter: Number(d.first_counter ?? 1),
      guessed: !remembers && !user.manager };   // a manager sees all receipts of the shift, a cashier no returns
    let last = Number(d.first_counter ?? 1) - 1;
    if (!remembers) {
      const start = numberStart(d.register, d.business_date);
      for (const sale of await everything('PosSale', { shift: name, docstatus: 1 })) last = Math.max(last, counterIn(sale.data.printed_number, start));
    }
    await store.write(async (tx) => {
      if (await tx.get('meta', shiftKey(at))) return;   // another tab was faster, and may have sold already
      await raiseCounter(tx, local, last);
      await tx.put('meta', shiftKey(at), local);
    });
    await changed();
  }

  /** The name of this device lies beside its counters, so it is lost when they are. */
  async function nameDevice() {
    device ??= await store.write(async (tx) => {
      const known = await tx.get('meta', 'device');
      if (known) return known;
      const fresh = uuidV7(now(), random);
      await tx.put('meta', 'device', fresh);
      return fresh;
    });
    fingerprint ??= 'sha256:' + [...await sha256(device)].map((byte) => byte.toString(16).padStart(2, '0')).join('');
  }

  /**
   * Whether the device of a register or a shift is this one. Whoever knows the name of a device can open a shift at its register, so
   * the server tells only a fingerprint; what was saved before it did so still has the name. Call nameDevice() first.
   */
  const isHere = (stored) => Boolean(stored) && (stored === fingerprint || stored === device);

  // --- Work that nobody asked for ---

  async function flush(cashier, how) {
    const result = await outbox.flush(cashier, how);
    if (sends !== result.sends) { sends = result.sends; show(); }
    return result;
  }

  let working = false;
  let wanted = false;

  /** Does what is due. It is called every few seconds and whenever there may be something to do. */
  async function work() {
    wanted = true;
    if (working) return;
    working = true;
    try {
      while (wanted) {
        wanted = false;
        if (elapsed() - cleanedAt > CLEAN) {
          cleanedAt = elapsed();
          await outbox.clean();
        }
        noteClock();
        if (gone) await store.write((tx) => tx.remove('meta', 'last-user')).then(() => { gone = false; }, () => { });
        if (elapsed() < quietUntil) break;
        if (!online || elapsed() - heardAt > QUIET || clockJumped()) await contact();
        if (!session.live()) continue;
        if (!session.user()) await identify();
        if (isAsked()) continue;
        // Sales first: whatever is wrong with the menu must not hold them up.
        await flush(session.user().id);
        if (session.user()?.tenant && elapsed() - refreshedAt > REFRESH) {
          await inTurn(refresh);
          if (session.user()) await flush(session.user().id, { again: true });   // what the server refused may have been set right meanwhile
        }
      }
    } catch (e) {
      if (e instanceof Refused) refreshedAt = elapsed() - REFRESH + QUIET;   // not again before a minute has passed
      report(e);
    } finally {
      working = false;
    }
  }

  // --- Who and where ---

  till.setLanguage = (wish) => { language = wish === 'en' ? 'en' : 'vi'; };

  offer('signIn', async (at) => {
    await contact();   // leaving the page without a connection would leave nothing to come back to
    await session.begin(at ?? tenant);
  });

  offer('confirmUser', async () => {
    if (!isLive()) throw new SignInNeeded();
    await store.write((tx) => tx.put('meta', 'last-user', session.user().id));
    session.setUser({ ...session.user(), confirmed: true });
    await changed();
    work();
  });

  offer('signOut', async () => {
    // A full device must not keep anybody signed in; it is stored later then.
    gone = await store.write((tx) => tx.remove('meta', 'last-user')).then(() => false, () => true);
    const leaving = session.end(online);
    await changed();
    await leaving;
  });

  offer('chooseTenant', (at) => inTurn(async () => {
    if (!isLive()) throw new SignInNeeded();
    if (isAsked()) throw fail('till.wrong-phase');
    if (!session.user().tenants.includes(at)) throw fail('till.no-tenant');
    session.setUser(member(session.user(), at));
    await store.write((tx) => tx.put('meta', 'tenant', at));
    previewed = null;
    await changed();
    await refresh();
  }));

  offer('registers', async () => {
    requireUser();
    await nameDevice();
    return (await everything('PosRegister', {})).map(registerOf).filter((r) => r.active)
      .map((r) => ({ name: r.name, title: r.title, store: r.store, bound: r.device !== null, boundHere: isHere(r.device) }));
  });

  offer('bindRegister', (name) => inTurn(async () => {
    requireUser();
    await nameDevice();
    if (shift) throw fail('till.wrong-phase');   // its numbers are counted here
    // Whoever gets that register next counts on from what the server has.
    const unsent = unsentRecords.filter((r) => r.tenant === tenant && r.register !== name && (r.state === 'waiting' || r.trying));
    if (unsent.length) throw fail('till.register-has-receipts', { count: unsent.length, register: unsent[0].register });
    const all = await everything('PosRegister', {});
    const bind = (doc, to) => data('PUT', pathOf('PosRegister', doc.name), { device: to }, { 'If-Match': `"${doc.version}"` });
    // A device has one register: the others would wait for a device that does not come.
    for (const other of all) if (isHere(other.data.device) && other.name !== name) await bind(other, null);
    const register = all.find((r) => r.name === name) ?? await get('PosRegister', name);
    if (!isHere(register.data.device)) {
      await store.write((tx) => forgetPromisesOf(tx, tenant, name));
      await bind(register, device);
    }
    await refresh();
  }));

  offer('openShift', ({ openingCash }) => inTurn(async () => {
    const user = requireUser();
    await refresh();   // the menu and the bank account for this shift, and the shift itself when an earlier answer was lost
    if (!shop?.register) throw fail('till.wrong-phase');
    if (shift?.cashier.id === user.id) return;
    if (shift) throw fail('pos.shift.already-open', { field: 'register', register: shift.register });
    const at = tenant;
    const { register } = shop;
    let doc;
    try {
      doc = await data('POST', '/api/doc/PosShift', { register: register.name, device, opening_cash: toServer(openingCash, book.content.currency) });
    } catch (e) {
      if (!(e instanceof Unreachable) && !(e instanceof Refused && e.answer.codes.includes('pos.shift.already-open'))) throw e;
      await fetchShift(user, at, register).catch(() => { });   // it may have been this very request that opened it
      if (shift?.cashier.id !== user.id) throw e;
      return;
    }
    await takeOver(doc, user, at);
  }));

  // --- Selling ---

  function priced(lines, at) {
    if (!book || !shop?.register) throw fail('till.wrong-phase');
    if (!canPrice(book.content)) throw fail('till.outdated');
    try {
      return priceCart({ ...book.content, version: book.version },
        { store: shift?.store ?? shop.register.store, at: shopTime(at, shift?.timeZone ?? shop.timeZone).slice(0, 19), lines });
    } catch (e) {
      throw fail(e.code ?? 'till.unexpected', e.params);
    }
  }

  till.price = (lines, at) => priced(lines, rightTime(at?.getTime()).at);

  const recordOf = (open, cashier, id, counter) => ({ id, tenant: open.tenant, cashier: cashier.id, cashierName: cashier.name, shift: open.name, register: open.register,
    businessDate: open.businessDate, currency: open.currency, timeZone: open.timeZone, counter, guessed: open.guessed });

  offer('sell', async (sale) => {
    // Copies, because the screen may go on with its own while this waits for the store.
    const { lines, payments, buyer, key } = structuredClone(sale);
    const user = who();
    const unsigned = isLive() ? null : 'asked';   // anybody could be standing here
    const mine = shift;
    const used = book;
    if (!user || isAsked() || !mine || !shop?.register) throw fail('till.wrong-phase');
    if (mine.cashier.id !== user.id) throw fail('pos.sale.not-your-shift', { field: 'shift', shift: mine.name });
    const { at, offset: ahead } = rightTime(sale.at?.getTime());
    const amounts = priced(lines, at);
    checkPayments(payments, amounts.total, mine, language);
    if (mine.guessed) {
      requireUser();
      await contact();   // only the server can say whether the number is free
    }
    const id = uuidV7(now(), random);
    const stored = await store.write(async (tx) => {
      const earlier = await madeWith(tx, key);
      if (earlier) return earlier;
      const open = await tx.get('meta', shiftKey(mine.tenant));   // another tab may have closed it, or be counting
      if (open?.name !== mine.name || open.counting) throw fail('till.wrong-phase');
      const counter = await takeCounter(tx, open, key);
      const { body, receipt } = saleOf({ id, number: receiptNumber(open.register, open.businessDate, counter), shift: open, at, offset: ahead,
        book: { ...used.content, version: used.version }, lines, priced: amounts, payments, buyer });
      await remember(tx, key, id);
      return outbox.add(tx, { ...recordOf(open, open.cashier, id, counter), unsigned, body: JSON.stringify(body), receipt });
    });
    // From here on the sale is there, whatever happens to this tab.
    if (!mine.guessed) {
      changed().then(work);
      return shownReceipt(stored);
    }
    await flush(user.id, { now: true, only: stored.id }).catch(() => { });
    const { sent, left } = await whereIs(stored.id);
    if (sent) await changeShift(mine, { guessed: false }).catch(() => { });
    await changed();
    return shownReceipt(sent ?? left ?? stored);
  });

  offer('reserveNumber', async (key) => {
    const mine = shift;
    if (!key || isAsked() || !mine || !shop?.register) throw fail('till.wrong-phase');
    if (mine.cashier.id !== who()?.id) throw fail('pos.sale.not-your-shift', { field: 'shift', shift: mine.name });
    return store.write(async (tx) => {
      const sold = await madeWith(tx, key);
      if (sold) return sold.receipt.printedNumber;
      const open = await tx.get('meta', shiftKey(mine.tenant));
      if (open?.name !== mine.name || open.counting) throw fail('till.wrong-phase');
      return receiptNumber(open.register, open.businessDate, await promiseCounter(tx, open, key));
    });
  });

  offer('releaseNumber', (key) => store.write((tx) => forgetPromise(tx, key)));

  offer('sold', async (key) => {
    const record = await store.read((tx) => madeWith(tx, key));
    return record ? shownReceipt(record) : null;
  });

  /** The receipt that was made with a key of the screen, wherever it is by now. */
  async function madeWith(tx, key) {
    const id = key && ((await tx.get('meta', 'keys')) ?? []).find((k) => k.key === key)?.id;
    return id ? (await tx.get('outbox', id)) ?? (await tx.get('sent', id)) : undefined;
  }

  async function remember(tx, key, id) {
    if (key) await tx.put('meta', 'keys', [{ key, id }, ...((await tx.get('meta', 'keys')) ?? []).filter((k) => k.key !== key)].slice(0, KEYS));
  }

  const whereIs = (id) => store.read(async (tx) => ({ sent: await tx.get('sent', id), left: await tx.get('outbox', id) }));

  // --- Receipts ---

  /** A record of the outbox or of what was sent, as a receipt. */
  function shownReceipt(record) {
    const sync = record.sentAt !== undefined ? 'sent' : record.state === 'attention' ? 'attention' : isLive() && record.cashier === session.user().id && !record.unsigned ? 'waiting' : 'blocked';
    const e = record.error;
    return frozen({ ...structuredClone(record.receipt), late: record.receipt.late || Boolean(record.lateBody), sync, refused: isRefusedReturn(record), onServer: record.onServer ? structuredClone(record.onServer) : null,
      error: e ? new TillError(e.code ?? 'till.unexpected', e.params, language, e.message) : null });
  }

  const fromDoc = (doc, originalNumber) => frozen({ ...receiptFrom(doc, { currency: book.content.currency, timeZone: shop.timeZone, book: book.content, people }, originalNumber), sync: 'sent', error: null, refused: false, onServer: null });

  /** As on the server: a cashier sees their own receipts, a manager all. Of the others only their number is shown. */
  const mayBeSeen = (record, anyShop = false) => {
    const user = who();
    if (user === null || isAsked()) return false;
    return record.tenant === user.tenant ? user.manager || record.cashier === user.id : anyShop && record.cashier === user.id;
  };

  /** Whether to try the server at all: without a connection the screen should not have to wait for a timeout. */
  const reachable = () => online && isLive() && !isAsked() && book !== null && shop !== null;

  offer('receipts', async ({ text = '', sync, ids, limit = 50 } = {}) => {
    const typed = text.trim().toUpperCase();
    const stored = await store.read(async (tx) => [...await tx.all('outbox'), ...await tx.all('sent')]);
    const found = new Map(stored.filter((r) => mayBeSeen(r, Boolean(ids)) && r.receipt.printedNumber.includes(typed) && (!ids || ids.includes(r.id))).map((r) => [r.id, shownReceipt(r)]));
    if (reachable() && !ids && (!sync || sync === 'sent')) {
      const filters = { docstatus: 1, limit: Math.min(limit, 200) };
      // The server finds whole numbers only: the last digits of a paper are completed for the open shift.
      if (typed) filters.printed_number = shift && /^\d{1,9}$/.test(typed) ? receiptNumber(shift.register, shift.businessDate, Number(typed)) : typed;
      try {
        // One that the device believes to be on its way stays that until the outbox has seen it arrive.
        const docs = await list('PosSale', filters);
        const numbers = new Map([...docs.map((d) => [d.name, d.data.printed_number]), ...stored.map((r) => [r.id, r.receipt.printedNumber])]);
        for (const doc of docs) if (!found.has(doc.name)) found.set(doc.name, fromDoc(doc, numbers.get(doc.data.original)));
      } catch (e) {
        if (!(e instanceof Unreachable || e instanceof SignInNeeded || e instanceof Refused)) throw e;   // the device's own are still worth showing
      }
    }
    return [...found.values()].filter((r) => !sync || r.sync === sync).sort((a, b) => Date.parse(b.time) - Date.parse(a.time) || (a.id < b.id ? 1 : -1)).slice(0, limit);
  });

  offer('receipt', async (id) => {
    const here = await whereIs(id);
    const [sent, left] = [here.sent, here.left].map((r) => (r && mayBeSeen(r) ? r : undefined));
    if (left) return shownReceipt(left);
    if (reachable()) {
      try {
        const answer = await ask('GET', pathOf('PosSale', id));
        if (answer.ok && answer.data.docstatus === 1) {
          const invoice = await ask('GET', pathOf('PosInvoice', id));
          const d = invoice.ok ? invoice.data.data : null;
          const original = answer.data.data.original ? await ask('GET', pathOf('PosSale', answer.data.data.original)) : null;
          return frozen({ ...fromDoc(answer.data, original?.ok ? original.data.data.printed_number : null), invoice: d && { status: d.status, number: d.number ?? null, lookup: d.lookup_code ?? null } });
        }
      } catch (e) {
        if (!sent || !(e instanceof Unreachable || e instanceof SignInNeeded)) throw e;
      }
    }
    if (sent) return shownReceipt(sent);
    throw fail('till.receipt-unknown');
  });

  // --- Returns ---

  /** The manager and the shift whose drawer pays. */
  function returning() {
    const user = requireUser();
    if (!user.manager) throw fail('pos.return.not-allowed');
    if (state.phase !== 'selling') throw fail('till.wrong-phase');
    return { user, open: shift };
  }

  /** The lines by the server's names for them: the screen may still hold the receipt that this device made. */
  async function namedLines(lines, original) {
    const { sent } = await whereIs(original.name);
    return lines.map((line) => {
      if (original.data.lines.some((r) => r.row_id === line.row)) return line;
      const i = sent ? sent.receipt.lines.findIndex((r) => r.row === line.row) : -1;
      return i < 0 ? line : { ...line, row: original.data.lines[i].row_id };
    });
  }

  /** A draft shows what a return would give back. It claims no number and counts nowhere. */
  async function preview(back, open) {
    const original = await get('PosSale', back.original);
    const lines = await namedLines(back.lines, original);
    const same = previewed?.original === original.name && previewed.shift === open.name ? previewed.id : null;
    previewed = null;   // after a refusal the next one starts afresh
    const id = same ?? uuidV7(now(), random);
    const counter = await store.read((tx) => lastCounter(tx, open)) + 1;
    const body = returnOf({ id, number: receiptNumber(open.register, open.businessDate, counter), shift: open, ...rightTime(), lines }, original);
    const draft = same ? await data('PUT', pathOf('PosSale', id), { lines: body.lines }) : await data('POST', '/api/doc/PosSale', body);
    previewed = { id, original: original.name, shift: open.name };
    return { shown: fromDoc(draft, original.data.printed_number), body };
  }

  offer('previewReturn', (back) => inTurn(async () => (await preview(back, returning().open)).shown));

  offer('giveBack', (back) => inTurn(async () => {
    const { user, open } = returning();
    const what = JSON.stringify(back.lines.map((l) => [l.row, l.qty, l.restock ?? null]));
    // Whoever made it: a return that is not decided yet may have been saved, and a second one would pay twice.
    const earlier = async (tx) => (await tx.all('outbox')).find((r) => r.original === back.original);
    let { made, pending } = await store.read(async (tx) => ({ made: await madeWith(tx, back.key), pending: await earlier(tx) }));
    if (made?.sentAt !== undefined) return shownReceipt(made);
    if (pending && (pending.cashier !== user.id || (back.key ? made?.id !== pending.id : pending.what !== what))) {
      if (!isRefusedReturn(pending)) throw fail('till.return-pending');
      await outbox.dropReturn(pending.id);
      pending = undefined;
    }
    const id = pending?.id ?? uuidV7(now(), random);
    if (pending) {
      await outbox.revive((r) => r.id === id);
    } else {
      const { shown: receipt, body } = await preview(back, open);
      await store.write(async (tx) => {
        const still = await tx.get('meta', shiftKey(open.tenant));
        if (still?.name !== open.name || still.counting) throw fail('till.wrong-phase');
        if (await earlier(tx)) throw fail('till.return-pending');   // made in another tab since
        const counter = await takeCounter(tx, still);
        const number = receiptNumber(still.register, still.businessDate, counter);
        await remember(tx, back.key, id);
        await outbox.add(tx, { ...recordOf(still, user, id, counter), original: back.original, what,
          body: JSON.stringify({ ...withPayments(body, back.payments, still.currency), receipt_id: id, receipt_number: number }),
          receipt: { ...receipt, id, printedNumber: number, cashier: user.name, payments: back.payments.map((p) => ({ ...p, change: 0 })) } });
      });
    }
    await flush(user.id, { now: true, only: id });
    const { sent, left } = await whereIs(id);
    // Refused, so nothing was saved and nobody is given money. It would only be in the way of closing the shift.
    if (left && isRefusedReturn(left)) await outbox.dropReturn(id);
    await changed();
    if (sent) return shownReceipt(sent);
    if (!left || !isRefusedReturn(left)) throw fail('till.return-pending');
    throw shownReceipt(left).error;
  }));

  // --- Counting and closing ---

  offer('startCounting', () => inTurn(async () => {
    const user = requireUser();
    if (!['selling', 'counting'].includes(state.phase)) throw fail('till.wrong-phase');
    const { name, tenant: at } = shift;
    await contact();
    await flush(user.id, { now: true });
    await store.write(async (tx) => {
      const open = await tx.get('meta', shiftKey(at));
      if (open?.name !== name) throw fail('till.wrong-phase');
      // Looked at in the transaction that stops the selling: no sale can come in between.
      const inTheWay = (await tx.all('outbox')).filter((r) => r.tenant === at && r.shift === name && !isRefusedReturn(r) && !(user.manager && r.state === 'attention'));
      if (inTheWay.length) throw fail('till.outbox-not-empty', { count: inTheWay.length });
      await tx.put('meta', shiftKey(at), { ...open, counting: true });
    });
    await changed();
  }));

  offer('stopCounting', async () => {
    if (!shift) return;
    await changeShift(shift, { counting: false, asked: null });
    await changed();
  });

  offer('count', (cash) => inTurn(async () => {
    const user = requireUser();
    if (state.phase !== 'counting') throw fail('till.wrong-phase');
    if (!Number.isSafeInteger(cash) || cash < 0) throw fail('till.unexpected');   // a request without an amount could pass for a count
    const open = shift;
    const amount = toServer(cash, open.currency);
    let doc = null;
    if ((await store.read((tx) => tx.get('meta', shiftKey(open.tenant))))?.asked) {
      // The answer to a count was lost. It may have been saved, and a cashier has only two.
      const { data: d } = await get('PosShift', open.name);
      if (d.counted_by === user.id && !isBlank(d.counted_cash) && Number(d.counted_cash) === amount) doc = { data: d };
    }
    if (!doc) {
      await changeShift(open, { asked: true });
      try {
        doc = await data('PUT', pathOf('PosShift', open.name), { counted_cash: amount });
      } catch (e) {
        if (e instanceof Refused) await changeShift(open, { asked: null });
        throw e;
      }
    }
    const counts = Number(doc.data.counts ?? 0);
    await changeShift(open, { counts, asked: null });
    await changed();
    return { countsLeft: user.manager ? null : Math.max(0, COUNTS - counts) };
  }));

  offer('closeShift', () => inTurn(async () => {
    requireUser();
    if (state.phase !== 'counting') throw fail('till.wrong-phase');
    const open = shift;
    let doc;
    try {
      doc = await data('POST', `${pathOf('PosShift', open.name)}/submit`);
    } catch (e) {
      // Closed already, by a request whose answer was lost or by a manager elsewhere: then these are the results.
      if (!(e instanceof Refused)) throw e;
      doc = await get('PosShift', open.name);
      if (doc.docstatus !== 1) throw e;
    }
    await forgetShift(open);
    previewed = null;
    await changed();
    const d = doc.data;
    const money = (amount) => fromServer(amount, open.currency);
    return { expected: money(d.expected_cash), counted: money(d.counted_cash), difference: money(d.cash_difference), sales: Number(d.sales_count ?? 0),
      salesTotal: money(d.sales_total), returns: Number(d.returns_count ?? 0), returnsTotal: money(d.returns_total), cash: money(d.cash_total), vietqr: money(d.vietqr_total), late: Number(d.late_sales ?? 0), drafts: Number(d.drafts ?? 0) };
  }));

  // --- Sending by hand ---

  offer('sync', async () => {
    await contact();
    if (session.live() && !session.user()) await identify();
    await flush(requireUser().id, { now: true });
    await inTurn(refresh);
    await flush(requireUser().id, { now: true, again: true });
  });

  offer('retry', async (id) => {
    const user = requireUser();
    const { left } = await whereIs(id);
    if (!left) return;
    if (left.cashier !== user.id && !(user.manager && left.tenant === user.tenant)) throw new SignInNeeded();
    await outbox.revive((r) => r.id === id);
    await flush(left.cashier, { now: true, only: id, vouched: left.cashier !== user.id });
    const { left: still } = await whereIs(id);
    const refused = still && isRefusedReturn(still);
    if (refused) await outbox.dropReturn(id);   // as in giveBack
    await changed();
    if (refused) throw shownReceipt(still).error;
  });

  const answer = (theirs) => async (ids) => {
    const user = requireUser();
    await outbox.answer(user.id, ids, theirs);
    await changed();
    if (theirs) work();
  };
  offer('confirmReceipts', answer(true));
  offer('denyReceipts', answer(false));

  offer('sendFor', async (cashier) => {
    const user = requireUser();
    if (!user.manager) throw fail('till.wrong-phase');
    const theirs = async () => (await store.read((tx) => tx.all('outbox'))).filter((r) => r.cashier === cashier && r.tenant === user.tenant);
    await outbox.revive((r) => r.cashier === cashier && r.tenant === user.tenant && !isRefusedReturn(r));
    const before = await theirs();
    await flush(cashier, { now: true, tenant: user.tenant, vouched: cashier !== user.id });
    await changed();
    const after = await theirs();
    const still = new Set(after.map((r) => r.id));
    // A refused return is neither: it changed nothing, and there is nothing to send.
    return { sent: before.filter((r) => !still.has(r.id)).length, left: after.filter((r) => !isRefusedReturn(r)).length };
  });

  // --- Start ---

  Object.defineProperty(till, 'state', { get: () => state, enumerable: true });
  try {
    await nameDevice();
    storageSafe = await env.persist().catch(() => false);
    signedInFor = (await session.finish())?.tenant ?? null;
  } catch (e) {
    problem = explained(e);
  }
  started = true;
  await reload().catch(report);
  env.channel?.addEventListener('message', () => reload().catch(report));
  env.onNewFiles(() => { if (outdated) { outdated = 'ready'; show(); } });
  if (outdated) env.lookForFiles();
  env.onWake(() => { quietUntil = 0; work(); });
  env.every(TICK, () => { watch(); work(); });   // apart, because sending itself may be what hangs
  work();
  return till;
}
