// The text of a VietQR code for one bank transfer. Banking apps read it and fill in the receiver, the amount and the note.
//
// Format: NAPAS, "Technical Specifications on NAPAS QR Switching, Part IV: QR Code Format", version 1.5.2, sections 5 and
// 6.3.3 (https://vietqr.net/portal-service/download/documents/QR_Format_T&C_v1.5.2_EN_102022.pdf). It is a profile of the
// EMVCo "QR Code Specification for Payment Systems, Merchant-Presented Mode", version 1.1, section 4.7.3 for the CRC.
// The text is a row of objects: two digits of ID, two digits of length, then the value.

const NAPAS = 'A000000727';
const TRANSFER_TO_ACCOUNT = 'QRIBFTTA';
const DONG = '704';

/** The longest note that the format has room for. A printed receipt number has 25 characters at most. */
export const MAX_NOTE = 25;

/**
 * @param {{bin: string, account: string, amount: number, note: string}} transfer
 *   bin: the six digits of the receiving bank; amount: whole dong; note: plain ASCII, up to {@link MAX_NOTE} characters
 * @returns {string}
 * @throws {RangeError} when a value does not fit the format: a code with a wrong receiver or amount must never be shown
 */
export function vietQr({ bin, account, amount, note }) {
  check(matches(bin, /^[0-9]{6}$/), 'bin', bin);
  check(matches(account, /^[0-9A-Za-z]{1,19}$/), 'account', account);
  check(Number.isInteger(amount) && amount > 0 && amount < 1e13, 'amount', amount);
  check(matches(note, /^[\x20-\x7e]+$/) && note.length <= MAX_NOTE, 'note', note);
  const text = object('00', '01')
    + object('01', '12')   // a code for one payment
    + object('38', object('00', NAPAS) + object('01', object('00', bin) + object('01', account)) + object('02', TRANSFER_TO_ACCOUNT))
    + object('53', DONG)
    + object('54', String(amount))
    + object('58', 'VN')
    + object('62', object('08', note))
    + '6304';   // the CRC covers its own ID and length
  return text + crc16(text);
}

/** The checksum of ISO/IEC 13239 as EMVCo uses it: polynomial 1021, initial value FFFF, four capital hexadecimal digits. */
export function crc16(text) {
  let crc = 0xffff;
  for (const byte of new TextEncoder().encode(text)) {
    crc ^= byte << 8;
    for (let bit = 0; bit < 8; bit++) crc = (crc & 0x8000 ? crc << 1 ^ 0x1021 : crc << 1) & 0xffff;
  }
  return crc.toString(16).toUpperCase().padStart(4, '0');
}

function object(id, value) { return id + String(value.length).padStart(2, '0') + value; }

/** Only for texts: a regular expression would read a missing value as the word `undefined`. */
function matches(value, form) { return typeof value === 'string' && form.test(value); }

function check(fits, field, value) {
  if (!fits) throw new RangeError(`VietQR: ${field} does not fit the format: ${value}`);
}
