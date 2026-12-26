// Prices a cart from a price book, to the last dong as the server does. The rules are written down in the Javadoc of
// MenuPriceBook.java, and pos-pricing-cases.json holds cases that both programs must pass. Change neither alone.
//
// Pure: no clock, no network, no storage. Amounts are whole numbers of the smallest currency unit, at most
// Number.MAX_SAFE_INTEGER for a whole cart; products of two amounts are larger, so those use BigInt.

/** The pricing rules written here. A book made for others is refused, never priced with these. */
export const RULES = 1;
export const MAX_LINES = 200;
export const MAX_QUANTITY = 10_000;

const SPANS_LINES = new Set(['BuyGet', 'Combo']);

/** A cart that a book cannot price: `code` and `params` are those of the server's message. */
export class PriceBookError extends Error {
  constructor(code, params = {}) {
    super(code);
    this.name = 'PriceBookError';
    this.code = code;
    this.params = params;
  }
}

/**
 * @param {Object} book  the content of a price book, with its `version`
 * @param {{store: string, at: string, lines: import('./till.js').CartLine[]}} cart  `at` is the wall clock of the shop
 *   without an offset, `2026-12-25T10:00:00`: promotions run by its hour and weekday, whatever zone the device is in
 * @returns {import('./till.js').Priced} the lines in the order of the cart
 * @throws {PriceBookError}
 */
export function price(book, cart) {
  if (book.rules !== RULES) throw new PriceBookError('pos.price-book.rules-unknown', { version: book.version, rules: book.rules ?? 0 });
  if (cart.lines.length === 0) throw new PriceBookError('pos.cart.empty');
  if (cart.lines.length > MAX_LINES) throw new PriceBookError('pos.cart.lines-too-many', { max: MAX_LINES });
  const at = wallClock(cart.at);
  const lines = readLines(book, cart.lines);

  const ordered = [...lines].sort(byItemPriceQuantity);
  const running = (book.promotions ?? []).filter((p) => runs(p, cart.store, at));
  for (const priority of new Set(running.map((p) => p.priority).sort((a, b) => b - a))) {
    promote(running.filter((p) => p.priority === priority), ordered);
  }

  const rates = new Map(book.tax_method === 'Deduction' ? (book.taxes ?? []).map((t) => [t.code, rateOn(t, at.day)]) : []);
  const priced = { total: 0, discount: 0, tax: 0, lines: [] };
  for (const line of lines) {
    const net = line.gross - line.discount;
    const taxRate = rates.get(line.tax) ?? null;
    const tax = taxRate === null ? 0 : vatInside(net, taxRate);
    priced.lines.push({ row: line.row, unitPrice: line.unit, discount: line.discount, net, promotion: line.promotion, taxRate, tax });
    priced.total += net;
    priced.discount += line.discount;
    priced.tax += tax;
  }
  return priced;
}

// --- The cart -------------------------------------------------------------------------------------------------------

/** The lines with their prices, or a refusal: what is wrong with the first line comes before the second. */
function readLines(book, cartLines) {
  const items = new Map((book.items ?? []).map((item) => [item.code, item]));
  const lines = cartLines.map((line) => {
    const { row, item: code, qty, options } = line;
    if (!Number.isInteger(qty) || qty < 1 || qty > MAX_QUANTITY) throw new PriceBookError('pos.cart.quantity-invalid', { item: code, value: qty, max: MAX_QUANTITY });
    const item = items.get(code);
    if (!item) throw new PriceBookError('pos.cart.item-unknown', { item: code });
    // Exact whatever is added and taken off again on the way.
    let unit = BigInt(item.price);
    for (const option of chosen(book, item, options)) unit += BigInt(option.price);
    return { row, item: code, group: item.group, tax: item.tax, qty, base: item.price, unit: unit < 0n ? 0 : Number(unit), gross: 0, discount: 0, promotion: null, free: true, own: 0, noted: null };
  });
  let all = 0;
  for (const line of lines) {
    line.gross = line.unit * line.qty;
    all += Math.max(line.base, line.unit) * line.qty;   // a combo counts items without their options
  }
  // A product or sum that is too large may be rounded here, but never down to one that is allowed.
  if (all > Number.MAX_SAFE_INTEGER) throw new PriceBookError('pos.cart.amount-too-large', { max: Number.MAX_SAFE_INTEGER });
  return lines;
}

/** The options of a line as the book has them. */
function chosen(book, item, codes) {
  const offered = (book.modifiers ?? []).filter((m) => m.items?.includes(item.code) || m.groups?.includes(item.group));
  const options = [];
  for (const code of codes) {
    const option = offered.flatMap((m) => m.options ?? []).find((o) => o.code === code);
    if (!option) throw new PriceBookError('pos.cart.option-unknown', { item: item.code, option: code });
    if (options.includes(option)) throw new PriceBookError('pos.cart.option-repeated', { item: item.code, option: code });
    options.push(option);
  }
  for (const { code, min = 0, max = 0, options: own = [] } of offered) {
    const count = options.filter((o) => own.includes(o)).length;
    if (count < min) throw new PriceBookError('pos.cart.options-too-few', { item: item.code, group: code, min });
    if (count > max) throw new PriceBookError('pos.cart.options-too-many', { item: item.code, group: code, max });
  }
  if (options.filter((o) => o.sized).length > 1) throw new PriceBookError('pos.cart.two-sizes', { item: item.code });
  return options;
}

/** Texts compare by code unit here, not by the language of the device. */
function byItemPriceQuantity(a, b) {
  if (a.item !== b.item) return a.item < b.item ? -1 : 1;
  return a.unit - b.unit || a.qty - b.qty;
}

// --- When a promotion runs ------------------------------------------------------------------------------------------

function wallClock(text) {
  const parts = /^(\d{4}-\d\d-\d\d)T(\d\d:\d\d)(:\d\d(\.\d+)?)?$/.exec(text);
  if (!parts) throw new TypeError(`the time of a cart is a wall clock without an offset, not ${text}`);
  return { day: parts[1], minute: parts[2] };
}

function runs(promotion, store, at) {
  const { stores, from, until, first, last, days } = promotion;
  if (stores?.length && !stores.includes(store)) return false;
  let day = Date.parse(at.day);   // a date alone is read as UTC, so no zone or summer time comes in
  if (from) {
    const pastMidnight = until <= from;
    const started = at.minute >= from;
    const open = at.minute < until;
    if (pastMidnight ? !started && !open : !started || !open) return false;
    if (pastMidnight && !started) day -= 86_400_000;   // it belongs to the evening before
  }
  if (first && day < Date.parse(first) || last && day > Date.parse(last)) return false;
  return !days?.length || days.includes(new Date(day).getUTCDay() || 7);
}

// --- Promotions of one priority -------------------------------------------------------------------------------------

function covers(promotion, line) {
  const { items = [], groups = [] } = promotion;
  return items.length + groups.length === 0 || items.includes(line.item) || groups.includes(line.group);
}

function fits(part, line) { return part.item !== undefined ? part.item === line.item : part.group === line.group; }

/** Gives each free line its promotion and discount. `lines` are in the order that decides, not that of the cart. */
function promote(level, lines) {
  for (const line of lines) {
    line.own = 0;
    line.noted = null;
  }
  for (const promotion of level) {
    if (SPANS_LINES.has(promotion.kind)) continue;
    const percent = promotion.kind === 'PercentOff' ? fraction(promotion.percent) : null;
    for (const line of lines) {
      if (!line.free || !covers(promotion, line)) continue;
      const discount = percent ? halfUp(BigInt(line.gross) * percent.part, percent.whole) : Math.min(promotion.amount, line.unit) * line.qty;
      if (discount <= line.own) continue;
      line.own = discount;
      line.noted = promotion.name;
    }
  }
  const spanning = level.filter((p) => SPANS_LINES.has(p.kind)).map((p) => prepared(p, lines));
  while (true) {
    let best = null;
    const anyNoted = lines.some((line) => line.free && line.own > 0);
    for (const attempt of spanning) {
      for (const plainOnly of anyNoted ? [false, true] : [false]) {
        const result = attempt((line) => line.free && !(plainOnly && line.own > 0));
        if (result.gain > (best?.gain ?? 0)) best = result;
      }
    }
    if (!best) break;
    share(best);
  }
  for (const line of lines) if (line.free && line.noted !== null) take(line, line.noted, line.own);
}

function take(line, promotion, discount) {
  line.free = false;
  line.promotion = promotion;
  line.discount = discount;
}

/** A promotion that spans lines, ready to be tried on some of them; what does not change between tries is done once. */
function prepared(promotion, lines) {
  const combo = promotion.kind === 'Combo';
  const parts = promotion.combo ?? [];
  const price = combo ? 'base' : 'unit';
  const row = lines.filter((line) => (combo ? parts.some((part) => fits(part, line)) : covers(promotion, line)))
    .sort((a, b) => b[price] - a[price] || a.own - b.own);   // stable: otherwise in the order of the lines
  const rows = combo ? parts.map((part) => row.filter((line) => fits(part, line))) : null;
  return (usable) => {
    const { discount, used } = combo ? combos(promotion, row, rows, usable) : freePieces(promotion, row, usable);
    let cost = 0;
    let own = 0;
    for (const [line, pieces] of used) {
      cost += pieces * line.unit;
      own += line.own;
    }
    const saved = Math.min(discount, cost);
    return { promotion: promotion.name, lines, used, cost, saved, gain: saved - own };
  };
}

function freePieces({ buy, get }, row, usable) {
  const size = buy + get;
  const freeAmong = (pieces) => Math.floor(pieces / size) * get + Math.max(0, pieces % size - buy);
  const candidates = row.filter(usable);
  const pieces = candidates.reduce((sum, line) => sum + line.qty, 0);
  const inSets = pieces - pieces % size;
  const used = new Map();
  let discount = 0;
  let start = 0;
  for (const line of candidates) {
    const end = Math.min(start + line.qty, inSets);
    if (end === start) break;
    used.set(line, end - start);
    discount += (freeAmong(end) - freeAmong(start)) * line.unit;
    start = end;
  }
  return { discount, used };
}

function combos({ amount, combo }, row, rows, usable) {
  const left = new Map();
  for (const line of row) left.set(line, usable(line) ? line.qty : 0);
  const from = combo.map(() => 0);   // where the pieces of a part begin: what was used up never comes back
  const used = new Map();
  let discount = 0;
  while (true) {
    const set = new Map();
    for (let p = 0; p < combo.length; p++) {
      while (from[p] < rows[p].length && left.get(rows[p][from[p]]) === 0) from[p]++;
      let missing = combo[p].qty;
      for (let i = from[p]; i < rows[p].length && missing > 0; i++) {
        const line = rows[p][i];
        const pieces = Math.min(missing, left.get(line) - (set.get(line) ?? 0));
        if (pieces === 0) continue;
        set.set(line, (set.get(line) ?? 0) + pieces);
        missing -= pieces;
      }
      if (missing > 0) return { discount, used };
    }
    let saving = -amount;
    let times = Infinity;   // the next sets are the same until one of these lines runs short
    for (const [line, pieces] of set) {
      saving += pieces * line.base;
      times = Math.min(times, Math.floor(left.get(line) / pieces));
    }
    if (!(saving > 0)) return { discount, used };
    discount += saving * times;
    for (const [line, pieces] of set) {
      left.set(line, left.get(line) - pieces * times);
      used.set(line, (used.get(line) ?? 0) + pieces * times);
    }
  }
}

/** Splits what a promotion saves over all its pieces by what they cost: together exactly the whole, none below zero. */
function share({ promotion, lines, used, cost, saved }) {
  let reached = 0;
  let given = 0;
  for (const line of lines) {
    if (!used.has(line)) continue;
    reached += used.get(line) * line.unit;
    const upToHere = cost === 0 ? 0 : Number(BigInt(saved) * BigInt(reached) / BigInt(cost));
    take(line, promotion, upToHere - given);
    given = upToHere;
  }
}

// --- Taxes ----------------------------------------------------------------------------------------------------------

/** The rate of a tax on a calendar day. A till that is offline over midnight changes to a later rate by itself. */
function rateOn({ rate = null, later = [] }, day) {
  return rate === null ? null : later.findLast((l) => l.from <= day)?.rate ?? rate;   // listed by day; days as text sort like days
}

// --- Percentages ----------------------------------------------------------------------------------------------------

/** `12.5` per cent as whole numbers: 125 in 1000. */
function fraction(percent) {
  const [whole, decimals = ''] = String(percent).split('.');
  return { part: BigInt(whole + decimals), whole: 10n ** BigInt(decimals.length + 2) };
}

/** The VAT inside an amount that includes it: 8 of 108 at 8 %. */
function vatInside(amount, rate) {
  const { part, whole } = fraction(rate);
  return halfUp(BigInt(amount) * part, whole + part);
}

function halfUp(dividend, divisor) { return Number((2n * dividend + divisor) / (2n * divisor)); }
