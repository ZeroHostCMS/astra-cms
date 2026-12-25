// What has reached the server and what has not, and every warning in full with what to do about it.

import { differsBlock } from './screen-receipt.js';
import { button, confirm, dateTime, fill, h, icon, money, note, spinner, toast } from './ui.js';

/** How wrong the clock of the device is; a positive number of seconds is ahead. */
export const clockText = (t, seconds) => (seconds > 0 ? t.clockAhead : t.clockBehind)(Math.round(Math.abs(seconds) / 60));

/** The answers to "are these yours?". They are about the receipts that were shown, not about one that came later. */
export function answerButtons(app, ids, denied = false) {
  const { t, till } = app;
  return [
    button(denied ? t.deniedYes : t.unsignedYes, { kind: denied ? '' : 'primary', 'data-focus': denied ? 'denied-yes' : 'unsigned-yes', onclick: () => app.run('answer', async () => { await till.confirmReceipts(ids); toast(t.unsignedSent); }) }),
    denied ? null : button(t.unsignedNo, { 'data-focus': 'unsigned-no', onclick: () => app.run('answer', async () => { await till.denyReceipts(ids); toast(t.deniedText); }) }),
  ];
}

export function statusScreen(app) {
  const { t, till } = app;
  const root = h('div', { class: 'page narrow' });
  const attention = h('div', { class: 'stack' });
  let shown = '';
  const lists = new Map();   // which receipts nobody signed for -> their list

  const card = (picture, title, kind, ...content) => h('section', { class: 'card status-card ' + kind }, h('h2', null, icon(picture), title), ...content);

  const attentionCard = card('alert', t.statusAttention, 'bad', h('p', null, t.statusAttentionText), attention);
  attentionCard.hidden = true;

  function show() {
    const { online, outbox, signInNeeded, sends, book, storageSafe, user, phase } = app.state;
    const { unconfirmed, denied } = outbox;
    const sendable = outbox.waiting - (unconfirmed?.count ?? 0) - (denied?.count ?? 0);
    fill(root,
      h('h1', { tabindex: '-1' }, t.statusTitle),
      unconfirmed ? card('user', t.unsignedTitle, 'warn', h('p', null, t.unsignedNotice(unconfirmed.count, money(unconfirmed.total), user.name)), listOf(unconfirmed.ids), h('div', { class: 'answers' }, answerButtons(app, unconfirmed.ids))) : null,
      denied ? card('user', t.deniedTitle, 'warn', h('p', null, t.deniedText), listOf(denied.ids), h('div', { class: 'answers' }, answerButtons(app, denied.ids, true))) : null,
      card(online ? 'online' : 'offline', online ? t.statusOnline : t.statusOffline, online ? 'ok' : 'warn',
        online ? null : h('p', null, t.statusOfflineText),
        h('p', { role: 'status' }, sendable ? t.statusWaiting(sendable) : outbox.attention || outbox.waiting ? null : t.statusAllSent),
        !sends && phase !== 'starting' && phase !== 'signed-out' ? h('p', { class: 'hint' }, t.statusOtherTab) : null,
        sendable && !signInNeeded ? button(t.statusSendNow, { iconName: 'send', 'data-focus': 'sync', onclick: () => app.run('sync', () => till.sync()) }) : null),
      signInNeeded ? card('lock', t.statusSignIn, 'warn', h('p', null, t.statusSignInText), button(t.signIn, { kind: 'primary', 'data-focus': 'sign-in', onclick: () => app.signIn() })) : null,
      attentionCard,
      outbox.overdue ? card('alert', t.overdueTitle, 'bad', h('p', null, t.overdueText(outbox.overdue))) : null,
      outbox.others.length ? card('user', t.statusOthers, 'warn', h('p', null, t.statusOthersText), user?.manager ? h('p', null, t.statusOthersManager) : null,
        h('ul', { class: 'others' }, outbox.others.map(({ cashier, name, count }) => h('li', null, h('span', null, h('strong', null, name), h('span', { class: 'muted' }, t.statusWaiting(count))),
          user?.manager ? button(t.statusSendFor, { 'data-focus': 'for-' + cashier, disabled: !online, onclick: () => sendFor(cashier, name, count) }) : null)))) : null,
      app.state.clockAhead ? card('clock', t.statusClock, 'warn', h('p', null, clockText(t, app.state.clockAhead))) : null,
      app.state.outdated ? card('alert', t.outdatedTitle, 'warn', h('p', null, app.state.outdated === 'ready' ? t.outdatedReady : t.outdatedWaiting)) : null,
      book ? card('clock', t.statusPrices, book.old ? 'warn' : 'ok', h('p', null, t.statusPricesAt(dateTime(book.fetchedAt))), book.old ? h('p', null, t.statusPricesOld) : null) : null,
      card('storage', t.statusStorage, storageSafe ? 'ok' : 'warn', h('p', null, storageSafe ? t.statusStorageSafe : t.statusStorageUnsafe)));
    // A manager also looks after the receipts of others, which the till does not count as theirs.
    const now = outbox.attention || (user?.manager && outbox.others.length) ? JSON.stringify([outbox.attention, outbox.others]) : '';
    if (now !== shown) { shown = now; if (now) load(); else attentionCard.hidden = true; }
  }

  const link = (r) => h('button', { type: 'button', class: 'link', 'data-focus': 'open-' + r.id, onclick: () => app.go('receipt/' + encodeURIComponent(r.id)) }, h('strong', null, r.printedNumber), ` · ${dateTime(r.time)} · ${money(r.total)}`);

  function listOf(ids) {
    const name = ids.join();
    if (!lists.has(name)) {
      const list = h('ul', { class: 'troubles' }, h('li', null, spinner(t.loading)));
      lists.set(name, list);
      till.receipts({ ids, limit: ids.length }).then((found) => fill(list, found.map((r) => h('li', null, link(r), h('p', { class: 'muted' }, r.lines.map((l) => `${l.qty} × ${l.title}`).join(', '))))), (error) => fill(list, h('li', null, app.message(error))));
    }
    return lists.get(name);
  }

  async function load() {
    const mine = shown;
    if (!attention.childElementCount) fill(attention, spinner(t.loading));
    try {
      const receipts = await till.receipts({ sync: 'attention', limit: 200 });
      if (mine !== shown) return;
      attentionCard.hidden = !receipts.length;
      fill(attention, h('ul', { class: 'troubles' }, receipts.map((r) => h('li', null,
        link(r),
        r.onServer ? differsBlock(app, r) : r.error ? h('p', null, app.message(r.error)) : null,
        button(t.statusRetry, { 'data-focus': 'retry-' + r.id, onclick: () => app.run('retry-' + r.id, async () => { await till.retry(r.id); toast(t.statusRetried); shown = ''; show(); }) })))));
    } catch (error) {
      attentionCard.hidden = false;
      fill(attention, note('bad', app.message(error)), button(t.tryAgain, { onclick: load }));
    }
  }

  async function sendFor(cashier, name, count) {
    if (!(await confirm({ title: t.statusSendForTitle(name), text: t.statusSendForText(count, name), yes: t.statusSendFor, no: t.cancel, closeLabel: t.close }))) return;
    await app.run('send-for', async () => {
      const { sent, left } = await till.sendFor(cashier);
      toast(t.statusSendForDone(sent, left), { kind: left ? 'bad' : 'ok' });
    });
  }

  show();
  return { title: t.statusTitle, element: root, update: show };
}
