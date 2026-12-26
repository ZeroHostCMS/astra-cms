import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import test from 'node:test';
import { clockOffset } from '../../main/resources/META-INF/resources/pos/api.js';
import { backoff } from '../../main/resources/META-INF/resources/pos/outbox.js';
import { TEXTS, text } from '../../main/resources/META-INF/resources/pos/till-texts.js';
import { counterIn, fromServer, receiptNumber, shopTime, toServer, uuidV7 } from '../../main/resources/META-INF/resources/pos/values.js';

const RESOURCES = new URL('../../main/resources/META-INF/', import.meta.url);
const random = (bytes) => bytes.fill(255);

test('money goes to the server in units of the currency and comes back whole', () => {
  assert.deepEqual([toServer(55_000, 'VND'), toServer(450, 'EUR'), toServer(1, 'EUR')], [55_000, 4.5, 0.01]);
  assert.deepEqual([fromServer('55000.0', 'VND'), fromServer(4.35, 'EUR'), fromServer(null, 'EUR')], [55_000, 435, 0]);
  for (let cents = 0; cents < 100_000; cents += 7) assert.equal(fromServer(toServer(cents, 'USD'), 'USD'), cents);
});

test('times are those of the shop, whatever zone the device is in', () => {
  const ms = Date.parse('2026-12-25T17:30:15.900Z');
  assert.equal(shopTime(ms, 'Asia/Ho_Chi_Minh'), '2026-12-26T00:30:15+07:00');
  assert.equal(shopTime(ms, 'America/New_York'), '2026-12-25T12:30:15-05:00');
  assert.equal(shopTime(ms, 'Asia/Kathmandu'), '2026-12-25T23:15:15+05:45');
  assert.equal(shopTime(ms, 'UTC'), '2026-12-25T17:30:15+00:00');
  assert.equal(Date.parse(shopTime(0, 'Asia/Ho_Chi_Minh')), 0, 'a device without a clock');
  assert.equal(shopTime(Date.parse('2026-12-25T17:00:00Z'), 'Asia/Ho_Chi_Minh'), '2026-12-26T00:00:00+07:00', 'midnight is 00, not 24');
});

test('receipts are named by a version 7 UUID that the server accepts, also with a clock before 1970', () => {
  for (const ms of [Date.parse('2026-12-25T10:00:00Z'), -5, 1.5, 2 ** 60]) {
    assert.match(uuidV7(ms, random), /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
  }
  assert.equal(uuidV7(0x0123456789ab, random).slice(0, 13), '01234567-89ab');
});

test('receipt numbers', () => {
  assert.equal(receiptNumber('K1', '2026-12-31', 42), 'K1-261231-0042');
  assert.equal(receiptNumber('K1', '2026-12-31', 12_345), 'K1-261231-12345');
  assert.deepEqual(['K1-261231-0042', 'K1-261231-0042-L2', 'K2-261231-0042', null].map((n) => counterIn(n, 'K1-261231-')), [42, 42, 0, 0]);
});

test('the clock is measured with fast answers only', () => {
  const server = 'Fri, 25 Dec 2026 10:00:00 GMT';
  const at = Date.parse(server);
  assert.equal(clockOffset(server, at + 400, at + 600), 0);
  assert.equal(clockOffset(server, at + 600_000, at + 600_200), 600);
  assert.equal(clockOffset(server, at - 60_000, at - 59_800), -60);
  assert.equal(clockOffset(server, at, at + 20_000), undefined);
  assert.equal(clockOffset(null, at, at), undefined);
});

test('pauses grow up to five minutes', () => {
  const pauses = [1, 2, 3, 8, 100].map((n) => backoff(n, () => 1));
  assert.deepEqual(pauses, [2_000, 4_000, 8_000, 256_000, 300_000]);
});

test('what the till says without a connection is what the server would say', () => {
  for (const [language, file] of [['en', 'messages.properties'], ['vi', 'messages_vi.properties']]) {
    const sentences = Object.fromEntries(readFileSync(new URL(`astra/i18n/${file}`, RESOURCES), 'utf8').split('\n').filter((l) => /^pos\./.test(l)).map((l) => [l.slice(0, l.indexOf('=')), l.slice(l.indexOf('=') + 1)]));
    for (const [code, sentence] of Object.entries(TEXTS[language])) if (code.startsWith('pos.')) assert.equal(sentence, sentences[code], code);
  }
  assert.deepEqual(Object.keys(TEXTS.vi).sort(), Object.keys(TEXTS.en).sort());
  assert.equal(text('en', 'pos.payment.total-differs', { field: 'payments', paid: 1, total: 2 }), "field 'payments': the payments come to 1 and the total is 2");
});

test('the till writes nothing to the console: a receipt says who bought what', () => {
  const folder = new URL('resources/pos/', RESOURCES);
  for (const file of readdirSync(folder).filter((f) => f.endsWith('.js'))) assert.doesNotMatch(readFileSync(new URL(file, folder), 'utf8'), /\bconsole\./, file);
});
