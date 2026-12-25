// What has reached the server and what has not, and every warning in full with what to do about it.

import { button, confirm, dateTime, fill, h, icon, money, note, spinner, toast } from './ui.js';

export function statusScreen(app) {
  const { t, till } = app;
  const root = h('div', { class: 'page narrow' });
  const attention = h('div', { class: 'stack' });
  let shown = -1;

  const card = (picture, title, kind, ...content) => h('section', { class: 'card status-card ' + kind }, h('h2', null, icon(picture), title), ...content);

  function show() {
    const { online, outbox, signInNeeded, sends, book, storageSafe, user, phase } = app.state;
    fill(root,
      h('h1', { tabindex: '-1' }, t.statusTitle),
      card(online ? 'online' : 'offline', online ? t.statusOnline : t.statusOffline, online ? 'ok' : 'warn',
        online ? null : h('p', null, t.statusOfflineText),
        h('p', { role: 'status' }, outbox.waiting ? t.statusWaiting(outbox.waiting) : outbox.attention ? null : t.statusAllSent),
        !sends && phase !== 'starting' && phase !== 'signed-out' ? h('p', { class: 'hint' }, t.statusOtherTab) : null,
        outbox.waiting && !signInNeeded ? button(t.statusSendNow, { iconName: 'send', 'data-focus': 'sync', onclick: () => app.run('sync', () => till.sync()) }) : null),
      signInNeeded ? card('lock', t.statusSignIn, 'warn', h('p', null, t.statusSignInText), button(t.signIn, { kind: 'primary', 'data-focus': 'sign-in', onclick: () => app.signIn() })) : null,
      outbox.attention ? card('alert', t.statusAttention, 'bad', h('p', null, t.statusAttentionText), attention) : null,
      outbox.others.length ? card('user', t.statusOthers, 'warn', h('p', null, t.statusOthersText), user?.manager ? h('p', null, t.statusOthersManager) : null,
        h('ul', { class: 'others' }, outbox.others.map(({ cashier, name, count }) => h('li', null, h('span', null, h('strong', null, name), h('span', { class: 'muted' }, t.statusWaiting(count))),
          user?.manager ? button(t.statusSendFor, { 'data-focus': 'for-' + cashier, disabled: !online, onclick: () => sendFor(cashier, name, count) }) : null)))) : null,
      book ? card('clock', t.statusPrices, book.old ? 'warn' : 'ok', h('p', null, t.statusPricesAt(dateTime(book.fetchedAt))), book.old ? h('p', null, t.statusPricesOld) : null) : null,
      card('storage', t.statusStorage, storageSafe ? 'ok' : 'warn', h('p', null, storageSafe ? t.statusStorageSafe : t.statusStorageUnsafe)));
    if (outbox.attention !== shown) { shown = outbox.attention; if (shown) load(); }
  }

  async function load() {
    if (!attention.childElementCount) fill(attention, spinner(t.loading));
    try {
      const receipts = await till.receipts({ sync: 'attention', limit: 200 });
      fill(attention, h('ul', { class: 'troubles' }, receipts.map((r) => h('li', null,
        h('button', { type: 'button', class: 'link', 'data-focus': 'open-' + r.id, onclick: () => app.go('receipt/' + encodeURIComponent(r.id)) }, h('strong', null, r.printedNumber), ` · ${dateTime(r.time)} · ${money(r.total)}`),
        r.error ? h('p', null, app.message(r.error)) : null,
        button(t.statusRetry, { 'data-focus': 'retry-' + r.id, onclick: () => app.run('retry-' + r.id, async () => { await till.retry(r.id); toast(t.statusRetried); shown = -1; show(); }) })))));
    } catch (error) {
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
