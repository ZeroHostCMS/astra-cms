// Money, times and identifiers in the forms that the server expects. Pure functions.

/** How many decimals a currency has: 0 for the dong, 2 for the euro. */
export function decimalsOf(currency) {
  return new Intl.NumberFormat('en', { style: 'currency', currency }).resolvedOptions().maximumFractionDigits;
}

/** An amount in the smallest unit as the server writes it: 450 cents are 4.5. */
export function toServer(amount, currency) {
  const decimals = decimalsOf(currency);
  return decimals === 0 ? amount : Number((amount / 10 ** decimals).toFixed(decimals));
}

/** An amount of the server, a number or a text that is one, in the smallest unit; nothing is 0. */
export function fromServer(amount, currency) {
  return amount === null || amount === undefined || amount === '' ? 0 : Math.round(Number(amount) * 10 ** decimalsOf(currency));
}

const clocks = new Map();

/** The wall clock in {@code zone} at the instant {@code ms}, whatever zone the device is set to. */
function wall(ms, zone) {
  if (!clocks.has(zone)) {
    clocks.set(zone, new Intl.DateTimeFormat('en-US', { timeZone: zone, calendar: 'gregory', numberingSystem: 'latn', hourCycle: 'h23',
      year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit' }));
  }
  const at = Object.fromEntries(clocks.get(zone).formatToParts(ms).map((p) => [p.type, p.value]));
  return { ...at, year: at.year.padStart(4, '0') };
}

/** `2026-12-25T10:15:30+07:00`. */
export function shopTime(ms, zone) {
  const t = wall(ms, zone);
  const text = `${t.year}-${t.month}-${t.day}T${t.hour}:${t.minute}:${t.second}`;
  const ahead = Math.round((Date.parse(text + 'Z') - Math.floor(ms / 1000) * 1000) / 60_000);
  const two = (n) => String(n).padStart(2, '0');
  return `${text}${ahead < 0 ? '-' : '+'}${two(Math.floor(Math.abs(ahead) / 60))}:${two(Math.abs(ahead) % 60)}`;
}

/** A version 7 UUID in lower case. {@code random} fills the bytes it is given. */
export function uuidV7(ms, random) {
  const bytes = random(new Uint8Array(16));
  let time = Math.min(Math.max(Math.floor(ms), 0), 2 ** 48 - 1);   // a device that lost its clock may be before 1970
  for (let i = 5; i >= 0; i--) {
    bytes[i] = time % 256;
    time = Math.floor(time / 256);
  }
  bytes[6] = 0x70 | (bytes[6] & 0x0f);
  bytes[8] = 0x80 | (bytes[8] & 0x3f);
  const hex = [...bytes].map((b) => b.toString(16).padStart(2, '0')).join('');
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
}

/** What all receipt numbers of a register on one business date start with. */
export const numberStart = (register, businessDate) => `${register}-${businessDate.replaceAll('-', '').slice(2)}-`;

export const receiptNumber = (register, businessDate, counter) => numberStart(register, businessDate) + String(counter).padStart(4, '0');

/** The counter in a receipt number that starts with {@code start}, also in that of a late sale; 0 when there is none. */
export function counterIn(number, start) {
  if (!number || !number.startsWith(start)) return 0;
  const counter = /^(\d{4,9})(-L\d*)?$/.exec(number.slice(start.length));
  return counter ? Number(counter[1]) : 0;
}

/** Freezes a value and all that is in it. */
export function frozen(value) {
  if (value === null || typeof value !== 'object' || Object.isFrozen(value)) return value;
  Object.values(value).forEach(frozen);
  return Object.freeze(value);
}
