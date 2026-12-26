// Counting the cash and closing the shift. Nothing here says or hints at what should be in the drawer, or whether too much
// or too little was counted, before the shift is closed: a count is only worth something when nobody knows the answer.

import { paidSoFar, pieces } from './cart.js';
import { button, dateTime, fill, h, icon, money, moneyField, note, time } from './ui.js';

const CASHIER_COUNTS = 2;

export function closeScreen(app) {
  const { t, till } = app;
  const root = h('div', { class: 'page narrow' });
  let saved = null;       // the count of this visit that waits for closing
  let message = null;
  let left = undefined;   // as the server said last
  let kind = '';

  const countsLeft = () => (left !== undefined ? left : app.state.user?.manager ? null : Math.max(0, CASHIER_COUNTS - (app.state.shift?.counts ?? 0)));

  function head() {
    const { shift } = app.state;
    return [h('h1', { tabindex: '-1' }, t.closeTitle), shift ? h('p', { class: 'muted' }, t.closeShiftOf(shift.cashier, time(shift.openedAt))) : null];
  }

  /** Money that was received for no sale is in the drawer, and nobody would know why the count is over. */
  function held(mine, elsewhere) {
    fill(root, head(),
      mine ? note('bad', t.closePaid(money(mine)), ' ', button(t.closeSettle, { 'data-focus': 'settle', onclick: () => app.go('settle/close') })) : null,
      elsewhere ? note('bad', t.closePaidElsewhere(money(elsewhere))) : null,
      app.state.phase === 'counting' ? goOn() : null);
  }

  /** Before the till stops selling: what will happen, and what is in the way. */
  function before() {
    const { online, outbox, user } = app.state;
    const cart = pieces(app.draft.lines);
    const others = outbox.others.reduce((sum, o) => sum + o.count, 0);
    const goStatus = () => button(t.closeGoStatus, { 'data-focus': 'unsent', onclick: () => app.go('status') });
    // What the server refused is no reason to keep a shift open for ever: a manager may close with it.
    const kept = outbox.attention + (user?.manager ? others : 0);
    fill(root, head(),
      h('ul', { class: 'facts' }, h('li', null, icon('lock'), t.closeStops), h('li', null, icon('cash'), t.countText), h('li', { class: 'strong' }, icon('alert'), user?.manager ? t.closeManager : t.closeOnce)),
      message ? note('bad', message) : null,
      cart ? note('warn', t.closeCartOpen(cart)) : null,
      !online ? note('warn', t.closeOffline) : null,
      outbox.waiting ? note('warn', t.closeUnsent(outbox.waiting), ' ', kept ? null : goStatus()) : null,
      kept ? note('warn', user?.manager ? t.closeManagerMay(kept) : t.closeCallManager(kept), ' ', goStatus()) : null,
      button(t.closeStart, { kind: 'primary big', 'data-focus': 'start', disabled: !online, onclick: () => app.run('start-count', async () => { message = null; await till.startCounting(); }, (text) => { message = text; show(); }) }));
  }

  let field = null;
  function counting() {
    const remaining = countsLeft();
    const problem = h('div');
    const none = remaining === 0;
    const typed = field?.value ?? null;
    field = moneyField({ id: 'counted', label: t.countLabel, hint: t.countText, value: typed, onchange: () => fill(problem), onenter: () => save() });
    const save = () => {
      if (field.value === null) { fill(problem, note('bad', t.countMissing)); field.input.focus(); return undefined; }
      const cash = field.value;
      return app.run('count', async () => {
        ({ countsLeft: left } = await till.count(cash));
        saved = cash;
        message = null;
        show(true);
      }, (text, error) => {
        if (error?.code === 'pos.shift.counted-too-often') left = 0;
        message = text;
        show(true);
      });
    };
    fill(root, head(), message ? note('bad', message) : null,
      none ? note('warn', t.countNone) : [field.element, problem,
        h('p', { class: 'hint' }, remaining === null ? t.closeManager : remaining === CASHIER_COUNTS ? t.closeOnce : t.countLeft(remaining)),
        button(t.countSave, { kind: 'primary big', 'data-focus': 'save-count', onclick: save })],
      goOn());
  }

  function ready() {
    const remaining = countsLeft();
    fill(root, head(), message ? note('bad', message) : null,
      h('div', { class: 'big-sum' }, h('span', null, t.countLabel), h('strong', null, money(saved))),
      h('p', { class: 'muted' }, t.countSavedText),
      button(t.closeNow, { kind: 'primary big', iconName: 'lock', 'data-focus': 'close-now', onclick: close }),
      remaining === 0 ? null : button(t.countAgain, { kind: 'big', 'data-focus': 'again', onclick: () => { saved = null; field = null; message = null; show(true); } }),
      remaining === null ? null : h('p', { class: 'hint' }, remaining ? t.countLeft(remaining) : t.countNone),
      goOn());
  }

  const goBack = () => app.run('stop-count', async () => {
    if (app.state.phase === 'counting') await till.stopCounting();
    app.go('');
  });
  const goOn = () => h('div', { class: 'go-on' }, button(t.closeBack, { kind: 'quiet', iconName: 'back', 'data-focus': 'go-on', onclick: goBack }), h('p', { class: 'hint' }, t.closeBackText));

  function close() {
    return app.run('close', async () => {
      const shift = app.state.shift;
      app.closed = await till.closeShift();
      app.closed = { ...app.closed, shift };
      app.go('', { replace: true });
    }, (text, error) => {
      const again = { 'pos.shift.receipts-after-count': t.countVoid, 'pos.shift.difference-too-large': countsLeft() === 0 ? t.countDiffersNone : t.countDiffers, 'pos.shift.not-counted': t.countMissing }[error?.code];
      message = again ?? text;
      if (again) { saved = null; field = null; }
      show(true);
    });
  }

  function show(moveFocus = false) {
    const waiting = [paidSoFar(app.draft.paid), app.paidInOtherWindows()];
    if (waiting[0] || waiting[1]) { kind = 'held'; held(...waiting); return; }
    const next = app.state.phase !== 'counting' ? 'before' : saved === null ? 'counting' : 'ready';
    if (next !== 'counting') { if (next === 'before') { field = null; saved = null; } }
    // Typing goes on while the state of the till changes around it.
    else if (kind === 'counting' && !moveFocus) return;
    const changed = kind !== next;
    kind = next;
    ({ before, counting, ready })[next]();
    if ((changed || moveFocus) && root.isConnected) (next === 'counting' ? field.input : root.querySelector('h1')).focus({ preventScroll: true });
  }

  show();
  return { title: t.closeTitle, element: root, update: () => show(), back: goBack };
}

/** The result, in figures that a cashier can write into the cash book. */
export function closedScreen(app) {
  const { t, closed: c } = app;
  const row = (label, value) => h('div', { class: 'sum-row' }, h('span', null, label), h('strong', null, value));
  const verdict = c.difference === 0 ? note('ok', h('strong', null, t.closedMatch)) : note('warn', h('strong', null, c.difference < 0 ? t.closedShort(money(-c.difference)) : t.closedOver(money(c.difference))));
  return {
    title: t.closedTitle,
    element: h('div', { class: 'page narrow' }, h('h1', { class: 'done-title' }, icon('check'), t.closedTitle),
      c.shift ? h('p', { class: 'muted' }, t.closeShiftOf(c.shift.cashier, dateTime(c.shift.openedAt))) : null,
      verdict,
      h('div', { class: 'card' }, row(t.closedExpected, money(c.expected)), row(t.closedCounted, money(c.counted))),
      h('div', { class: 'card' }, row(t.closedSales, `${c.sales} · ${money(c.salesTotal)}`), row(t.closedReturns, `${c.returns} · ${money(c.returnsTotal)}`), row(t.closedCash, money(c.cash)), row(t.closedVietqr, money(c.vietqr))),
      c.late ? note('warn', t.closedLate(c.late)) : null,
      c.drafts ? note('warn', t.closedDrafts(c.drafts)) : null,
      button(t.closedDone, { kind: 'primary big', onclick: () => { app.closed = null; app.go(''); } })),
  };
}
