import assert from 'node:assert/strict';
import { test } from 'node:test';
import { crc16, vietQr } from '../../main/resources/META-INF/resources/pos/vietqr.js';

// Printed in the NAPAS specification, version 1.5.2, sections 6.3.1 to 6.3.4. In the first one the length before the account
// says 12 although 13 characters follow; its CRC was made with that mistake.
const PUBLISHED = {
  accountStatic: '00020101021138570010A00000072701270006970403011200110123456780208QRIBFTTA53037045802VN6304F4E5',
  cardStatic: '00020101021138600010A00000072701300006970403011697040311012345670208QRIBFTTC53037045802VN63044F52',
  accountDynamic: '00020101021238570010A00000072701270006970403011300110123456780208QRIBFTTA530370454061800005802VN62340107NPS68690819thanh toan don hang63042E2E',
  cardDynamic: '00020101021238600010A00000072701300006970403011697040311012345670208QRIBFTTC530370454061800005802VN62340107NPS68690819thanh toan don hang6304A203',
};

/** Text into objects, by the rule of the format alone. */
function parse(text) {
  const out = {};
  while (text) {
    const length = Number(text.slice(2, 4));
    assert.ok(text.length >= 4 + length, text);
    out[text.slice(0, 2)] = text.slice(4, 4 + length);
    text = text.slice(4 + length);
  }
  return out;
}

test('the checksum is that of the published examples', () => {
  for (const text of Object.values(PUBLISHED)) assert.equal(crc16(text.slice(0, -4)), text.slice(-4));
  assert.equal(crc16('123456789'), '29B1');   // the usual check value of this CRC
});

test('a transfer is written like the published example', () => {
  const text = vietQr({ bin: '970403', account: '0011012345678', amount: 180000, note: 'thanh toan don hang' });
  const example = parse(PUBLISHED.accountDynamic);
  // The example also carries a bill number (01), which a transfer does not need.
  assert.deepEqual(parse(example['62']), { '01': 'NPS6869', '08': 'thanh toan don hang' });
  assert.deepEqual(parse(text), { ...example, 62: '0819thanh toan don hang', 63: crc16(text.slice(0, -4)) });
  assert.equal(text.slice(0, text.indexOf('5802VN')), PUBLISHED.accountDynamic.slice(0, PUBLISHED.accountDynamic.indexOf('5802VN')));
});

test('the longest receipt number and account fit', () => {
  const text = vietQr({ bin: '970436', account: '1234567890123456789', amount: 9999999999999, note: 'ABCDEFGH-261231-123456789' });
  const root = parse(text);
  assert.equal(parse(root['62'])['08'], 'ABCDEFGH-261231-123456789');
  assert.deepEqual(parse(parse(root['38'])['01']), { '00': '970436', '01': '1234567890123456789' });
  assert.equal(root['54'], '9999999999999');
});

test('what does not fit the format is refused', () => {
  const good = { bin: '970403', account: '0011012345678', amount: 1, note: 'K1-261231-0042' };
  assert.doesNotThrow(() => vietQr(good));
  const wrong = { bin: ['97040', '9704031', 'ABCDEF', undefined], account: ['', '1'.repeat(20), '12 34', '12\n', null], amount: [0, -1, 1.5, 1e13, NaN, '1000'], note: ['', 'x'.repeat(26), 'thanh toán', 'a\nb', undefined] };
  for (const [field, values] of Object.entries(wrong)) {
    for (const value of values) assert.throws(() => vietQr({ ...good, [field]: value }), RangeError, `${field} ${value}`);
  }
});
