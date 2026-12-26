// Everything before the first sale: starting, signing in, choosing the business and the register, opening the shift.

import { button, confirm, fill, h, icon, moneyField, note, spinner } from './ui.js';

const page = (...content) => h('div', { class: 'page narrow' }, ...content);

export function startingScreen({ t }) {
  const slow = h('p', { class: 'muted', role: 'status' });
  const timer = setTimeout(() => fill(slow, t.startingSlow), 8000);
  return {
    element: h('div', { class: 'center' }, h('img', { src: 'icon.svg', alt: '', width: 72, height: 72 }), spinner(t.starting), slow),
    leave: () => clearTimeout(timer),
  };
}

/** The browser withholds what signing in needs, so nothing here leads to it. Shown before there is a till. */
export function insecureScreen({ t }, otherLanguage) {
  return h('div', { class: 'center' }, icon('alert'), h('h1', { tabindex: -1 }, t.insecureTitle), h('p', null, t.insecureText),
    h('p', null, t.insecureAsk, ' ', h('strong', { class: 'address' }, location.origin)),
    button(t.otherLanguage, { iconName: 'language', 'data-focus': 'language', onclick: otherLanguage }));
}

export function signInScreen(app) {
  const { t, state } = app;
  const unsent = state.outbox.waiting + state.outbox.others.reduce((sum, o) => sum + o.count, 0);
  const signIn = button(t.signIn, { kind: 'primary big', iconName: 'user', onclick: () => app.signIn() });
  return {
    title: t.signIn,
    focus: signIn,
    element: h('div', { class: 'center' }, h('img', { src: 'icon.svg', alt: '', width: 72, height: 72 }), h('h1', null, t.signInTitle), h('p', { class: 'muted' }, t.signInText),
      signIn, h('p', { class: 'hint' }, t.signInOther), h('p', { class: 'hint' }, t.signInTabs), unsent ? note('info', t.unsentKept(unsent)) : null),
  };
}

/** Right after signing in: on a shared device the sign-in page may still have named the last person. */
export function whoScreen(app) {
  const { t, state } = app;
  const yes = button(t.whoYes, { kind: 'primary big', iconName: 'check', 'data-focus': 'me-yes', onclick: () => app.itIsMe() });
  return {
    title: t.whoTitle,
    focus: yes,
    element: h('div', { class: 'center who' }, icon('user'), h('p', null, t.whoTitle), h('h1', null, state.user.name), h('p', { class: 'muted' }, t.whoText), yes,
      button(t.whoNo, { kind: 'big', 'data-focus': 'me-no', onclick: () => app.run('sign-out', () => app.till.signOut()) })),
  };
}

export function tenantScreen(app) {
  const { t, state } = app;
  const error = h('div');
  const choose = (tenant) => app.run('tenant', async () => {
    if (tenant !== state.user.tenant) await app.till.chooseTenant(tenant);
    app.go('');
  }, (text) => fill(error, note('bad', text)));
  return {
    title: t.chooseTenant,
    element: page(h('h1', null, t.chooseTenant), h('p', { class: 'muted' }, t.chooseTenantText), error,
      h('div', { class: 'choices' }, state.user.tenants.map((tenant) => h('button', { type: 'button', class: 'choice', 'aria-current': tenant === state.user.tenant ? 'true' : null, onclick: () => choose(tenant) },
        icon('store'), h('strong', null, tenant), tenant === state.user.tenant ? icon('check') : null)))),
  };
}

export function registersScreen(app) {
  const { t } = app;
  const list = h('div', { class: 'stack' }, spinner(t.loading));
  const error = h('div');

  const bind = async (register) => {
    if (register.boundHere) return app.go('');
    if (register.bound && !(await confirm({ title: t.registerMoveTitle(register.title), text: t.registerMoveText, yes: t.registerMove, no: t.cancel, closeLabel: t.close }))) return undefined;
    return app.run('bind', async () => { await app.till.bindRegister(register.name); app.go(''); }, (text, e) => {
      // Refused because of receipts that are still here: the way on is where they are sent.
      fill(error, note('bad', text, ' ', e?.code === 'till.register-has-receipts' ? button(t.goStatus, { 'data-focus': 'go-status', onclick: () => app.go('status') }) : null));
      error.scrollIntoView({ block: 'nearest' });
    });
  };

  const load = () => app.run('registers', async () => {
    fill(list, spinner(t.loading));
    const registers = await app.till.registers();
    const manager = app.state.user?.manager;
    if (!registers.length) return fill(list, note('info', t.registerNone), button(t.tryAgain, { onclick: load }));
    return fill(list, manager ? null : note('warn', t.registerManagerOnly),
      h('div', { class: 'choices' }, registers.map((r) => h('button', { type: 'button', class: 'choice', disabled: !manager && !r.boundHere, onclick: () => bind(r) },
        icon('store'), h('span', null, h('strong', null, r.title), h('small', null, r.store)),
        h('span', { class: 'tag' + (r.boundHere ? ' ok' : r.bound ? ' warn' : '') }, r.boundHere ? t.registerHere : r.bound ? t.registerElsewhere : t.registerFree)))));
  }, (text) => fill(list, note('bad', text), button(t.tryAgain, { onclick: load })));

  load();
  return { title: t.registerTitle, element: page(h('h1', null, t.registerTitle), h('p', { class: 'muted' }, t.registerText), error, list) };
}

export function openScreen(app) {
  const { t } = app;
  const error = h('div');
  const offline = h('div');
  const field = moneyField({ id: 'opening-cash', label: t.openingCash, onchange: () => fill(error), onenter: () => open() });
  const submit = button(t.openShift, { kind: 'primary big', onclick: () => open() });
  const open = () => {
    if (field.value === null) {
      fill(error, note('bad', t.openingCashMissing));
      field.input.focus();
      return undefined;
    }
    submit.disabled = true;
    return app.run('open', async () => { await app.till.openShift({ openingCash: field.value }); app.go('', { replace: true }); }, (text) => fill(error, note('bad', text)))
      .finally(() => update());
  };
  const update = () => {
    submit.disabled = !app.state.online;
    fill(offline, app.state.online ? null : note('warn', t.openNeedsNetwork));
  };
  update();
  return {
    title: t.openTitle,
    update,
    element: page(h('h1', null, t.openTitle), h('p', { class: 'muted' }, t.openText), field.element, error, offline, submit),
  };
}
