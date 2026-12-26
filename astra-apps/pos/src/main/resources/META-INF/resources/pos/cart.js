// What the screen knows about a cart without a browser: finding items, choosing options, quick amounts of cash. Prices
// come from the till, never from here.

/** Without accents and in lower case, so that `tra dao` finds `Trà đào`. */
export function plain(text) {
  return String(text).normalize('NFD').replace(/\p{M}/gu, '').replace(/[đĐ]/g, 'd').toLowerCase().trim();
}

const accented = (text) => String(text).normalize('NFC').toLowerCase().trim();

/** Prepared once for each price book, so that a key press only compares short texts. */
export function searchIndex(items) {
  return items.map((item, order) => ({ item, order, plain: plain(item.title), accented: accented(item.title), code: plain(item.code) }));
}

/**
 * Items that contain every word of the query, the likeliest first: the title starts with it, then a word starts with it,
 * then the rest. What matches with its accents goes before what matches only without them.
 */
export function search(index, query) {
  const words = plain(query).split(/\s+/).filter(Boolean);
  if (!words.length) return [];
  const whole = words.join(' ');
  const typed = accented(query).replace(/\s+/g, ' ');
  const found = [];
  for (const entry of index) {
    if (!words.every((word) => entry.plain.includes(word) || entry.code.includes(word))) continue;
    let rank = 6;
    if (entry.plain.startsWith(whole) || entry.code === whole) rank = 0;
    else if (words.every((word) => (' ' + entry.plain).includes(' ' + word))) rank = 2;
    else if (entry.plain.includes(whole)) rank = 4;
    if (!entry.accented.includes(typed)) rank += 1;
    found.push({ entry, rank });
  }
  return found.sort((a, b) => a.rank - b.rank || a.entry.order - b.entry.order).map((f) => f.entry.item);
}

/** The modifier groups that a customer may choose from for this item, in the order of the book. */
export function modifiersOf(book, item) {
  return (book.modifiers ?? []).filter((m) => m.items?.includes(item.code) || m.groups?.includes(item.group));
}

/** The options after one of them was tapped: with a maximum of one the new choice replaces the old one. */
export function toggle(modifier, chosen, option) {
  if (chosen.includes(option)) return chosen.filter((o) => o !== option);
  const own = modifier.options.map((o) => o.code);
  if (modifier.max === 1) return [...chosen.filter((o) => !own.includes(o)), option];
  return chosen.filter((o) => own.includes(o)).length >= modifier.max ? chosen : [...chosen, option];
}

/** The first group with too few choices, or null when the line can be sold. */
export function incomplete(modifiers, chosen) {
  return modifiers.find((m) => m.options.filter((o) => chosen.includes(o.code)).length < m.min) ?? null;
}

/** In the order of the book and not of the taps, so that the same drink is always the same line. */
export function ordered(modifiers, chosen) {
  return modifiers.flatMap((m) => m.options).filter((o) => chosen.includes(o.code));
}

/** One piece with its options, before promotions; only a hint while choosing. */
export const pieceHint = (item, options) => Math.max(0, options.reduce((sum, o) => sum + o.price, item.price));

const same = (a, b) => a.item === b.item && a.options.length === b.options.length && a.options.every((o) => b.options.includes(o));

/** Puts a line into the cart. Equal lines become one, because a promotion can treat one line of three and three of one differently. */
export function put(lines, line, max = 10_000) {
  const twin = lines.find((l) => l.row !== line.row && same(l, line));
  if (twin) {
    return lines.filter((l) => l.row !== line.row).map((l) => (l === twin ? { ...l, qty: Math.min(max, l.qty + line.qty) } : l));
  }
  return lines.some((l) => l.row === line.row) ? lines.map((l) => (l.row === line.row ? line : l)) : [...lines, line];
}

/** Changes the quantity of a line; below one it goes. */
export function setQty(lines, row, qty, max = 10_000) {
  return qty < 1 ? lines.filter((l) => l.row !== row) : lines.map((l) => (l.row === row ? { ...l, qty: Math.min(max, qty) } : l));
}

export const pieces = (lines) => lines.reduce((sum, l) => sum + l.qty, 0);

/** What `sell` and `price` take: nothing of what only the screen needs. */
export const bare = (lines) => lines.map(({ row, item, qty, options }) => ({ row, item, qty, options }));

const NOTES = { VND: [10_000, 20_000, 50_000, 100_000, 200_000, 500_000] };

/** What a customer probably hands over for an amount: the next round sums that its bank notes can make. */
export function quickAmounts(due, currency = 'VND', digits = 0) {
  const notes = NOTES[currency] ?? [1, 5, 10, 20, 50, 100].map((n) => n * 10 ** digits);
  const sums = new Set(notes.map((note) => Math.ceil(due / note) * note));
  sums.delete(due);
  sums.delete(0);
  return [...sums].sort((a, b) => a - b).slice(0, 5);
}

export const paidSoFar = (payments) => payments.reduce((sum, p) => sum + p.amount, 0);

/** The last part of a printed number, which is what the bar calls out. */
export const callNumber = (printedNumber) => String(printedNumber).split('-').at(-1);

/** 10 digits for a company, with 3 more for a branch, or 12 for a person. */
export const taxCodeLooksRight = (code) => /^(\d{10}(-?\d{3})?|\d{12})$/.test(code.replace(/\s/g, ''));

/** The tax code of a company, or of a branch of one: no invoice can be made for it without a name. A person's code needs none. */
export const taxCodeNeedsName = (code) => taxCodeLooksRight(code) && code.replace(/\D/g, '').length !== 12;

export const emailLooksRight = (email) => /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email.trim());

/**
 * What a customer may be told about the electronic invoice of a receipt: its number and lookup code once there is a real one, and null
 * in every other case. An invoice made in a test environment has both as well, but counts for nothing.
 */
export const realInvoice = ({ invoice }) => (invoice?.status === 'Issued' && invoice.number ? { number: invoice.number, lookup: invoice.lookup } : null);

/** Somebody at the till has to know that this receipt has no invoice, although the shop's provider made one as a test. */
export const isTestInvoice = ({ invoice }) => invoice?.status === 'Issued (test)';

/** VAT by rate, as the paper shows it. */
export function taxByRate(lines) {
  const sums = new Map();
  for (const line of lines) if (line.taxRate !== null && line.taxRate !== undefined) sums.set(line.taxRate, (sums.get(line.taxRate) ?? 0) + line.tax);
  return [...sums].sort((a, b) => Number(a[0]) - Number(b[0])).map(([rate, tax]) => ({ rate, tax }));
}
