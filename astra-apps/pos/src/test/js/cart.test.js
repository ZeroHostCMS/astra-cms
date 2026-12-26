import assert from 'node:assert/strict';
import { test } from 'node:test';
import * as cart from '../../main/resources/META-INF/resources/pos/cart.js';
import { fakeBook } from './fake-menu.js';

const book = fakeBook();
const item = (code) => book.items.find((i) => i.code === code);
const line = (row, code, options = [], qty = 1) => ({ row, item: code, qty, options, title: code, optionTitles: [] });

test('search finds a title with and without accents, also in decomposed form', () => {
  const index = cart.searchIndex(book.items);
  for (const query of ['trà đào', 'tra dao', 'TRA DAO', 'trà đào'.normalize('NFD'), 'dao tra']) {
    assert.equal(cart.search(index, query)[0].code, 'TRA-DAO', query);
  }
  assert.deepEqual(cart.search(index, 'phở'), []);
  assert.deepEqual(cart.search(index, '  '), []);
});

test('search puts what starts with the query first, and what has the typed accents before the rest', () => {
  const index = cart.searchIndex([{ code: 'A', title: 'Trá B' }, { code: 'B', title: 'Bánh trà' }, { code: 'C', title: 'Trà C' }]);
  assert.deepEqual(cart.search(index, 'trà').map((i) => i.code), ['C', 'A', 'B']);
});

test('a group with a maximum of one replaces the choice, a larger one stops at its maximum', () => {
  const [size, , , topping] = book.modifiers;
  assert.deepEqual(cart.toggle(size, ['SIZE:S', 'SUGAR:70'], 'SIZE:L'), ['SUGAR:70', 'SIZE:L']);
  const two = ['TOPPING:PEARL', 'TOPPING:JELLY'];
  assert.deepEqual(cart.toggle(topping, two, 'TOPPING:PEACH'), two);
  assert.deepEqual(cart.toggle(topping, two, 'TOPPING:PEARL'), ['TOPPING:JELLY']);
});

test('a line is complete once every group has its minimum', () => {
  const groups = cart.modifiersOf(book, item('TRA-DAO'));
  assert.deepEqual(groups.map((g) => g.code), ['SIZE', 'SUGAR', 'TOPPING']);
  assert.equal(cart.incomplete(groups, ['SIZE:S']).code, 'SUGAR');
  assert.equal(cart.incomplete(groups, ['SIZE:S', 'SUGAR:0']), null);
});

test('equal lines become one, whatever the order of their options', () => {
  const lines = cart.put([line('a', 'LATTE', ['SIZE:S', 'TEMP:HOT'])], line('b', 'LATTE', ['TEMP:HOT', 'SIZE:S'], 2));
  assert.deepEqual(lines.map((l) => [l.row, l.qty]), [['a', 3]]);
  assert.equal(cart.put(lines, line('c', 'LATTE', ['SIZE:L', 'TEMP:HOT'])).length, 2);
});

test('an edited line keeps its row, and joins another line that it now equals', () => {
  const lines = [line('a', 'COCA'), line('b', 'SODA', [], 2)];
  assert.deepEqual(cart.put(lines, line('b', 'SODA', [], 5)).map((l) => l.qty), [1, 5]);
  assert.deepEqual(cart.put(lines, line('b', 'COCA', [], 2)).map((l) => [l.row, l.qty]), [['a', 3]]);
});

test('a quantity stays within what a receipt may hold, and below one the line goes', () => {
  assert.equal(cart.setQty([line('a', 'COCA')], 'a', 99_999)[0].qty, 10_000);
  assert.deepEqual(cart.setQty([line('a', 'COCA')], 'a', 0), []);
});

test('quick amounts are above what is due, rising and never repeated', () => {
  assert.deepEqual(cart.quickAmounts(45_000), [50_000, 60_000, 100_000, 200_000, 500_000]);
  assert.deepEqual(cart.quickAmounts(130_300), [140_000, 150_000, 200_000, 500_000]);
  assert.deepEqual(cart.quickAmounts(100_000), [200_000, 500_000]);
  assert.deepEqual(cart.quickAmounts(0), []);
  assert.deepEqual(cart.quickAmounts(450, 'USD', 2), [500, 1000, 2000, 5000, 10000]);
});

test('VAT is added up for each rate, and a line without one shows none', () => {
  assert.deepEqual(cart.taxByRate([{ taxRate: '10', tax: 5 }, { taxRate: '8', tax: 1 }, { taxRate: '8', tax: 2 }, { taxRate: null, tax: 0 }]), [{ rate: '8', tax: 3 }, { rate: '10', tax: 5 }]);
});

test('tax codes and mail addresses', () => {
  for (const good of ['0312345678', '0312345678-001', '0312345678001', '079123456789', '031 234 5678']) assert.ok(cart.taxCodeLooksRight(good), good);
  for (const bad of ['12345', '03123456789', '0312345678-1', 'abc']) assert.ok(!cart.taxCodeLooksRight(bad), bad);
  for (const company of ['0312345678', '031 234 5678', '0312345678-001', '0312345678001']) assert.ok(cart.taxCodeNeedsName(company), company);
  for (const other of ['079123456789', '079 123 456 789', '', '12345']) assert.ok(!cart.taxCodeNeedsName(other), other);
  assert.ok(cart.emailLooksRight('a@b.vn'));
  assert.ok(!cart.emailLooksRight('a@b'));
});

test('only an issued invoice is a real one, whatever number another has', () => {
  const invoice = (status, number = '00000123') => ({ invoice: { status, number, lookup: 'X7K2M9QA' } });
  assert.deepEqual(cart.realInvoice(invoice('Issued')), { number: '00000123', lookup: 'X7K2M9QA' });
  for (const status of ['Issued (test)', 'Pending', 'Pending (no provider)', 'Issuing', 'Refused', 'Unclear', 'a later one', undefined]) assert.equal(cart.realInvoice(invoice(status)), null, status);
  for (const none of [invoice('Issued', null), { invoice: null }, {}]) assert.equal(cart.realInvoice(none), null);
  assert.deepEqual([invoice('Issued (test)'), invoice('Issued'), { invoice: null }].map(cart.isTestInvoice), [true, false, false]);
});
