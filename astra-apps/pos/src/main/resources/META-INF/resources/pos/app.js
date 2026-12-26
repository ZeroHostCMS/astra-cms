// The screen of the till: shows `till.state` and turns taps into calls of the contract in till.js. Which picture is shown
// follows from the phase of the till first and from the address (#/pay, #/receipts, …) second, so the back button of a
// phone goes one step back instead of leaving the till.

import { createTill } from './till.js';
import { TEXTS, firstLanguage, textsFor } from './texts.js';
import { bare, paidSoFar, pieces } from './cart.js';
import { claimDraft, newDraft } from './draft.js';
import { announce, appeared, button, closeDialogs, confirm, dateTime, dialog, fill, guardDoubleTaps, h, icon, iconButton, money, setFormat, spinner, time, toast, viewChanged } from './ui.js';
import * as start from './screen-start.js';
import { sellScreen } from './screen-sell.js';
import { payScreen, settleScreen } from './screen-pay.js';
import { receiptScreen } from './screen-receipt.js';
import { receiptsScreen } from './screen-receipts.js';
import { returnScreen } from './screen-return.js';
import { closeScreen, closedScreen } from './screen-close.js';
import { answerButtons, clockText, statusScreen } from './screen-status.js';

const element = (id) => document.getElementById(id);

const remembered = {
  get(name) { try { return localStorage.getItem('astra-pos.' + name); } catch { return null; } },
  set(name, value) { try { localStorage.setItem('astra-pos.' + name, value); } catch { /* asked again next time */ } },
};

const app = {
  till: null,
  language: firstLanguage(remembered.get('language'), navigator.languages),
  t: null,
  draft: newDraft(),
  justSold: null,       // the receipt whose change is still to be given
  closed: null,         // the result of the shift that was just closed
  receipts: new Map(),  // seen in this window, so that a receipt opens at once
  returns: new Map(),   // id of a return that nobody is sure of -> how to go on with that one
  saveDraft: () => true,
  paidInOtherWindows: () => 0,

  get state() { return this.till.state; },

  /** The signed-in person may sell in the open shift. */
  get sellsHere() { return this.state.shift?.mine !== false; },

  /** What the cart costs, or the rule that it breaks. */
  priced(at) {
    if (!this.draft.lines.length || !this.state.book) return { priced: null, error: null };
    try {
      return { priced: this.till.price(bare(this.draft.lines), at), error: null };
    } catch (error) {
      return { priced: null, error };
    }
  },

  /** Every change of the cart comes through here. A cart without goods and without money has ended. */
  change(changes) {
    this.draft = { ...this.draft, ...changes, tenant: this.state.user?.tenant ?? this.draft.tenant };
    if (this.draft.lines.length || this.draft.paid.length) this.draftSafe = this.saveDraft(this.draft);
    else this.endCart();
  },

  /** The next customer begins with nothing of this one. The number is left out: this customer may have it in a transfer. */
  endCart() {
    this.till.releaseNumber(this.draft.key).catch(() => { /* the next cart has another key, and so another number */ });   // after a sale this does nothing
    this.draft = newDraft();
    this.draftSafe = this.saveDraft(this.draft);
  },

  /** The money received for this cart is in the hands of another person or in another shift, so it cannot become a sale here. */
  get paidElsewhere() {
    const { taken, tenant, paid } = this.draft;
    const { user, shift } = this.state;
    return paid.length > 0 && Boolean((taken && (taken.by !== user?.id || taken.shift !== shift?.name)) || (tenant && user?.tenant && tenant !== user.tenant));
  },

  /** What to say when a cart ends whose code may have been paid; empty when none was shown. */
  codedWarning({ coded }) { return coded.length ? `${this.t.codedTitle(coded.map((sum) => money(sum)).join(', '))} ${this.t.codedText}` : ''; },

  go(route, { replace = false } = {}) {
    const hash = '#/' + route;
    if (location.hash === hash || (route === '' && location.hash === '')) return show();
    if (!replace) location.hash = hash;
    else {
      history.replaceState(null, '', hash);
      show();
    }
  },

  /** The sentence of an error, begun with a capital: those of the server and the till are written to stand after a colon. */
  message(error) {
    const text = error?.code && error.message ? error.message : this.t.unexpected;
    return text.charAt(0).toLocaleUpperCase(this.language) + text.slice(1);
  },

  /** Runs one action at a time under a name, so that a second tap while the first still works does nothing. */
  async run(name, action, failed = (text) => toast(text, { kind: 'bad' })) {
    if (running.has(name)) return undefined;
    running.add(name);
    document.body.classList.add('busy');
    try {
      return await action();
    } catch (error) {
      failed(this.message(error), error);
      return undefined;
    } finally {
      running.delete(name);
      if (!running.size) document.body.classList.remove('busy');
      viewChanged();   // what was pressed has had its effect: a second tap was not meant for what stands there now
    }
  },

  signIn() { return this.run('sign-in', () => this.till.signIn()); },

  /** The person said that the name on the screen is theirs. */
  itIsMe() { return this.run('confirm-user', () => this.till.confirmUser()); },
};

const running = new Set();
let current = null;   // { name, param, screen }
let restored = null;
const hidden = new Set();   // banners that were dismissed in this window

/* ---------- which screen ---------- */

const SCREENS = {
  starting: start.startingScreen, who: start.whoScreen, signIn: start.signInScreen, tenant: start.tenantScreen, registers: start.registersScreen, open: start.openScreen,
  sell: sellScreen, pay: payScreen, settle: settleScreen, receipt: receiptScreen, receipts: receiptsScreen, return: returnScreen, close: closeScreen, closed: closedScreen, status: statusScreen,
};

function wanted() {
  const [, name = '', param = ''] = location.hash.split('/');
  const { state } = app;
  const { phase, user } = state;
  if (phase === 'starting') return { name: 'starting' };
  if (phase === 'confirm-user') return { name: 'who' };
  if (name === 'status') return { name: 'status' };
  if (phase === 'signed-out') return { name: 'signIn' };
  // Money that was received is given back before anybody goes on without the cart that it is for.
  if (app.paidElsewhere || (app.draft.paid.length && (name === 'settle' || name === 'tenant'))) return { name: 'settle', param };
  if (user && !user.tenant && user.tenants.length > 1) return { name: 'tenant' };
  if (name === 'tenant' && user?.tenants.length > 1) return { name: 'tenant' };
  if (phase === 'no-register' || (name === 'registers' && phase === 'no-shift')) return { name: 'registers' };
  if (name === 'receipts') return { name: 'receipts' };
  if (name === 'receipt' && param) return { name: 'receipt', param: decodeURIComponent(param) };
  if (phase === 'no-shift') return { name: app.closed ? 'closed' : state.shift ? 'sell' : 'open' };
  if (phase === 'counting' || name === 'close') return { name: 'close' };
  if (name === 'return' && param) return { name: 'return', param: decodeURIComponent(param) };
  if (name === 'pay' && app.sellsHere && app.draft.lines.length) return { name: 'pay' };
  return { name: 'sell', view: name === 'cart' ? 'cart' : '' };
}

function show(force = false) {
  const next = wanted();
  if (!force && current?.name === next.name && current.param === next.param) {
    if (current.view !== next.view) {
      current.view = next.view;
      viewChanged();
      renderHeader();
    }
    current.screen.update?.(next);
    return;
  }
  closeDialogs();
  current?.screen.leave?.();
  const screen = SCREENS[next.name](app, next);
  current = { ...next, screen };
  const main = element('main');
  main.className = 'screen-' + next.name;
  main.replaceChildren(screen.element);
  main.scrollTop = 0;
  document.title = (screen.title ? screen.title + ' · ' : '') + app.t.appName;
  renderHeader();
  renderBanner();
  viewChanged();
  const focus = screen.focus ?? main.querySelector('h1');
  if (focus?.tagName === 'H1') focus.tabIndex = -1;
  focus?.focus({ preventScroll: true });
}

/* ---------- header ---------- */

/** Receipts that nobody signed for are not on their way, although they wait. */
const unsigned = ({ unconfirmed, denied }) => (unconfirmed?.count ?? 0) + (denied?.count ?? 0);

const ROOTS = new Set(['starting', 'who', 'signIn', 'open', 'sell', 'closed']);

function connection() {
  const { t, state } = app;
  const { waiting, attention, others } = state.outbox;
  const sendable = waiting - unsigned(state.outbox);
  const unsent = waiting + others.reduce((sum, o) => sum + o.count, 0);
  if (attention) return { kind: 'bad', picture: 'alert', text: t.needAttention(attention) };
  if (!state.online) return { kind: 'warn', picture: 'offline', text: unsent ? t.offlineWaiting(unsent) : t.offline };
  if (state.signInNeeded) return { kind: 'warn', picture: 'lock', text: `${t.syncWaiting}: ${unsent}` };
  if (sendable) return { kind: 'info', picture: 'send', text: t.sending(sendable) };
  if (unsent) return { kind: 'warn', picture: 'clock', text: `${t.syncWaiting}: ${unsent}` };
  return { kind: 'ok', picture: 'online', text: t.online };
}

function renderHeader() {
  const { t, state } = app;
  // Before there is a register, no other screen could be behind the back button.
  const inner = current && !ROOTS.has(current.name) && !(current.name === 'settle' && app.paidElsewhere) && !(state.phase === 'no-register' && current.name !== 'status');
  if (state.phase === 'starting') return fill(element('header'));
  const { kind, picture, text } = connection();
  fill(element('header'),
    inner || current?.view === 'cart'
      ? iconButton('back', t.back, { 'data-focus': 'back', class: current?.view === 'cart' ? 'cart-only' : '', onclick: back })
      : null,
    h('img', { class: 'mark' + (inner ? ' wide-only' : ''), src: 'icon.svg', alt: '', width: 32, height: 32 }),
    h('div', { class: 'where' },
      h('strong', null, state.register?.title ?? t.appName),
      h('span', null, (app.sellsHere && state.shift?.cashier) || (state.user?.name ?? ''))),
    ...(current?.name === 'who' ? [] : [h('button', { type: 'button', class: 'chip ' + kind, 'data-focus': 'status', 'aria-label': `${text}. ${t.statusOpen}`, onclick: () => app.go('status') }, icon(picture), h('span', null, text)),
    iconButton('menu', t.menu, { 'data-focus': 'menu', onclick: openMenu })]));   // first the name, then everything else
  return undefined;
}

function back() {
  if (current.screen.back) return current.screen.back();
  // Opened directly or after a reload: there may be nothing of ours to go back to.
  return app.go('');
}

function openMenu() {
  const { t, state } = app;
  const box = dialog({ title: t.menuTitle, closeLabel: t.close });
  const row = (picture, label, action, hint) => h('button', { type: 'button', class: 'menu-row', onclick: () => { box.close(); action(); } },
    icon(picture), h('span', null, h('strong', null, label), hint && h('small', null, hint)));
  fill(box.body, h('div', { class: 'menu-list' },
    state.phase === 'selling' || state.phase === 'no-shift' ? row('receipt', t.goReceipts, () => app.go('receipts'), t.goReceiptsText) : null,
    row('send', t.goStatus, () => app.go('status')),
    state.phase === 'selling' ? row('cash', t.goClose, () => app.go('close')) : null,
    state.phase === 'no-shift' && state.user?.manager ? row('store', t.goRegister, () => app.go('registers'), state.register?.title) : null,
    state.phase !== 'counting' && state.user?.tenants.length > 1 ? row('store', t.goTenant, () => app.go('tenant'), state.user.tenant) : null,
    row('language', t.otherLanguage, () => setLanguage(app.language === 'vi' ? 'en' : 'vi')),
    state.user && !state.signInNeeded ? row('exit', t.signOut, signOut, state.user.name) : null));
}

async function signOut() {
  const { t, state } = app;
  // Whoever has the money settles it first. Anybody else must be able to leave, so that the one who has it can sign in.
  if (app.draft.paid.length && (app.draft.taken?.by ?? state.user?.id) === state.user?.id) { app.go('settle'); toast(t.settleFirst, { kind: 'bad' }); return; }
  const notes = [state.online ? null : t.signOutOffline, state.outbox.waiting ? t.signOutUnsent(state.outbox.waiting) : null, state.shift ? t.signOutShift : null, app.draft.lines.length ? t.signOutCart : null].filter(Boolean);
  if (notes.length && !(await confirm({ title: t.signOutTitle, text: notes.map((n) => h('span', { class: 'para' }, n)), yes: t.signOut, no: t.cancel, closeLabel: t.close }))) return;
  await app.run('sign-out', () => app.till.signOut());
}

function setLanguage(language) {
  app.language = language;
  app.t = textsFor(language);
  remembered.set('language', language);
  document.documentElement.lang = language;
  setFormat(language, app.till?.state.book?.currency);
  app.till?.setLanguage(language);
  if (current) show(true);
}

/* ---------- one banner at a time, the most urgent first; the status screen has them all ---------- */

function renderBanner() {
  const { t, state } = app;
  const { signInNeeded, storageSafe, book, outbox, problem } = state;
  const quiet = state.phase === 'starting' || state.phase === 'signed-out' || current?.name === 'status' || current?.name === 'who';
  const all = [problem && { id: 'problem-' + problem.code, kind: 'bad', text: app.message(problem), hide: true }, ...(quiet ? [] : [
    outbox.unconfirmed && { id: 'unsigned', kind: 'warn', text: t.unsignedNotice(outbox.unconfirmed.count, money(outbox.unconfirmed.total), state.user.name), buttons: [
      button(t.bannerDetails, { 'data-focus': 'unsigned-show', onclick: () => app.go('status') }), ...answerButtons(app, outbox.unconfirmed.ids)] },
    outbox.overdue && { id: 'overdue', kind: 'bad', text: t.overdueText(outbox.overdue), action: t.bannerDetails, run: () => app.go('status') },
    outbox.attention && { id: 'attention', kind: 'bad', text: t.bannerAttention(outbox.attention), action: t.bannerDetails, run: () => app.go('status') },
    signInNeeded && { id: 'sign-in', kind: 'warn', text: t.bannerSignIn, action: t.signIn, run: () => app.signIn() },
    state.outdated === 'ready' && { id: 'outdated', kind: 'warn', text: t.outdatedReady, action: t.reload, run: () => location.reload() },
    state.clockAhead && { id: 'clock', kind: 'warn', text: clockText(t, state.clockAhead), hide: true },
    book?.old && { id: 'prices', kind: 'warn', text: t.bannerOldPrices(dateTime(book.fetchedAt)), hide: true },
    !storageSafe && { id: 'storage', kind: 'warn', text: t.bannerStorage, action: t.bannerDetails, run: () => app.go('status'), hide: true },
  ])].filter((b) => b && !hidden.has(b.id));
  const banner = all[0];
  const height = element('banner').offsetHeight;
  fill(element('banner'), banner && h('div', { class: 'banner ' + banner.kind + (banner.buttons ? ' asks' : ''), role: 'status' }, icon('alert'), h('span', null, banner.text),
    banner.buttons && h('div', { class: 'answers' }, banner.buttons),
    banner.action && button(banner.action, { 'data-focus': 'banner', onclick: banner.run }),
    banner.hide && iconButton('close', t.dismiss, { onclick: () => { hidden.add(banner.id); renderBanner(); } })));
  if (element('banner').offsetHeight !== height) viewChanged();   // everything below it has moved
  else appeared(element('banner'));   // another one may stand in the same place
}

/* ---------- start ---------- */

/**
 * Opens the page again with its newer files when nobody is in the middle of something. Once: if that did not help, the
 * banner asks, because a till that reloads for ever sells nothing.
 */
function renew() {
  if (app.draft.lines.length || app.draft.paid.length || running.size || document.querySelector('dialog[open]')) return false;
  if (current && !['sell', 'open', 'signIn'].includes(current.name)) return false;
  try {
    if (Date.now() - Number(sessionStorage.getItem('astra-pos.renewed') ?? 0) < 3600_000) return false;
    sessionStorage.setItem('astra-pos.renewed', Date.now());
  } catch { return false; }
  location.reload();
  return true;
}

let before = null;
let bannerKey = '';

function changed() {
  const { state } = app;
  // Also at the start: a till without a price book still writes amounts and times in the chosen language.
  if (!before || state.book?.currency !== before.book?.currency) setFormat(app.language, state.book?.currency);
  if (state.shift?.mine) app.closed = null;
  if (state.user?.tenant && app.draft.tenant && app.draft.tenant !== state.user.tenant && !app.draft.paid.length) app.endCart();
  if (state.phase === 'signed-out' && app.draft.buyer) app.change({ buyer: null });
  if (restored && state.phase === 'selling' && app.sellsHere) {
    if (app.draft.lines.length) toast(app.t.cartRestored(pieces(app.draft.lines), time(restored)));
    restored = null;
  }
  if (before && before.online !== state.online) announce(state.online ? app.t.statusOnline : app.t.statusOffline);
  before = state;
  if (state.outdated === 'ready' && renew()) return;
  show();
  renderHeader();
  // An unchanged banner stays as it is, or a screen reader would say it again with every sale.
  const key = JSON.stringify([state.problem?.code, state.outbox.attention, state.outbox.overdue, state.outbox.unconfirmed?.ids, state.signInNeeded, state.storageSafe, Boolean(state.clockAhead), state.outdated, state.book?.old, state.book?.fetchedAt, state.phase, current.name]);
  if (key !== bannerKey) renderBanner();
  bannerKey = key;
}

function shortcuts(e) {
  if (e.defaultPrevented || e.ctrlKey || e.metaKey || e.altKey || document.querySelector('dialog[open]')) return;
  if (e.key === '/' && !e.target.closest('input, textarea') || e.key === 'F9') current?.screen.shortcut?.(e.key, e);
}

function showInsecure() {
  fill(element('main'), start.insecureScreen(app, () => { setLanguage(app.language === 'vi' ? 'en' : 'vi'); showInsecure(); }));
  document.title = `${app.t.insecureTitle} · ${app.t.appName}`;
}

let silent;
async function main() {
  // Without its styles the till is no use to anybody: until they are there, the page says that a file is missing.
  const styles = document.querySelector('link[rel=stylesheet]');
  if (!styles.sheet) await new Promise((resolve) => { styles.addEventListener('load', resolve, { once: true }); });
  document.documentElement.dataset.loaded = 'files';   // index.html watches until here; from here on this page speaks for itself
  app.t = textsFor(app.language);
  document.documentElement.lang = app.language;
  guardDoubleTaps(document);
  if (!window.isSecureContext) {
    showInsecure();
    element('main').querySelector('h1').focus({ preventScroll: true });
    return;
  }
  fill(element('main'), h('div', { class: 'center' }, h('img', { src: 'icon.svg', alt: '', width: 72, height: 72 }), spinner(app.t.starting)));
  // IndexedDB can stay silent for good, for example when the disk is full or another window holds it. It is still waited for.
  silent = setTimeout(() => fill(element('main'), h('div', { class: 'center', role: 'alert' }, icon('alert'), h('h1', null, app.t.storageSilent), h('p', null, app.t.storageSilentText),
    button(app.t.tryAgain, { kind: 'primary big', 'data-focus': 'start-again', onclick: () => location.reload() }))), 10_000);
  const [till, claimed] = await Promise.all([createTill(), claimDraft({ storage: localStorageOrNone(), locks: navigator.locks })]);
  app.till = till;
  app.draft = claimed.draft;
  app.saveDraft = claimed.save;
  app.paidInOtherWindows = claimed.elsewhere;
  till.setLanguage(app.language);
  if (claimed.restored) {
    // The window may have died after the sale was stored and before the cart was cleared.
    const sold = await till.sold(claimed.draft.key).catch(() => null);
    if (sold) {
      app.endCart();
      app.receipts.set(sold.id, sold);
      toast(app.t.cartWasSold(sold.printedNumber), { action: app.t.bannerDetails, onaction: () => app.go('receipt/' + encodeURIComponent(sold.id)) });
    } else restored = claimed.draft.savedAt;
  }
  till.addEventListener('change', changed);
  window.addEventListener('hashchange', () => show());
  window.addEventListener('storage', () => { if (current?.name === 'close') current.screen.update(); });   // a cart of another window
  window.addEventListener('keydown', shortcuts);
  // Promotions start and end by the clock, also while nobody touches the screen.
  setInterval(() => { if (current?.name === 'sell') current.screen.update(); }, 30_000);
  // The cart is on the device already. Ask only when that did not work.
  window.addEventListener('beforeunload', (e) => { if (app.draftSafe === false && (app.draft.lines.length || paidSoFar(app.draft.paid))) e.preventDefault(); });
  clearTimeout(silent);
  changed();
}

function localStorageOrNone() {
  const none = { length: 0, key: () => null, getItem: () => null, removeItem() {}, setItem() { throw new Error('no storage'); } };
  try { return window.localStorage ?? none; } catch { return none; }
}

main().catch((error) => {
  clearTimeout(silent);
  const t = app.t ?? TEXTS.vi;
  fill(element('main'), h('div', { class: 'center' }, icon('alert'), h('h1', null, t.startFailed), h('p', { role: 'alert' }, app.message(error)),
    button(t.tryAgain, { kind: 'primary', onclick: () => location.reload() })));
});
