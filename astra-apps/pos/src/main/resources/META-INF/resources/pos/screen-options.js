// Size, sugar, ice, toppings: everything a customer chooses for one item. Also used to change a line of the cart.

import { incomplete, ordered, pieceHint, toggle } from './cart.js';
import { button, dialog, fill, h, money, note, stepper } from './ui.js';

/**
 * @returns {Promise<?{qty: number, options: string[], optionTitles: string[], pay: boolean}>} null when it was closed
 *   without a choice; a quantity of 0 means that the line goes away
 */
export function chooseOptions(app, { item, modifiers, line = null }) {
  const { t } = app;
  // Options that the book no longer has are dropped here, so that an old line can be repaired.
  let chosen = ordered(modifiers, line?.options ?? []).map((o) => o.code);
  let qty = line?.qty ?? 1;

  return new Promise((resolve) => {
    let answer = null;
    const box = dialog({ title: item.title, closeLabel: t.close, wide: modifiers.length > 2, onclose: () => resolve(answer) });

    const groups = modifiers.map((modifier) => {
      const problem = h('div');
      const inputs = modifier.options.map((option) => h('input', { type: modifier.min === 1 && modifier.max === 1 ? 'radio' : 'checkbox', name: 'm-' + modifier.code, value: option.code,
        onchange: () => {
          chosen = toggle(modifier, chosen, option.code);
          fill(problem);
          show();
        } }));
      const hint = h('span', { class: 'muted' });
      const element = h('fieldset', null, h('legend', null, h('strong', null, modifier.title), ' ', hint), problem,
        h('div', { class: 'options' }, modifier.options.map((option, i) => h('label', { class: 'option' }, inputs[i], h('span', { class: 'option-mark', 'aria-hidden': 'true' }), h('span', { class: 'option-title' }, option.title),
          option.price ? h('span', { class: 'option-price' }, (option.price > 0 ? '+' : '−') + money(Math.abs(option.price))) : null))));
      return { modifier, inputs, hint, problem, element };
    });

    const quantity = h('div', { class: 'sum-row' });
    fill(box.body, groups.map((g) => g.element), quantity);

    function done(pay) {
      const missing = incomplete(modifiers, chosen);
      if (missing) {
        const group = groups.find((g) => g.modifier === missing);
        fill(group.problem, note('bad', t.chooseMissing(missing.title, missing.min)));
        group.element.scrollIntoView({ block: 'nearest' });
        group.inputs[0].focus();
        return;
      }
      const options = ordered(modifiers, chosen);
      answer = { qty, options: options.map((o) => o.code), optionTitles: options.map((o) => o.title), pay };
      box.close();
    }

    const price = h('span', { class: 'btn-price' });
    const add = button(line ? t.updateLine : t.addToCart, { kind: 'primary big', onclick: () => done(false) });
    add.append(price);
    fill(box.footer, line
      ? button(t.removeLine, { kind: 'big', iconName: 'trash', onclick: () => { answer = { qty: 0 }; box.close(); } })
      : button(t.addAndPay, { kind: 'big', onclick: () => done(true) }), add);

    function show() {
      for (const { modifier, inputs, hint } of groups) {
        const count = inputs.filter((i) => chosen.includes(i.value)).length;
        const full = modifier.max > 1 && count >= modifier.max;
        for (const input of inputs) {
          input.checked = chosen.includes(input.value);
          input.disabled = full && !input.checked;
        }
        fill(hint, full ? t.chooseFull(modifier.max) : rule(modifier));
      }
      fill(quantity, h('span', null, t.quantity), stepper({ qty, label: t.quantity, less: t.lessOne, more: t.moreOne, focus: 'option-qty', removable: false, onchange: (n) => { qty = n; show(); } }));
      fill(price, money(pieceHint(item, ordered(modifiers, chosen)) * qty));
    }

    const rule = ({ min, max }) => {
      if (min === 0) return max === 1 ? t.chooseOneOptional : t.chooseUpTo(max);
      if (min === max) return min === 1 ? t.chooseOne : t.chooseExactly(min);
      return t.chooseBetween(min, max);
    };
    show();
  });
}
