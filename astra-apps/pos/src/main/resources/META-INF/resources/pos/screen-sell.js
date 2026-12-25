// The menu and the cart. On a phone the cart is a step of its own (#/cart); on a tablet both are side by side.
//
// The tiles are built once for each price book. A tap changes a badge and the cart, never the whole menu, so 300 items
// stay fast on a cheap tablet.

import { modifiersOf, paidSoFar, pieces, put, search, searchIndex, setQty } from './cart.js';
import { uuid } from './draft.js';
import { chooseOptions } from './screen-options.js';
import { amount, announce, appeared, button, confirm, fill, h, icon, iconButton, money, note, spinner, stepper, toast } from './ui.js';

/** More tiles than anybody reads; typing one more letter is faster than scrolling. */
const RESULTS = 60;

export function sellScreen(app, { view }) {
  const { t, till } = app;
  if (!app.sellsHere) return notMine(app);

  let book;
  let items = new Map();
  let index = [];
  let group = '';
  let badges = new Map();   // item code -> its tiles

  const input = h('input', { id: 'search', type: 'search', autocomplete: 'off', autocapitalize: 'off', spellcheck: 'false', enterkeyhint: 'go',
    placeholder: t.searchPlaceholder, 'aria-label': t.searchLabel, 'aria-keyshortcuts': '/', oninput: () => showMenu(), onkeydown: searchKey });
  const clear = iconButton('close', t.searchClear, { class: 'clear', onclick: () => { input.value = ''; showMenu(); input.focus(); } });
  const tabs = h('div', { class: 'groups', role: 'group', 'aria-label': t.groups });
  const all = h('div', { class: 'menu-all' });
  const results = h('div', { class: 'menu-results' });
  const scroller = h('div', { class: 'menu-scroll', onclick: tapTile, onkeydown: moveInGrid }, all, results);
  const bar = h('div', { class: 'cart-bar' });
  const cart = h('section', { class: 'cart', 'aria-label': t.cart });
  const root = h('div', { class: 'sell', 'data-view': view },
    h('section', { class: 'menu', 'aria-label': t.searchLabel }, h('div', { class: 'menu-top' }, h('div', { class: 'search' }, icon('search'), input, clear), tabs), scroller, bar), cart);

  /* ---------- menu ---------- */

  function tile(item) {
    const badge = h('span', { class: 'count' });
    const node = h('button', { type: 'button', class: 'tile', 'data-item': item.code }, h('span', { class: 'tile-title' }, item.title), h('span', { class: 'tile-price' }, amount(item.price)), badge);
    if (!badges.has(item.code)) badges.set(item.code, []);
    badges.get(item.code).push(badge);
    return node;
  }

  function buildMenu() {
    book = app.state.book;
    items = new Map((book?.items ?? []).map((i) => [i.code, i]));
    index = searchIndex(book?.items ?? []);
    badges = new Map();
    if (!book) {
      fill(tabs);
      fill(all, app.state.online ? spinner(t.loading) : empty('offline', t.bookMissing, t.bookMissingText));
      return;
    }
    const byGroup = Map.groupBy ? Map.groupBy(book.items, (i) => i.group) : groupBy(book.items);
    const groups = book.groups.filter((g) => byGroup.has(g.code));
    if (!groups.some((g) => g.code === group)) group = '';
    const tab = (code, title) => h('button', { type: 'button', class: 'group', 'data-group': code, 'data-focus': 'group-' + code, 'aria-pressed': String(code === group),
      onclick: (e) => { group = code; input.value = ''; showMenu(); scroller.scrollTop = 0; e.currentTarget.scrollIntoView({ block: 'nearest', inline: 'nearest' }); } }, title);
    fill(tabs, groups.length > 1 ? [tab('', t.allGroups), ...groups.map((g) => tab(g.code, g.title))] : null);
    fill(all, groups.length
      ? groups.map((g) => h('section', { class: 'menu-group', 'data-group': g.code }, h('h2', null, g.title), h('div', { class: 'grid' }, byGroup.get(g.code).map(tile))))
      : empty('cup', t.menuEmpty, t.menuEmptyText));
  }

  const empty = (picture, title, text) => h('div', { class: 'empty' }, icon(picture), h('strong', null, title), h('p', null, text));

  function showMenu() {
    const query = input.value.trim();
    clear.hidden = !query;
    all.hidden = Boolean(query);
    results.hidden = !query;
    for (const tab of tabs.children) tab.setAttribute('aria-pressed', String(!query && tab.dataset.group === group));
    for (const [code, list] of badges) badges.set(code, list.filter((b) => !results.contains(b)));
    if (query) {
      const found = search(index, query);
      const shown = found.slice(0, RESULTS);
      fill(results, found.length ? h('div', { class: 'grid' }, shown.map(tile)) : h('div', { class: 'empty' }, icon('search'), h('p', null, t.searchNothing(query))),
        found.length > shown.length ? h('p', { class: 'muted' }, t.searchMore(found.length - shown.length)) : null);
      results.querySelector('.tile')?.classList.add('first');
      announce(found.length ? t.searchFound(found.length) : t.searchNothing(query));
    } else {
      fill(results);
      for (const section of all.querySelectorAll('section')) section.hidden = Boolean(group) && section.dataset.group !== group;
    }
    showBadges();
  }

  function showBadges() {
    const counts = new Map();
    for (const line of app.draft.lines) counts.set(line.item, (counts.get(line.item) ?? 0) + line.qty);
    for (const [code, list] of badges) {
      const count = counts.get(code) ?? 0;
      for (const badge of list) {
        if ((badge.dataset.count ?? '0') === String(count)) continue;
        badge.dataset.count = count;
        fill(badge, count ? [h('span', { 'aria-hidden': 'true' }, count), h('span', { class: 'sr-only' }, t.inCart(count))] : null);
      }
    }
  }

  function tapTile(e) {
    const code = e.target.closest('.tile')?.dataset.item;
    if (code) pick(items.get(code));
  }

  function searchKey(e) {
    if (e.key === '/' && !input.value) e.preventDefault();   // the shortcut, pressed when the focus is here already
    else if (e.key === 'Enter' && !e.repeat && !e.isComposing) {
      const first = results.querySelector('.tile');
      if (input.value.trim() && first) pick(items.get(first.dataset.item), true);
    } else if (e.key === 'Escape' && input.value) {
      e.preventDefault();
      input.value = '';
      showMenu();
    } else if (e.key === 'ArrowDown') {
      e.preventDefault();
      visibleTiles()[0]?.focus();
    }
  }

  const visibleTiles = () => [...scroller.querySelectorAll('.tile')].filter((n) => n.offsetParent);

  function moveInGrid(e) {
    if (!e.key.startsWith('Arrow') || !e.target.closest('.tile')) return;
    const tiles = visibleTiles();
    const at = tiles.indexOf(e.target.closest('.tile'));
    const box = (n) => n.getBoundingClientRect();
    let to;
    if (e.key === 'ArrowRight') to = tiles[at + 1];
    else if (e.key === 'ArrowLeft') to = tiles[at - 1];
    else {
      const from = box(tiles[at]);
      const down = e.key === 'ArrowDown';
      const rows = tiles.filter((n) => (down ? box(n).top > from.top + 1 : box(n).top < from.top - 1));
      if (rows.length) {
        const top = down ? Math.min(...rows.map((n) => box(n).top)) : Math.max(...rows.map((n) => box(n).top));
        to = rows.filter((n) => Math.abs(box(n).top - top) < 2).sort((a, b) => Math.abs(box(a).left - from.left) - Math.abs(box(b).left - from.left))[0];
      } else if (!down) to = input;
    }
    e.preventDefault();
    to?.focus();
  }

  /* ---------- cart ---------- */

  async function pick(item, bySearch = false) {
    const modifiers = modifiersOf(book, item);
    let chosen = { qty: 1, options: [], optionTitles: [], pay: false };
    if (modifiers.length) {
      chosen = await chooseOptions(app, { item, modifiers });
      if (!chosen) return;
    }
    const line = { row: uuid(), item: item.code, title: item.title, qty: chosen.qty, options: chosen.options, optionTitles: chosen.optionTitles };
    app.change({ lines: put(app.draft.lines, line) });
    if (bySearch) { input.value = ''; showMenu(); input.focus(); }
    showCart();
    cart.querySelector('.lines')?.lastElementChild?.scrollIntoView({ block: 'nearest' });
    if (chosen.pay) pay();
    else announce(t.added(item.title, money(app.priced().priced?.total ?? 0)));
  }

  async function edit(line) {
    const item = items.get(line.item);
    if (!item) return;
    const modifiers = modifiersOf(book, item);
    const chosen = await chooseOptions(app, { item, modifiers, line });
    if (!chosen) return;
    if (chosen.qty === 0) change(line, 0);
    else {
      app.change({ lines: put(app.draft.lines, { ...line, title: item.title, qty: chosen.qty, options: chosen.options, optionTitles: chosen.optionTitles }) });
      showCart();
    }
  }

  /** What is said when lines go away; louder when the customer of an emptied cart may have paid by a code. */
  function sayGone(was, text) {
    const coded = !app.draft.lines.length && was.coded?.length ? `. ${t.codedTitle(was.coded.map((sum) => money(sum)).join(', '))} ${t.codedText}` : '';
    const emptied = !app.draft.lines.length;
    toast(text + coded, { kind: coded ? 'bad' : undefined, action: t.undo, onaction: () => undo(was, emptied) });
  }

  /** Money that was received belongs to this cart. It goes back to the customer first, or the next one would pay less. */
  async function mayEmpty() {
    const { key, paid } = app.draft;
    if (!paid.length) return true;
    const parts = paid.map((p) => `${p.method === 'Cash' ? t.cash : t.vietqr} ${money(p.amount)}`).join(', ');
    if (!(await confirm({ title: t.clearPaidTitle(money(paidSoFar(paid))), text: t.clearPaidText(parts), yes: t.clearPaidYes, no: t.cancel, closeLabel: t.close, danger: true }))) return false;
    if (app.draft.key !== key) return false;
    app.change({ paid: [] });
    return true;
  }

  const before = () => ({ ...app.draft, buyer: app.buyer });

  async function change(line, qty) {
    const lines = setQty(app.draft.lines, line.row, qty);
    if (!lines.length && !(await mayEmpty())) return;
    const was = before();
    app.change({ lines });
    showCart();
    if (qty < 1) sayGone(was, t.lineRemoved(line.title));
    announce(t.totalIs(money(app.priced().priced?.total ?? 0)));
  }

  /** Brings back the lines, unless that cart was sold or replaced meanwhile. */
  function undo(was, emptied) {
    if (app.draft.key !== was.key) return;
    app.change({ lines: was.lines, coded: was.coded });
    if (emptied) app.buyer = was.buyer;
    showCart();
  }

  async function clearCart() {
    if (!(await mayEmpty())) return;
    const was = before();
    app.change({ lines: [] });
    showCart();
    sayGone(was, t.cartCleared);
  }

  function pay() {
    const { priced } = app.priced();
    if (!priced) {
      app.go('cart');
      return;
    }
    app.payAt = null;
    app.go('pay');
  }

  function showCart() {
    const { lines } = app.draft;
    const { priced, error } = app.priced();
    const titles = new Map((book?.promotions ?? []).map((p) => [p.name, p.title]));
    const priceOf = new Map((priced?.lines ?? []).map((l) => [l.row, l]));
    const count = pieces(lines);

    fill(cart,
      h('div', { class: 'cart-head' }, h('h1', { tabindex: '-1' }, t.cart), count ? h('span', { class: 'muted' }, t.pieces(count)) : null,
        lines.length || app.draft.paid.length ? button(t.cartClear, { kind: 'quiet', iconName: 'trash', 'data-focus': 'clear', onclick: clearCart }) : null),
      lines.length ? h('ul', { class: 'lines' }, lines.map((line) => cartLine(line, priceOf.get(line.row), titles)))
        : h('div', { class: 'empty' }, icon('receipt'), h('strong', null, t.cartEmpty), h('p', null, t.cartEmptyText)),
      h('div', { class: 'cart-foot' },
        error ? note('bad', app.message(error)) : null,
        priced?.discount ? h('div', { class: 'sum-row' }, h('span', null, t.discount), h('span', { class: 'saving' }, '−' + amount(priced.discount))) : null,
        h('div', { class: 'sum-row grand' }, h('span', null, t.total), h('strong', null, error ? '–' : money(priced?.total ?? 0))),
        app.draft.paid.length ? h('div', { class: 'sum-row' }, h('span', null, t.paidParts), h('span', null, money(paidSoFar(app.draft.paid)))) : null,
        button(t.pay, { kind: 'primary big', iconName: 'cash', 'data-focus': 'pay', 'aria-keyshortcuts': 'F9', disabled: !priced, onclick: pay })));

    const newBar = lines.length > 0 && !bar.childElementCount;
    fill(bar, lines.length ? [
      h('button', { type: 'button', class: 'bar-open', 'data-focus': 'bar-open', 'aria-label': `${t.cartOpen}: ${t.pieces(count)}, ${error ? t.syncAttention : money(priced.total)}`, onclick: () => app.go('cart') },
        h('span', null, `${t.pieces(count)} · ${t.cartOpen}`), h('strong', null, error ? t.syncAttention : money(priced.total))),
      button(t.pay, { kind: 'primary big', iconName: 'cash', 'data-focus': 'bar-pay', onclick: pay }),
    ] : null);
    if (newBar) appeared(bar);
    showBadges();
  }

  function cartLine(line, priced, titles) {
    const known = items.get(line.item);
    const options = known ? modifiersOf(book, known).flatMap((m) => m.options).map((o) => o.code) : [];
    const gone = !known || line.options.some((o) => !options.includes(o));
    return h('li', { class: gone ? 'gone' : null },
      h('button', { type: 'button', class: 'line-text', 'data-focus': 'edit-' + line.row, disabled: !known, 'aria-label': t.lineEdit([line.title, ...line.optionTitles].join(', ')), onclick: () => edit(line) },
        h('strong', null, line.title),
        line.optionTitles.length ? h('span', { class: 'muted' }, line.optionTitles.join(', ')) : null,
        priced?.discount ? h('span', { class: 'saving' }, `${titles.get(priced.promotion) ?? t.discountDefault} −${amount(priced.discount)}`) : null,
        gone ? h('span', { class: 'gone-text' }, icon('alert'), t.lineGone) : null),
      h('div', { class: 'line-price' }, priced ? amount(priced.net) : '–', priced?.discount ? h('s', null, amount(priced.net + priced.discount)) : null),
      stepper({ qty: line.qty, label: t.lineQty(line.title), less: line.qty > 1 ? t.less(line.title) : t.removeLine, more: t.more(line.title), focus: line.row, onchange: (qty) => change(line, qty) }));
  }

  /* ---------- */

  function update(next) {
    if (next) root.dataset.view = next.view;
    if (app.state.book !== book || !book) { buildMenu(); showMenu(); }
    showCart();
  }

  update();
  return {
    title: '',
    element: root,
    focus: matchMedia('(hover: hover) and (min-width: 720px)').matches ? input : null,
    update,
    back: () => app.go(''),
    shortcut(key, e) {
      e.preventDefault();
      if (key === 'F9') { if (app.draft.lines.length) pay(); } else input.focus();
    },
  };
}

function groupBy(items) {
  const groups = new Map();
  for (const item of items) groups.set(item.group, [...(groups.get(item.group) ?? []), item]);
  return groups;
}

/** Somebody else's shift is open: a manager can do everything but sell. */
function notMine(app) {
  const { t, state } = app;
  const action = (picture, label, route, kind) => button(label, { iconName: picture, kind: kind + ' big', onclick: () => app.go(route) });
  return {
    title: '',
    element: h('div', { class: 'page narrow' }, h('h1', null, t.notMineTitle(state.shift.cashier)), h('p', { class: 'muted' }, t.notMineText),
      h('div', { class: 'stack' }, state.phase === 'selling' ? action('cash', t.goClose, 'close', 'primary') : null, action('receipt', t.goReceipts, 'receipts', ''), action('send', t.goStatus, 'status', ''))),
  };
}
