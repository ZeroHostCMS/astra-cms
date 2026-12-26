// A server that behaves like the real one towards a till, with a connection that can fail at the worst moment.
import { createHash } from 'node:crypto';

const VERSION = 'book-1';
export const BOOK = { rules: 1, currency: 'VND', tax_method: 'Deduction',
  taxes: [{ code: 'VAT8', label: 'VAT 8%', rate: '8' }, { code: 'EXEMPT', label: 'Exempt' }],
  groups: [{ code: 'COFFEE', title: 'Cà phê' }],
  items: [{ code: 'LATTE', title: 'Latte', group: 'COFFEE', price: 45000, tax: 'VAT8' }, { code: 'BREAD', title: 'Bánh mì', group: 'COFFEE', price: 15000, tax: 'EXEMPT' }],
  modifiers: [{ code: 'SIZE', title: 'Cỡ', min: 0, max: 1, items: ['LATTE'], options: [{ code: 'SIZE:L', title: 'Lớn', price: 10000, sized: true }] }],
  promotions: [{ name: 'HAPPY', title: 'Giờ vàng', priority: 1, kind: 'PercentOff', percent: '50', items: ['BREAD'], first: '2026-01-01', from: '14:00', until: '16:00' }] };

const USERS = {
  an: { id: 'u-an', name: 'An', tenants: { other: ['cashier'], shop: ['cashier'] } },
  binh: { id: 'u-binh', name: 'Bình', tenants: { shop: ['cashier'] } },
  mai: { id: 'u-mai', name: 'Mai', tenants: { shop: ['store-manager'] } },
  nobody: { id: 'u-nobody', name: 'Nobody', tenants: {} },
};

const refusal = (code, field) => ({ status: 422, body: { error: 'validation', code: 'validation.failed', errors: [code], details: [{ code, field, message: `sentence of ${code}` }] } });
const problem = (status, code, params = {}, headers = {}) => ({ status, headers, body: { error: `sentence of ${code}`, code, params } });

/** What the server stores and tells of a device, whose name opens a shift at its register. */
export const fingerprint = (device) => (device ? 'sha256:' + createHash('sha256').update(device).digest('hex') : null);

export class FakeServer {
  /** What happens to a request before it arrives, or to its answer: 'down', 'lost', an answer to give instead, or nothing. */
  fault = () => null;
  docs = new Map();
  keys = new Map();
  managers = {};
  farewells = [];             // how often the identity provider was asked to end its session, and with which token
  requests = [];
  accepted = new Map();       // access token -> user
  refreshable = new Map();
  codes = new Map();
  clock;                      // () => ms, right
  sequence = 0;
  typedAgo = 5;               // seconds since the password was given
  sessionsEnd = false;        // the identity provider accepts no refresh token any more
  book = { version: VERSION, content: BOOK };

  constructor(clock) {
    this.clock = clock;
    for (const tenant of ['shop', 'other']) {
      this.put(tenant, 'Store', 'S1', { title: 'Quán 1', address: '1 Lê Lợi' });
      this.put(tenant, 'Company', 'company', { legal_name: 'Công ty Cà phê', tax_code: '0101234567', address: 'Hà Nội' });
      this.put(tenant, 'PosBankAccount', 'B1', { store: null, bank_bin: '970436', account_number: '123', holder: 'CONG TY', active: true });
      for (const name of ['K1', 'K2']) this.put(tenant, 'PosRegister', name, { title: `Quầy ${name}`, store: 'S1', takes_cash: true, takes_vietqr: true, active: true, device: null });
    }
  }

  user(who) { return USERS[who] ?? this.managers[who]; }
  addManager(who, id, name) { this.managers[who] = { id, name, tenants: { shop: ['store-manager'] } }; }

  put(tenant, doctype, name, data, owner = 'fixture', docstatus = 0) {
    const doc = { doctype, name, docstatus, owner, version: 1, tenant, order: ++this.sequence, data };
    this.docs.set(`${tenant}/${doctype}/${name}`, doc);
    return doc;
  }

  get(tenant, doctype, name) { return this.docs.get(`${tenant}/${doctype}/${name}`); }
  all(tenant, doctype) { return [...this.docs.values()].filter((d) => d.tenant === tenant && d.doctype === doctype); }
  receipts(tenant = 'shop') { return this.all(tenant, 'PosSale').filter((d) => d.docstatus === 1); }

  /** Signs {@code who} in at the identity provider and returns the address it sends the browser back to. */
  authorize(url, who) {
    const q = new URL(url).searchParams;
    const code = `code-${++this.sequence}`;
    this.codes.set(code, { who, challenge: q.get('code_challenge') });
    return `${q.get('redirect_uri')}?${new URLSearchParams({ code, state: q.get('state') })}`;
  }

  /** Where the identity provider sends the browser once it has ended its session. */
  leave(url) {
    const at = new URL(url);
    if (!at.pathname.endsWith('/logout')) throw new Error(`not a way out: ${url}`);
    this.refreshable.clear();   // of all tabs: they share the session of the browser
    this.farewells.push({ hint: at.searchParams.get('id_token_hint') });
    return `${at.searchParams.get('post_logout_redirect_uri')}?${new URLSearchParams({ state: at.searchParams.get('state') })}`;
  }

  tokensFor(who) {
    const n = ++this.sequence;
    this.accepted.set(`access-${n}`, { who, until: this.clock() + 300_000 });
    this.refreshable.set(`refresh-${n}`, who);
    const iat = Math.floor(this.clock() / 1000);
    const claims = Buffer.from(JSON.stringify({ sub: this.user(who).id, iat, auth_time: iat - this.typedAgo })).toString('base64url');
    return { status: 200, body: { access_token: `access-${n}`, refresh_token: `refresh-${n}`, id_token: `id.${claims}.${n}`, expires_in: 300 } };
  }

  closeShift(name, tenant = 'shop') {
    const shift = this.get(tenant, 'PosShift', name);
    shift.docstatus = 1;
    delete shift.data.open_register;
  }

  /** Like fetch, for one tab. */
  async fetch(url, options = {}) {
    const at = new URL(url, 'https://till.test');
    const request = { url: String(url), path: at.pathname, query: at.searchParams, method: options.method ?? 'GET', headers: options.headers ?? {}, body: options.body };
    const fault = this.fault(request);
    if (fault === 'down') throw new TypeError('network');
    if (fault && fault !== 'lost') return this.response(fault);
    this.requests.push(request);
    const answer = this.answer(request);
    if (fault === 'lost') throw new TypeError('network');
    return this.response(answer);
  }

  response({ status, body, headers = {} }) {
    const text = typeof body === 'string' ? body : body === undefined ? '' : JSON.stringify(body);
    return new Response(text, { status, headers: { Date: new Date(this.clock()).toUTCString(), ...headers } });
  }

  answer(r) {
    if (r.url.startsWith('https://id.test')) return this.token(r.body);
    if (r.path === '/api/iam/config') return { status: 200, body: { issuer: 'https://id.test/realms/astra', posClientId: 'astra-pos' } };
    const session = this.accepted.get(r.headers.Authorization?.slice(7));
    if (!session || session.until < this.clock()) return { status: 401 };
    const user = this.user(session.who);
    if (r.path === '/api/iam/me') {
      return { status: 200, body: { id: user.id, name: user.name, tenants: Object.entries(user.tenants).map(([tenant, roles]) => ({ tenant, roles, timeZone: 'Asia/Ho_Chi_Minh' })) } };
    }
    const tenant = r.headers['X-Astra-Tenant'];
    const roles = user.tenants[tenant];
    if (!roles) return problem(403, 'tenant.not-a-member', { tenant });
    const [, , , doctype, name, action] = r.path.split('/').map(decodeURIComponent);
    const me = { ...user, manager: roles.includes('store-manager') };
    const body = r.body && JSON.parse(r.body);
    if (r.method === 'GET' && !name) return this.list(tenant, doctype, r.query, me);
    if (r.method === 'GET') return this.show(tenant, doctype, name, me);
    if (r.method === 'PUT') return this.update(tenant, doctype, name, body, me, r.headers['If-Match']);
    if (action === 'submit') return this.close(tenant, name, me);
    if (doctype === 'PosPriceBook') return this.priceBook(tenant);
    if (doctype === 'PosShift') return this.open(tenant, body, me);
    if (doctype === 'PosSale') return this.sale(tenant, body, me, r.headers['Idempotency-Key'], r.query.get('submit') === 'true', r.body);
    throw new Error(`no such request: ${r.method} ${r.path}`);
  }

  token(body) {
    if (this.sessionsEnd) return { status: 400, body: { error: 'invalid_grant' } };
    if (body.get('grant_type') === 'authorization_code') {
      const code = this.codes.get(body.get('code'));
      this.codes.delete(body.get('code'));
      const proven = createHash('sha256').update(body.get('code_verifier') ?? '').digest('base64url');
      return code && code.challenge === proven ? this.tokensFor(code.who) : { status: 400, body: { error: 'invalid_grant' } };
    }
    const who = this.refreshable.get(body.get('refresh_token'));
    return who ? this.tokensFor(who) : { status: 400, body: { error: 'invalid_grant' } };
  }

  static view({ tenant, order, ...doc }) { return structuredClone(doc); }

  hidden(doc, me) { return ['PosSale', 'PosShift'].includes(doc.doctype) && !me.manager && doc.owner !== me.id; }

  list(tenant, doctype, query, me) {
    const limit = Number(query.get('limit') ?? 20);
    const filters = [...query].filter(([k]) => !['limit', 'after'].includes(k));
    const found = this.all(tenant, doctype).filter((d) => !this.hidden(d, me) && filters.every(([k, v]) => String(k === 'docstatus' ? d.docstatus : d.data[k] ?? '') === v))
      .sort((a, b) => b.order - a.order).filter((d) => !query.get('after') || d.order < Number(query.get('after')));
    const page = found.slice(0, limit);
    return { status: 200, headers: found.length > limit ? { 'X-Next-Cursor': String(page.at(-1).order) } : {}, body: page.map(FakeServer.view) };
  }

  show(tenant, doctype, name, me) {
    const doc = this.get(tenant, doctype, name);
    return doc && !this.hidden(doc, me) ? { status: 200, body: FakeServer.view(doc) } : problem(404, 'doc.not-found', { doctype, name });
  }

  update(tenant, doctype, name, body, me, match) {
    const doc = this.get(tenant, doctype, name);
    if (!doc || this.hidden(doc, me)) return problem(404, 'doc.not-found', { doctype, name });
    if (doctype === 'PosRegister' && !me.manager) return problem(403, 'permission.write-document', { doctype, name });
    if (match && match !== `"${doc.version}"`) return refusal('doc.concurrent-modification');
    if (doctype === 'PosShift') {
      if (doc.docstatus) return refusal('doc.submitted-immutable');
      const receipts = this.receipts(tenant).filter((s) => s.data.shift === name).length;
      if (doc.data.counted_cash !== body.counted_cash || doc.data.counted_receipts !== receipts || doc.data.counted_by !== me.id) {
        if (!me.manager && (doc.data.counts ?? 0) >= 2) return refusal('pos.shift.counted-too-often', 'counted_cash');
        Object.assign(doc.data, { counts: (doc.data.counts ?? 0) + 1, counted_receipts: receipts, counted_by: me.id });
      }
    }
    const changed = { ...doc.data, ...structuredClone(body) };
    if (doctype === 'PosRegister' && 'device' in body) changed.device = fingerprint(body.device);
    if (doctype === 'PosSale') {
      const wrong = this.fillReturn(tenant, changed);
      if (wrong) return wrong;
    }
    doc.data = changed;
    doc.version++;
    return { status: 200, body: FakeServer.view(doc) };
  }

  priceBook(tenant) {
    const { version, content } = this.book;
    if (this.get(tenant, 'PosPriceBook', version)) return problem(409, 'pos.price-book.unchanged', { version });
    return { status: 201, body: FakeServer.view(this.put(tenant, 'PosPriceBook', version, { digest: version, content })) };
  }

  open(tenant, body, me) {
    const register = this.get(tenant, 'PosRegister', body.register);
    const { device } = register.data;   // one that was bound before there were fingerprints still has the name
    if (!device || (device.startsWith('sha256:') ? device : fingerprint(device)) !== fingerprint(body.device)) return refusal('pos.shift.device-other', 'device');
    if (this.all(tenant, 'PosShift').some((s) => s.docstatus === 0 && s.data.register === body.register)) return refusal('pos.shift.already-open', 'register');
    const day = new Date(this.clock() + 7 * 3600_000).toISOString().slice(0, 10);
    const counters = this.receipts(tenant).filter((s) => s.data.register === body.register && s.data.business_date === day).map((s) => Number(s.data.printed_number.split('-')[2]));
    return { status: 201, body: FakeServer.view(this.put(tenant, 'PosShift', `SHF-${++this.sequence}`, { ...body, device: fingerprint(body.device), open_register: body.register, cashier: me.id, store: 'S1', business_date: day, opened_at: new Date(this.clock()).toISOString(),
      first_counter: Math.max(0, ...counters) + 1, takes_cash: true, takes_vietqr: true }, me.id)) };
  }

  close(tenant, name, me) {
    const shift = this.get(tenant, 'PosShift', name);
    if (!shift || this.hidden(shift, me)) return problem(404, 'doc.not-found', {});
    if (shift.docstatus) return refusal('doc.submitted-immutable');
    const receipts = this.receipts(tenant).filter((s) => s.data.shift === name);
    if (shift.data.counted_cash === undefined) return refusal('pos.shift.not-counted', 'counted_cash');
    if (shift.data.counted_receipts !== receipts.length) return refusal('pos.shift.receipts-after-count', 'counted_cash');
    const sum = (amounts) => amounts.reduce((a, b) => a + b, 0);
    const paid = (method) => sum(receipts.flatMap((s) => s.data.payments.filter((p) => p.method === method).map((p) => (s.data.kind === 'Return' ? -p.amount : p.amount))));
    const total = (back) => sum(receipts.filter((s) => (s.data.kind === 'Return') === back).map((s) => s.data.total));
    const cash = paid('Cash');
    const expected = shift.data.opening_cash + cash;
    Object.assign(shift.data, { expected_cash: expected, cash_difference: shift.data.counted_cash - expected, sales_count: receipts.filter((s) => s.data.kind !== 'Return').length,
      returns_count: receipts.filter((s) => s.data.kind === 'Return').length, cash_total: cash, vietqr_total: paid('VietQR'),
      sales_total: total(false), returns_total: total(true),
      drafts: this.all(tenant, 'PosSale').filter((s) => s.docstatus === 0 && s.data.shift === name && (s.data.kind !== 'Return' || s.data.payments.length)).length });
    shift.docstatus = 1;
    delete shift.data.open_register;
    return { status: 200, body: FakeServer.view(shift) };
  }

  sale(tenant, body, me, key, submit, text) {
    if (submit) {
      const held = this.keys.get(`${tenant}/${key}`);
      if (held) return held === text ? { status: 200, headers: { 'Idempotent-Replay': 'true' }, body: FakeServer.view(this.get(tenant, 'PosSale', key)) } : problem(409, 'doc.idempotency.conflict', { doctype: 'PosSale' });
      if (key !== body.receipt_id) throw new Error('the key is not the receipt');
    }
    if (this.get(tenant, 'PosSale', body.receipt_id)) return refusal('doc.already-exists');
    const shift = this.get(tenant, 'PosShift', body.shift);
    const back = body.kind === 'Return';
    if (back && !me.manager) return problem(403, 'pos.return.not-allowed');
    if (!shift || (!me.manager && shift.owner !== me.id)) return refusal('pos.sale.not-your-shift', 'shift');
    if (shift.docstatus && (back || body.late !== true)) return refusal('pos.shift.closed', 'shift');
    const data = structuredClone(body);
    if (back) {
      const wrong = this.fillReturn(tenant, data);
      if (wrong) return wrong;
    }
    if (submit && data.payments.reduce((a, p) => a + p.amount, 0) !== data.total) return refusal('pos.payment.total-differs', 'payments');
    data.lines = data.lines.map((l) => ({ row_id: `row-${++this.sequence}`, ...l }));
    const late = shift.docstatus === 1;
    let number = body.receipt_number;
    if (submit) {
      const taken = (n) => this.receipts(tenant).some((s) => s.data.receipt_number === n);
      if (late) for (let i = 1; number === body.receipt_number || taken(number); i++) number = `${body.receipt_number}-L${i === 1 ? '' : i}`;
      else if (taken(number)) return refusal('pos.sale.receipt-number-taken', 'receipt_number');
    }
    const doc = this.put(tenant, 'PosSale', body.receipt_id, { ...data, kind: body.kind ?? 'Sale', receipt_number: number, printed_number: body.receipt_number, late, register: shift.data.register,
      business_date: shift.data.business_date }, back ? me.id : shift.owner, submit ? 1 : 0);
    if (submit) this.keys.set(`${tenant}/${key}`, text);
    return { status: 201, body: FakeServer.view(doc) };
  }

  fillReturn(tenant, data) {
    const original = this.get(tenant, 'PosSale', data.original);
    if (!original || original.docstatus !== 1) return refusal('pos.return.not-a-sale', 'original');
    const sums = { total: 0, discount: 0, tax: 0 };
    // Each piece has its fixed share, so that all returns together give back what was sold.
    const part = (amount, before, upTo, all) => Math.floor(amount * upTo / all) - Math.floor(amount * before / all);
    for (const line of data.lines) {
      const of = original.data.lines.find((l) => l.row_id === line.original_line && l.item === line.item);
      if (!of) return refusal('pos.return.line-unknown', 'lines[0].original_line');
      const before = this.receipts(tenant).filter((r) => r.data.original === original.name).flatMap((r) => r.data.lines).filter((l) => l.original_line === line.original_line).reduce((a, l) => a + l.quantity, 0);
      if (line.quantity > of.quantity - before) return refusal('pos.return.too-many-pieces', 'lines[0].quantity');
      const share = (amount) => part(amount, before, before + line.quantity, of.quantity);
      Object.assign(line, { unit_price: of.unit_price, options: of.options, promotion: of.promotion, net: share(of.net), tax: share(of.tax ?? 0), tax_rate: of.tax_rate });
      line.discount = of.unit_price * line.quantity - line.net;
      sums.total += line.net; sums.discount += line.discount; sums.tax += line.tax;
    }
    Object.assign(data, sums);
    return null;
  }
}
