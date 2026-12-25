import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { MAX_LINES, MAX_QUANTITY, price, PriceBookError } from '../../main/resources/META-INF/resources/pos/pricing.js';

const { books, cases } = JSON.parse(readFileSync(new URL('../../main/resources/META-INF/astra/pos/pos-pricing-cases.json', import.meta.url), 'utf8'));
const cart = (...lines) => ({ store: 'S1', at: '2026-12-25T10:00:00', lines: lines.map((line, i) => ({ row: `r${i}`, qty: 1, options: [], ...line })) });
const refusal = (book, wanted) => {
  try {
    price(book, wanted);
  } catch (e) {
    assert.ok(e instanceof PriceBookError, String(e.stack));
    assert.equal(e.message, e.code);
    return { code: e.code, params: e.params };
  }
  return assert.fail('not refused');
};

for (const c of cases) {
  test(`shared case: ${c.name}`, () => {
    const book = { ...books[c.book], version: 'test', promotions: c.promotions };
    const before = JSON.stringify([book, c.cart]);
    if (c.refused) assert.equal(refusal(book, c.cart).code, c.refused);
    else assert.deepEqual(price(book, c.cart), c.expected);
    assert.equal(JSON.stringify([book, c.cart]), before, 'book and cart are not changed');
  });
}

test('the shared cases were read', () => assert.ok(cases.length > 100, `${cases.length} cases`));

test('a refusal says what the message needs', () => {
  const cafe = { ...books.cafe, version: 'abc' };
  assert.deepEqual(refusal({ version: 'abc', rules: 2 }, cart({ item: 'LATTE' })), { code: 'pos.price-book.rules-unknown', params: { version: 'abc', rules: 2 } });
  assert.deepEqual(refusal({ version: 'abc' }, cart()), { code: 'pos.price-book.rules-unknown', params: { version: 'abc', rules: 0 } });
  assert.deepEqual(refusal(cafe, cart(...Array(MAX_LINES + 1).fill({ item: 'LATTE' }))), { code: 'pos.cart.lines-too-many', params: { max: 200 } });
  for (const qty of [0, MAX_QUANTITY + 1, 1.5, '2', NaN]) {
    assert.deepEqual(refusal(cafe, cart({ item: 'LATTE', qty })), { code: 'pos.cart.quantity-invalid', params: { item: 'LATTE', value: qty, max: 10000 } });
  }
  assert.deepEqual(refusal(cafe, cart({ item: 'MATCHA' })), { code: 'pos.cart.options-too-few', params: { item: 'MATCHA', group: 'SUGAR', min: 1 } });
  assert.deepEqual(refusal(cafe, cart({ item: 'LATTE', options: ['SIZE:S', 'SIZE:L'] })), { code: 'pos.cart.options-too-many', params: { item: 'LATTE', group: 'SIZE', max: 1 } });
});

test('a promotion runs by the clock of the shop, whatever zone the device is in', () => {
  const zone = process.env.TZ;
  const book = { ...books.cafe, promotions: [{ name: 'N', priority: 0, kind: 'PercentOff', percent: '10', days: [5], from: '22:00', until: '02:00', first: '2026-12-25', last: '2026-12-25' }] };
  const at = (time) => price(book, { ...cart({ item: 'LATTE' }), at: time }).discount;
  try {
    for (const tz of ['Asia/Ho_Chi_Minh', 'America/Los_Angeles', 'Pacific/Kiritimati', 'UTC']) {
      process.env.TZ = tz;
      assert.deepEqual(['2026-12-25T01:59:59', '2026-12-25T21:59:59', '2026-12-25T22:00:00', '2026-12-26T01:59:59', '2026-12-26T02:00:00'].map(at), [0, 0, 4500, 4500, 0], tz);
    }
  } finally {
    if (zone === undefined) delete process.env.TZ;
    else process.env.TZ = zone;
  }
  for (const wrong of ['2026-12-25T10:00:00Z', '2026-12-25T10:00:00+07:00', new Date(0)]) assert.throws(() => at(wrong), TypeError);
});

test('the largest receipt is priced between two taps', () => {
  const combo = (i) => ({ name: `C${i}`, priority: 0, kind: 'Combo', amount: 50000 + i, combo: [{ group: 'COFFEE', qty: 1 }, { group: 'BAKERY', qty: 1 }] });
  const book = { ...books.cafe, promotions: Array.from({ length: 50 }, (_, i) => combo(i)) };
  const lines = Array.from({ length: MAX_LINES }, (_, i) => ({ item: i % 2 ? 'CAKE' : 'LATTE' }));
  const start = performance.now();
  assert.equal(price(book, cart(...lines)).total, 100 * 50000);
  assert.ok(performance.now() - start < 1000);   // a few milliseconds; far more only when it grows with the square of something
});
