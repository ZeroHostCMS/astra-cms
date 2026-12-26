// A till without a server: it keeps the contract of till.js in memory, so that the screen can be built, tested and shown
// alone. Prices come from the real pricing.js. The address chooses the situation, for example
// `?phase=no-shift&online=0`; see `optionsFrom`. In a browser the till is also at `window.fakeTill`, and `fakeTill.set`
// changes the situation while the screen is open.

import { price } from '../../main/resources/META-INF/resources/pos/pricing.js';
import { fakeBook } from './fake-menu.js';

const MESSAGES = {
  'till.offline': ['Đang mất mạng. Hãy thử lại khi có mạng.', 'There is no connection. Try again when it is back.'],
  'till.outbox-not-empty': ['Còn phiếu chưa gửi. Hãy gửi hết trước khi đếm tiền.', 'Some receipts have not been sent. Send them before you count.'],
  'till.storage-failed': ['Không lưu được phiếu trên máy này. Phiếu chưa được ghi; hãy thử lại.', 'The receipt could not be stored on this device. Nothing was sold; try again.'],
  'till.return-pending': ['mất kết nối nên chưa biết phiếu trả hàng đã được lưu hay chưa', 'the connection broke, and it is not known yet whether the return was saved'],
  'till.register-has-receipts': ['còn 2 phiếu của quầy K2 chưa gửi lên máy chủ; hãy gửi hết trước khi gắn thiết bị này với quầy khác', '2 receipts of register K2 have not reached the server yet; send them before this device gets another register'],
  'till.wrong-phase': ['Không làm được việc này lúc này.', 'This is not possible now.'],
  'pos.shift.difference-too-large': ['Tiền đếm được không khớp; hãy đếm lại hoặc nhờ quản lý cửa hàng đóng ca.', 'The counted cash does not match; count it again, or ask a store manager to close the shift.'],
  'pos.shift.counted-too-often': ['Tiền của ca này đã được đếm 2 lần; hãy nhờ quản lý cửa hàng.', 'The cash was already counted twice; ask a store manager.'],
  'pos.shift.receipts-after-count': ['Có phiếu mới sau khi đếm tiền; hãy đếm lại.', 'Receipts were added after the count; count again.'],
  'pos.payment.total-differs': ['Các khoản thanh toán không bằng tổng tiền.', 'The payments do not add up to the total.'],
  'pos.return.not-allowed': ['Chỉ quản lý cửa hàng được nhận trả hàng.', 'Only a store manager may take goods back.'],
  'pos.return.too-many-pieces': ['Món này đã được trả trước đó, không còn đủ số lượng để trả.', 'Some of this was returned before; there is not that much left to return.'],
  'pos.cart.item-unknown': ['Có món không còn trong bảng giá.', 'An item is no longer in the price book.'],
  'pos.sale.receipt-number-taken': ['Đã có phiếu khác mang số này.', 'Another receipt already has this number.'],
  'pos.register.store-inactive': ['Cửa hàng của quầy này đã ngừng hoạt động.', 'The store of this register is not active.'],
};

export class FakeTill extends EventTarget {
  #language = 'vi';
  #counter = 41;
  #receipts = [];
  #returned = new Map();   // receipt id + row -> pieces
  #sold = new Map();       // key of a cart or a return -> receipt id
  #count = null;
  #counted = 0;
  #options;

  constructor(options = {}) {
    super();
    this.#options = { phase: 'selling', online: true, manager: false, mine: true, storageSafe: true, sends: true, signInNeeded: false, old: false, empty: false, noBook: false, items: 0, waiting: 0, attention: 0, others: 0, unsigned: 0, denied: 0, differs: 0, clockAhead: 0, outdated: null, overdue: 0, registerKept: 0,
      cash: true, vietqr: true, bank: true, tenants: 1, currency: 'VND', delay: 0, sendAfter: 700, history: 0, invoice: 'Issued', counts: 0, fail: null, ...options };
    const o = this.#options;
    const book = o.noBook ? null : fakeBook({ items: o.items, currency: o.currency, empty: o.empty, old: o.old, fetchedAt: new Date(Date.now() - (o.old ? 30 : 0.2) * 3600e3).toISOString() });
    const opened = new Date(Date.now() - 3 * 3600e3).toISOString();
    this.state = Object.freeze({
      phase: o.phase, online: o.online, signInNeeded: o.signInNeeded, storageSafe: o.storageSafe, sends: o.sends, clockAhead: o.clockAhead || null, outdated: o.outdated, book, problem: null,
      user: o.phase === 'signed-out' || o.phase === 'starting' ? null : { id: 'u1', name: o.manager ? 'Trần Minh Quân' : 'Nguyễn Thị Lan', tenant: o.tenants > 1 && o.noTenant ? null : 'pho-nho', tenants: ['pho-nho', 'tiem-banh-moc', 'quan-goc-pho'].slice(0, o.tenants), roles: [], manager: o.manager },
      register: ['signed-out', 'starting', 'no-register'].includes(o.phase) ? null : { name: 'K1', title: 'Quầy 1', takesCash: o.cash, takesVietqr: o.vietqr },
      store: { name: 'S1', title: 'Phố Nhỏ Nguyễn Huệ', address: '12 Nguyễn Huệ, Phường Sài Gòn, TP. Hồ Chí Minh' },
      company: { legalName: 'Công ty TNHH Cà phê Phố Nhỏ', taxCode: '0312345678', address: '12 Nguyễn Huệ, TP. Hồ Chí Minh' },
      bank: o.bank ? { bin: '970436', account: '0071001234567', holder: 'CTY TNHH CA PHE PHO NHO' } : null,
      shift: ['selling', 'counting'].includes(o.phase) || (o.phase === 'no-shift' && !o.mine) ? { name: 'SHF-2612-00007', cashier: 'Nguyễn Thị Lan', mine: o.mine, businessDate: '2026-12-25', openedAt: opened, openingCash: 500000, counts: o.counts } : null,
      outbox: { waiting: 0, attention: 0, overdue: o.overdue, others: o.others ? [{ cashier: 'hung', name: 'Phạm Văn Hùng', count: o.others }] : [], unconfirmed: null, denied: null },
    });
    this.#counted = o.counts;
    if (book && !o.empty) for (let i = o.history; i > 0; i--) this.#past(i);
    for (let i = 0; i < o.waiting; i++) this.#receipts.unshift(this.#example('waiting', i));
    for (let i = 0; i < o.attention; i++) this.#receipts.unshift({ ...this.#example('attention', i), error: this.error(['pos.sale.receipt-number-taken', 'pos.register.store-inactive'][i % 2]) });
    for (const [name, sync] of [['unsigned', 'asked'], ['denied', 'denied']]) for (let i = 0; i < o[name]; i++) this.#receipts.unshift({ ...this.#example('blocked', i), unsigned: sync });
    for (let i = 0; i < o.differs; i++) {
      const mine = this.#example('attention', i);
      const [line] = mine.lines;
      const tax = Math.round(line.net * 8 / 108);
      this.#receipts.unshift({ ...mine, error: this.error('doc.already.exists'), onServer: { ...mine, sync: 'sent', lines: [{ ...line, tax }], total: line.net, discount: line.discount, tax, payments: [{ method: 'VietQR', amount: line.net, confirmed: true, change: 0 }] } });
    }
    this.#countOutbox();
  }

  /* ---------- for tests ---------- */

  set(changes) {
    this.state = Object.freeze({ ...this.state, ...changes });
    this.dispatchEvent(new Event('change'));
  }

  /** The next call of this method fails with this code. */
  failNext(method, code) { this.#options.fail = { method, code }; }

  get stored() { return this.#receipts; }

  error(code, params = {}) {
    const error = new Error((MESSAGES[code] ?? [code, code])[this.#language === 'vi' ? 0 : 1]);
    return Object.assign(error, { code, params });
  }

  /* ---------- the contract ---------- */

  setLanguage(language) { this.#language = language; }

  async signIn() { await this.#work('signIn'); this.#after = this.state.phase === 'signed-out' ? 'no-shift' : this.state.phase; this.set({ phase: 'confirm-user', signInNeeded: false, user: this.state.user ?? { id: 'u1', name: 'Nguyễn Thị Lan', tenant: 'pho-nho', tenants: ['pho-nho'], roles: [], manager: false }, register: this.state.register ?? { name: 'K1', title: 'Quầy 1', takesCash: true, takesVietqr: true } }); }

  async confirmUser() { await this.#work('confirmUser'); this.set({ phase: this.#after }); }

  async signOut() { await this.#work('signOut'); this.set({ phase: 'signed-out', user: null, shift: null }); }

  async chooseTenant(tenant) { await this.#work('chooseTenant'); this.set({ user: { ...this.state.user, tenant } }); }

  async registers() {
    await this.#work('registers', true);
    return [{ name: 'K1', title: 'Quầy 1', store: 'Phố Nhỏ Nguyễn Huệ', bound: true, boundHere: false }, { name: 'K2', title: 'Quầy mang đi', store: 'Phố Nhỏ Nguyễn Huệ', bound: false, boundHere: false }, { name: 'K3', title: 'Quầy sân vườn', store: 'Phố Nhỏ Thảo Điền', bound: false, boundHere: false }];
  }

  async bindRegister(name) {
    await this.#work('bindRegister', true);
    if (this.#options.registerKept) throw this.error('till.register-has-receipts', { count: 2, register: 'K2' });
    this.set({ phase: 'no-shift', register: { name, title: { K1: 'Quầy 1', K2: 'Quầy mang đi', K3: 'Quầy sân vườn' }[name], takesCash: true, takesVietqr: true } });
  }

  async openShift({ openingCash }) {
    await this.#work('openShift', true);
    this.#counted = 0;
    this.set({ phase: 'selling', shift: { name: 'SHF-2612-00008', cashier: this.state.user.name, mine: true, businessDate: '2026-12-25', openedAt: new Date().toISOString(), openingCash, counts: 0 } });
  }

  price(lines, at = new Date()) {
    try {
      return price(this.state.book, { store: 'S1', at: wallClock(at), lines });
    } catch (error) {
      throw error.code ? this.error(error.code, error.params) : error;
    }
  }

  #numbers = new Map();   // key of a cart -> the number promised to it
  #after = 'selling';     // the phase once the user has said that the name is theirs
  #given = new Set();     // every number that was ever promised

  nextNumber() {
    for (let n = this.#counter + 1; ; n++) {
      const number = `K1-261225-${String(n).padStart(4, '0')}`;
      if (!this.#given.has(number) && !this.#receipts.some((r) => r.printedNumber === number)) return number;
    }
  }

  async reserveNumber(key) {
    await this.#work('reserveNumber');
    if (!this.#numbers.has(key)) {
      this.#numbers.set(key, this.nextNumber());
      this.#given.add(this.#numbers.get(key));
    }
    return this.#numbers.get(key);
  }

  async releaseNumber(key) { if (!this.#sold.has(key)) this.#numbers.delete(key); }

  async confirmReceipts(ids) { this.#answer(ids, { unsigned: null, sync: 'waiting' }); for (const id of ids) this.#later(id); }

  async denyReceipts(ids) { this.#answer(ids, { unsigned: 'denied' }); }

  #answer(ids, changes) {
    this.#receipts = this.#receipts.map((r) => (ids.includes(r.id) && r.unsigned ? { ...r, ...changes } : r));
    this.#countOutbox();
  }

  async sold(key) { return this.#receipts.find((r) => r.id === this.#sold.get(key)) ?? null; }

  async sell({ key, lines, payments, buyer, at = new Date() }) {
    await this.#work('sell');
    if (this.#sold.has(key)) return this.receipt(this.#sold.get(key));
    if (this.state.phase !== 'selling') throw this.error('till.wrong-phase');
    const priced = this.price(lines, at);
    if (payments.reduce((sum, p) => sum + p.amount, 0) !== priced.total) throw this.error('pos.payment.total-differs');
    const printedNumber = this.#numbers.get(key) ?? this.nextNumber();
    const receipt = { ...this.#write({ lines, priced, payments, printedNumber, time: at.toISOString() }), buyer };
    this.#receipts.unshift(receipt);
    this.#sold.set(key, receipt.id);
    this.#count = null;
    this.#countOutbox();
    this.#later(receipt.id);
    return receipt;
  }

  async receipts({ text = '', limit = 50, sync, ids } = {}) {
    await this.#work('receipts');
    return this.#receipts.filter((r) => r.printedNumber.toLowerCase().includes(text.toLowerCase()) && (!sync || r.sync === sync) && (!ids || ids.includes(r.id))).slice(0, limit);
  }

  async receipt(id) {
    await this.#work('receipt');
    const found = this.#receipts.find((r) => r.id === id);
    if (!found) throw this.error('till.offline');
    return found;
  }

  async previewReturn({ original, lines }) {
    await this.#work('previewReturn', true);
    if (!this.state.user?.manager) throw this.error('pos.return.not-allowed');
    const found = await this.receipt(original);
    const sale = found.onServer ?? found;
    const back = lines.map(({ row, qty }) => {
      const line = sale.lines.find((l) => l.row === row);
      const before = this.#returned.get(original + row) ?? 0;
      if (before + qty > line.qty) throw this.error('pos.return.too-many-pieces');
      const share = (value) => Math.floor(value * (before + qty) / line.qty) - Math.floor(value * before / line.qty);
      return { ...line, qty, net: share(line.net), discount: share(line.discount), tax: share(line.tax) };
    });
    const sum = (field) => back.reduce((all, l) => all + l[field], 0);
    return { id: crypto.randomUUID(), printedNumber: '', kind: 'Return', original: { id: sale.id, printedNumber: sale.printedNumber }, time: new Date().toISOString(), cashier: this.state.user.name, sync: 'waiting', error: null, refused: false, onServer: null, late: false, lines: back, total: sum('net'), discount: sum('discount'), tax: sum('tax'), payments: [], invoice: null };
  }

  async giveBack({ key, original, lines, payments }) {
    if (this.#sold.has(key)) {
      if (!this.state.online) throw this.error('till.return-pending');
      await this.sync();
      return this.receipt(this.#sold.get(key));
    }
    const preview = await this.previewReturn({ original, lines });
    const breaks = this.#options.fail?.method === 'giveBack';
    if (breaks) this.#options.fail = null;
    const receipt = { ...preview, printedNumber: this.nextNumber(), sync: breaks ? 'waiting' : 'sent', payments: payments.map((p) => ({ ...p, change: 0 })) };
    this.#counter++;
    for (const { row, qty } of lines) this.#returned.set(original + row, (this.#returned.get(original + row) ?? 0) + qty);
    this.#receipts.unshift(receipt);
    this.#sold.set(key, receipt.id);
    this.#countOutbox();
    if (breaks) {
      this.set({ online: false });
      throw this.error('till.return-pending');
    }
    return receipt;
  }

  async startCounting() {
    await this.#work('startCounting', true);
    if (this.state.outbox.waiting + (this.state.user.manager ? 0 : this.state.outbox.attention)) throw this.error('till.outbox-not-empty');
    this.set({ phase: 'counting' });
  }

  async stopCounting() { if (this.state.phase === 'counting') this.set({ phase: 'selling' }); }

  async count(cash) {
    await this.#work('count', true);
    const { manager } = this.state.user;
    if (!manager && this.#counted >= 2) throw this.error('pos.shift.counted-too-often');
    this.#counted++;
    this.#count = cash;
    this.set({ shift: { ...this.state.shift, counts: this.#counted } });
    return { countsLeft: manager ? null : 2 - this.#counted };
  }

  async closeShift() {
    await this.#work('closeShift', true);
    if (this.#count === null) throw this.error('pos.shift.receipts-after-count');
    const taken = (method) => this.#receipts.reduce((sum, r) => sum + (r.kind === 'Sale' ? 1 : -1) * r.payments.filter((p) => p.method === method).reduce((s, p) => s + p.amount, 0), 0);
    const expected = this.state.shift.openingCash + taken('Cash');
    const difference = this.#count - expected;
    if (!this.state.user.manager && Math.abs(difference) > 50000) throw this.error('pos.shift.difference-too-large');
    const result = { expected, counted: this.#count, difference, sales: this.#receipts.filter((r) => r.kind === 'Sale').length, returns: this.#receipts.filter((r) => r.kind === 'Return').length, salesTotal: this.#sum('Sale'), returnsTotal: this.#sum('Return'), cash: taken('Cash'), vietqr: taken('VietQR'), late: 0, drafts: 0 };
    this.#receipts = [];
    this.set({ phase: 'no-shift', shift: null });
    return result;
  }

  async sync() {
    await this.#work('sync', true);
    this.#receipts = this.#receipts.map((r) => (r.sync === 'waiting' ? { ...r, sync: 'sent' } : r));
    this.#countOutbox();
  }

  async retry(id) {
    await this.#work('retry', true);
    this.#receipts = this.#receipts.map((r) => (r.id === id ? { ...r, sync: 'waiting', error: null } : r));
    this.#countOutbox();
    this.#later(id);
  }

  async sendFor(cashier) {
    await this.#work('sendFor', true);
    const sent = this.state.outbox.others.find((o) => o.cashier === cashier)?.count ?? 0;
    this.set({ outbox: { ...this.state.outbox, others: this.state.outbox.others.filter((o) => o.cashier !== cashier) } });
    return { sent, left: 0 };
  }

  /* ---------- inside ---------- */

  #sum(kind) { return this.#receipts.filter((r) => r.kind === kind).reduce((sum, r) => sum + r.total, 0); }

  async #work(method, needsServer = false) {
    await new Promise((resolve) => { setTimeout(resolve, this.#options.delay); });
    const { fail } = this.#options;
    if (fail?.method === method) {
      this.#options.fail = null;
      throw this.error(fail.code);
    }
    if (needsServer && !this.state.online) throw this.error('till.offline');
  }

  #later(id) {
    setTimeout(() => {
      if (!this.state.online || this.state.signInNeeded) return;
      this.#receipts = this.#receipts.map((r) => (r.id === id ? { ...r, sync: 'sent' } : r));
      this.#countOutbox();
    }, this.#options.sendAfter);
  }

  #countOutbox() {
    const count = (sync) => this.#receipts.filter((r) => r.sync === sync).length;
    const unsigned = (state) => {
      const list = this.#receipts.filter((r) => r.unsigned === state);
      return list.length ? { ids: list.map((r) => r.id), count: list.length, total: list.reduce((sum, r) => sum + r.total, 0) } : null;
    };
    this.set({ outbox: { ...this.state.outbox, waiting: count('waiting') + count('blocked'), attention: count('attention'), unconfirmed: unsigned('asked'), denied: unsigned('denied') } });
  }

  #write({ lines, priced, payments, printedNumber, time, sync = 'waiting' }) {
    const { items, modifiers, promotions } = this.state.book;
    const titleOf = new Map(modifiers.flatMap((m) => m.options).map((o) => [o.code, o.title]));
    return {
      id: crypto.randomUUID(), printedNumber, kind: 'Sale', original: null, time, cashier: 'Nguyễn Thị Lan', sync, error: null, refused: false, onServer: null, late: false, invoice: null,
      lines: lines.map((l, i) => {
        const { unitPrice, discount, net, promotion, taxRate, tax } = priced.lines[i];
        return { ...l, title: items.find((x) => x.code === l.item).title, optionTitles: l.options.map((o) => titleOf.get(o)), unitPrice, discount, net, promotionTitle: promotions.find((p) => p.name === promotion)?.title ?? null, taxRate, tax };
      }),
      total: priced.total, discount: priced.discount, tax: priced.tax,
      payments: payments.map((p) => ({ ...p, change: p.tendered ? p.tendered - p.amount : 0 })),
    };
  }

  #example(sync, i) {
    const lines = [{ row: 'a', item: 'TRA-DAO', qty: 2, options: ['SIZE:M', 'SUGAR:70', 'TOPPING:PEACH'] }, { row: 'b', item: 'CROISSANT', qty: 1, options: [] }];
    const priced = this.price(lines);
    const number = this.nextNumber();
    this.#counter++;
    return this.#write({ lines, priced, payments: [i % 2 ? { method: 'VietQR', amount: priced.total, confirmed: true } : { method: 'Cash', amount: priced.total, tendered: 200000 }], printedNumber: number, time: new Date(Date.now() - (i + 1) * 420e3).toISOString(), sync });
  }

  /** Earlier receipts, two of which carry the same number. */
  #past(i) {
    const sale = this.#example('sent', i);
    if (i === 1) {
      sale.printedNumber = this.#receipts[0]?.printedNumber ?? sale.printedNumber;
      sale.late = true;
    }
    if (i === 2) sale.invoice = { status: this.#options.invoice, number: '1C26MPN-00000123', lookup: 'X7K2M9QA' };
    this.#receipts.unshift(sale);
  }
}

const wallClock = (date) => new Date(date.getTime() - date.getTimezoneOffset() * 60e3).toISOString().slice(0, 19);

/** `?online=0&items=300`: numbers stay numbers, 0 and 1 are also no and yes. */
export function optionsFrom(query) {
  const options = {};
  for (const [name, value] of new URLSearchParams(query)) options[name] = /^\d+$/.test(value) ? Number(value) : value;
  for (const name of ['online', 'manager', 'mine', 'storageSafe', 'sends', 'signInNeeded', 'old', 'empty', 'noBook', 'cash', 'vietqr', 'bank', 'noTenant']) if (name in options) options[name] = Boolean(options[name]);
  return options;
}

export async function createTill() {
  const till = new FakeTill(optionsFrom(globalThis.location?.search ?? ''));
  globalThis.fakeTill = till;
  return till;
}
