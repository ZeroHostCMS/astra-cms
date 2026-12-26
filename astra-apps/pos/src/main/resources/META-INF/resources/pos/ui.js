// Building blocks of the screen. Text always becomes a text node: nothing from the menu, a customer or the server is HTML.

export function h(tag, attrs, ...children) {
  const node = document.createElement(tag);
  for (const [name, value] of Object.entries(attrs ?? {})) {
    if (value === null || value === undefined || value === false) continue;
    if (name.startsWith('on')) node.addEventListener(name.slice(2), value);
    else if (name === 'class') node.className = value;
    else node.setAttribute(name, value === true ? '' : value);
  }
  add(node, children);
  return node;
}

function add(node, children) {
  for (const child of children.flat(Infinity)) {
    if (child === null || child === undefined || child === false) continue;
    node.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
}

// A node that is used again leaves the page, and loses the focus, while the new content is still being put together.
let focused = null;
document.addEventListener('focusin', (e) => { focused = e.target; });

/** Replaces the content of a node. The focus stays on the element with the same `data-focus`, so keyboards keep their place. */
export function fill(container, ...children) {
  const active = container.contains(document.activeElement) ? document.activeElement
    : document.activeElement === document.body && focused && !focused.isConnected ? focused : null;
  const key = active?.closest('[data-focus]')?.dataset.focus;
  const fresh = document.createDocumentFragment();
  add(fresh, children);
  container.replaceChildren(fresh);
  if (key) container.querySelector(`[data-focus="${CSS.escape(key)}"]`)?.focus({ preventScroll: true });
}

/* ---------- icons ---------- */

const PATHS = {
  menu: 'M4 7h16M4 12h16M4 17h16',
  back: 'M14.5 5.5 8 12l6.5 6.5',
  close: 'm6 6 12 12M18 6 6 18',
  search: 'M10.5 17a6.5 6.5 0 1 0 0-13 6.5 6.5 0 0 0 0 13Zm5-1.5L20 20',
  plus: 'M12 5v14M5 12h14',
  minus: 'M5 12h14',
  trash: 'M5 7h14M10 4h4M7 7l1 13h8l1-13M10.5 11v5M13.5 11v5',
  check: 'm5 12.5 4.5 4.5L19 7.5',
  alert: 'M12 4 2.8 20h18.4L12 4Zm0 6v5m0 2.4v.1',
  offline: 'M4 4l16 16M7 18h10.5M7 18a4 4 0 0 1-.6-7.9M9.5 6.6A5.5 5.5 0 0 1 17 11a3.5 3.5 0 0 1 3 5',
  online: 'M7 18a4 4 0 0 1-.6-7.9A5.5 5.5 0 0 1 17 11a3.5 3.5 0 0 1 .5 7H7Z',
  send: 'M12 19V6M6.5 11 12 5.5l5.5 5.5',
  print: 'M7 9V4h10v5M7 17H4V9h16v8h-3M7 14h10v6H7z',
  receipt: 'M6 3v18l2-1.5 2 1.5 2-1.5 2 1.5 2-1.5 2 1.5V3l-2 1.5L14 3l-2 1.5L10 3 8 4.5 6 3Zm3 6h6M9 13h6',
  cash: 'M3 7h18v10H3zM12 14.5a2.5 2.5 0 1 0 0-5 2.5 2.5 0 0 0 0 5ZM6 10v4M18 10v4',
  qr: 'M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h2v2h-2zM18 18h2v2h-2zM18 14h2M14 18v2',
  clock: 'M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18Zm0-14v5l3.5 2',
  user: 'M12 12a4 4 0 1 0 0-8 4 4 0 0 0 0 8Zm-7 8c.6-3.6 3.3-5.5 7-5.5s6.4 1.9 7 5.5',
  store: 'M4 10v10h16V10M3 10l2-6h14l2 6zM9 20v-6h6v6',
  lock: 'M6 11h12v9H6zM8.5 11V8a3.5 3.5 0 0 1 7 0v3',
  storage: 'M4 6h16v5H4zM4 13h16v5H4zM7 8.5h.1M7 15.5h.1',
  cup: 'M6 8h12l-1.5 12h-9L6 8Zm-1-3h14v3H5zM11 5l1-3',
  returned: 'M9 6 4.5 10.5 9 15M5 10.5h9a5 5 0 0 1 0 10h-3',
  language: 'M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18ZM3.5 12h17M12 3c-5 5.5-5 12.5 0 18 5-5.5 5-12.5 0-18Z',
  exit: 'M13 4H5v16h8M10 12h10m-3.5-3.5L20 12l-3.5 3.5',
};

export function icon(name) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('class', 'icon');
  svg.setAttribute('aria-hidden', 'true');
  const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
  path.setAttribute('d', PATHS[name]);
  svg.append(path);
  return svg;
}

/* ---------- amounts and times ---------- */

let locale = 'vi-VN';
let currency = 'VND';
let digits = 0;
let forTotals;
let forLines;
let forTime;
let forDateTime;
setFormat('vi', 'VND');

export function setFormat(language, currencyCode) {
  locale = language === 'vi' ? 'vi-VN' : 'en-GB';
  currency = currencyCode || 'VND';
  digits = new Intl.NumberFormat('en', { style: 'currency', currency }).resolvedOptions().maximumFractionDigits;
  // Made once: a menu shows hundreds of amounts, and making a formatter costs far more than using it.
  forTotals = new Intl.NumberFormat(locale, { style: 'currency', currency, currencyDisplay: 'narrowSymbol' });
  forLines = new Intl.NumberFormat(locale, { minimumFractionDigits: digits, maximumFractionDigits: digits });
  forTime = new Intl.DateTimeFormat(locale, { hour: '2-digit', minute: '2-digit' });
  forDateTime = new Intl.DateTimeFormat(locale, { day: '2-digit', month: '2-digit', year: 'numeric', hour: '2-digit', minute: '2-digit' });
}

export const currencyDigits = () => digits;
const units = (minor) => minor / 10 ** digits;

/** With the sign of the currency, for totals. */
export const money = (minor) => forTotals.format(units(minor));

/** The number alone, where every amount around it is in the same currency. */
export const amount = (minor) => forLines.format(units(minor));

/** A VAT rate is a decimal text, so 8.5 is written 8,5 in Vietnamese. */
export const percent = (rate) => new Intl.NumberFormat(locale, { maximumFractionDigits: 6 }).format(Number(rate));

export const time = (iso) => forTime.format(new Date(iso));
export const dateTime = (iso) => forDateTime.format(new Date(iso));

/* ---------- controls ---------- */

export function button(label, { iconName, kind = '', ...attrs } = {}) {
  return h('button', { type: 'button', class: ('btn ' + kind).trim(), ...attrs }, iconName && icon(iconName), h('span', null, label));
}

/** A button with a picture only; the label is for screen readers and the tooltip. */
export function iconButton(name, label, attrs = {}) {
  return h('button', { type: 'button', 'aria-label': label, title: label, ...attrs, class: 'icon-btn ' + (attrs.class ?? '') }, icon(name));
}

/**
 * An amount that is typed as digits only. In a currency with decimals the last digits are the cents, as on every till, so
 * the value is always a whole number of the smallest unit.
 */
export function moneyField({ id, label, hint, value = null, invalid, onchange, onenter }) {
  const read = () => (input.value.replace(/\D/g, '') === '' ? null : Number(input.value.replace(/\D/g, '').slice(0, 12)));
  const show = (v) => { input.value = v === null ? '' : amount(v); };
  const input = h('input', {
    id, class: 'money-input', type: 'text', inputmode: 'numeric', autocomplete: 'off', enterkeyhint: 'done', 'data-focus': id,
    'aria-describedby': hint ? id + '-hint' : null, 'aria-invalid': invalid ? 'true' : null,
    oninput: () => {
      const after = input.value.slice(input.selectionStart).replace(/\D/g, '').length;
      show(read());
      let at = input.value.length;
      for (let left = after; left > 0 && at > 0; at--) if (/\d/.test(input.value[at - 1])) left--;
      input.setSelectionRange(at, at);
      onchange?.(read());
    },
    onfocus: () => input.select(),
    onkeydown: (e) => { if (e.key === 'Enter' && onenter) { e.preventDefault(); if (!e.repeat) onenter(); } },
  });
  show(value);
  const thousand = digits === 0 && h('button', { type: 'button', class: 'btn quiet', 'aria-label': label + ' × 1000', onclick: () => {
    if (!read()) return;
    show(Math.min(read() * 1000, 999_999_999_999));
    onchange?.(read());
  } }, '000');
  return {
    element: h('div', { class: 'field' }, h('label', { for: id }, label), h('div', { class: 'money-row' }, input, thousand), hint && h('p', { class: 'hint', id: id + '-hint' }, hint)),
    input,
    get value() { return read(); },
    set value(v) { show(v); },
  };
}

export function stepper({ qty, label, less, more, onchange, focus, min = 1, max = 10_000, removable = true }) {
  return h('div', { class: 'stepper', role: 'group', 'aria-label': label },
    iconButton(qty <= min && removable ? 'trash' : 'minus', less, { 'data-focus': focus + '-less', disabled: qty <= min && !removable, onclick: () => onchange(qty - 1) }),
    h('span', { class: 'qty' }, qty),
    iconButton('plus', more, { 'data-focus': focus + '-more', disabled: qty >= max, onclick: () => onchange(qty + 1) }));
}

/** `kind`: ok, warn, bad or info. Each has its own picture, so nothing depends on seeing colours. */
export function note(kind, ...children) {
  const picture = { ok: 'check', warn: 'alert', bad: 'alert', info: 'clock' }[kind];
  return h('div', { class: 'note ' + kind, role: kind === 'bad' ? 'alert' : null }, icon(picture), h('div', null, ...children));
}

export function spinner(text) {
  return h('div', { class: 'loading', role: 'status' }, h('span', { class: 'spinner', 'aria-hidden': 'true' }), text);
}

/* ---------- saying things ---------- */

/** For screen readers; the last one wins when several come at once. */
let pending;
export function announce(text) {
  clearTimeout(pending);
  pending = setTimeout(() => { document.getElementById('announcer').textContent = text; }, 150);
}

let toastTimer;
/** Shows a sentence for a moment. Returns how to take it away before. */
export function toast(text, { kind = 'info', action, onaction } = {}) {
  const box = document.getElementById('toast');
  clearTimeout(toastTimer);
  const hide = () => node.remove();
  const node = h('div', { class: 'toast ' + kind, role: kind === 'bad' ? 'alert' : 'status' },
    icon({ bad: 'alert', ok: 'check', info: 'check' }[kind]), h('span', null, text),
    action && h('button', { type: 'button', class: 'btn', onclick: () => { hide(); viewChanged(); onaction(); } }, action));   // only this tap was on the message; quick ones on an item all count
  box.replaceChildren(node);
  appeared(node);
  toastTimer = setTimeout(hide, kind === 'bad' ? 8000 : 5000);
  return hide;
}

/* ---------- a second tap in the same place ---------- */

// Buttons of two steps lie on top of each other: without this, a double tap on "take payment" would also press "done".
const SAME_PLACE = 48;
const SETTLE = 600;
let changedAt = -Infinity;
let last = null;

/**
 * Whether what is being handled was pressed too soon after {@code moment} to be meant for what stands there since. It counts when
 * the finger came down: on a device that is stuck for a second, the tap waits and is handled much later.
 */
export const tooSoonAfter = (moment, event = window.event) => (event?.timeStamp ?? performance.now()) - moment < SETTLE;

/** Tells that the picture under the finger has just changed. */
export function viewChanged() { changedAt = performance.now(); }

/** Tells that a part has just appeared. It only matters under the finger: anywhere else, two quick taps are two taps. */
export function appeared(node) {
  if (!last || last.byKey) return;
  const r = node.getBoundingClientRect();
  if (r.height && last.y > r.top - SAME_PLACE && last.y < r.bottom + SAME_PLACE && last.x > r.left - SAME_PLACE && last.x < r.right + SAME_PLACE) viewChanged();
}

export function guardDoubleTaps(root) {
  root.addEventListener('click', (e) => {
    const now = e.timeStamp;
    const byKey = e.detail === 0;
    // Choosing with the arrow keys clicks as well, and so does a label for its box; neither can press the wrong button.
    if (byKey && e.target.closest('input, label')) return;
    const near = last && (byKey ? last.byKey : !last.byKey && Math.hypot(e.clientX - last.x, e.clientY - last.y) < SAME_PLACE);
    if (near && tooSoonAfter(changedAt, e) && now - last.at < SETTLE * 2) {
      e.preventDefault();
      e.stopImmediatePropagation();
      return;
    }
    last = { x: e.clientX, y: e.clientY, at: now, byKey };
  }, true);
  // A key that is held down must not press a button again and again.
  root.addEventListener('keydown', (e) => {
    if (e.repeat && (e.key === 'Enter' || e.key === ' ') && e.target.closest('button, a')) e.preventDefault();
  }, true);
}

/* ---------- dialogs ---------- */

const open = new Set();

/** A sheet on phones, a window on larger screens. The browser keeps the focus inside and gives it back afterwards. */
export function dialog({ title, closeLabel, wide = false, onclose }) {
  const body = h('div', { class: 'dialog-body' });
  const footer = h('div', { class: 'dialog-footer' });
  const heading = h('h2', { id: 'dialog-title-' + (open.size + 1), tabindex: '-1', autofocus: true }, title);
  const back = document.activeElement?.dataset?.focus;
  const node = h('dialog', { class: wide ? 'wide' : null, 'aria-labelledby': heading.id },
    h('div', { class: 'dialog-head' }, heading, iconButton('close', closeLabel, { onclick: () => node.close() })), body, footer);
  node.addEventListener('click', (e) => { if (e.target === node) node.close(); });
  node.addEventListener('close', () => {
    open.delete(node);
    node.remove();
    viewChanged();
    if (document.activeElement === document.body && back) document.querySelector(`[data-focus="${CSS.escape(back)}"]`)?.focus({ preventScroll: true });
    onclose?.();
  });
  document.body.append(node);
  node.showModal();
  open.add(node);
  viewChanged();
  return { node, body, footer, close: () => node.close() };
}

export function closeDialogs() { for (const node of [...open]) node.close(); }

/** Asks before something that cannot be taken back. Resolves with true or false. */
export function confirm({ title, text, yes, no, closeLabel, danger = false }) {
  return new Promise((resolve) => {
    let answer = false;
    const box = dialog({ title, closeLabel, onclose: () => resolve(answer) });
    fill(box.body, h('p', null, text));
    fill(box.footer, button(no, { onclick: () => box.close() }), button(yes, { kind: danger ? 'danger' : 'primary', onclick: () => { answer = true; box.close(); } }));
  });
}
