// Drives the point of sale the way tills do and writes report.md and raw.json. Started by run.sh.
//
// Each menu size has a tenant of its own with one store and one warehouse, and the repeats take turns between the
// tenants and the numbers of senders, so that a change in the load of the machine does not look like a difference
// between them.
//
// A sale is one request and has two lines: a drink made from coffee beans and milk, and a bottle taken from stock. So
// every sale takes from the same two ingredients, as in a real café, and sales wait for each other there. A sender is a
// till with a shift of its own that sends the next sale as soon as the last one is answered: no till with a person at it
// is that fast. Every answer is checked: saved, submitted, and priced by the server as the sender priced it.
// After every measurement the stock has to be less by what was sold.
//
// Times are those of the client on the same machine, from sending a request to the last byte of the answer.
import http from 'node:http';
import { randomBytes } from 'node:crypto';
import { writeFileSync } from 'node:fs';
import { loadavg } from 'node:os';

const [BASE, KEYCLOAK, OUT, ...settings] = process.argv.slice(2);
const [MENUS, SENDERS, SHIFTS, [REPEATS], [SECONDS]] = settings.map((s) => s.trim().split(/\s+/).map(Number));
const TENANTS = ['saigon-express', 'hanoi-express'];   // the two tenants of the demo realm that the user demo is admin of
if (MENUS.length > TENANTS.length) throw new Error(`at most ${TENANTS.length} menus`);
if (Math.min(...MENUS) < 20) throw new Error('a menu has at least 20 items');   // or there are not ten drinks to change the price of
const OPENING = 1_000_000, VAT = 8, BEANS = 10_000;

const agent = new http.Agent({ keepAlive: true, maxSockets: 64 });
let token, tokenUntil = 0;

function send(method, url, headers, body) {
  return new Promise((resolve, reject) => {
    const start = performance.now();
    const request = http.request(url, { method, agent, headers }, (answer) => {
      const chunks = [];
      answer.on('data', (c) => chunks.push(c));
      answer.on('error', reject);
      answer.on('end', () => {
        const bytes = Buffer.concat(chunks);
        resolve({ status: answer.statusCode, ms: performance.now() - start, bytes: bytes.length, encoding: answer.headers['content-encoding'] ?? null, text: bytes.toString() });
      });
    });
    request.on('error', reject);
    request.end(body);
  });
}

/** Before every measurement, so that no token ends during one. */
async function signIn() {
  if (Date.now() < tokenUntil) return;
  const answer = await send('POST', `${KEYCLOAK}/protocol/openid-connect/token`, { 'Content-Type': 'application/x-www-form-urlencoded' },
    new URLSearchParams({ grant_type: 'password', client_id: 'astra-dev-cli', scope: 'openid', username: 'demo', password: 'Astra@123' }).toString());   // of the demo realm
  if (answer.status !== 200) throw new Error(`sign-in: ${answer.status} ${answer.text}`);
  const { access_token, expires_in } = JSON.parse(answer.text);
  token = access_token;
  tokenUntil = Date.now() + (expires_in / 2) * 1000;
}

function call(tenant, method, path, body, headers = {}) {
  return send(method, `${BASE}/api/doc/${path}`, { Authorization: `Bearer ${token}`, 'X-Astra-Tenant': tenant, 'Content-Type': 'application/json', ...headers },
    body === undefined ? undefined : JSON.stringify(body));
}

async function ok(tenant, method, path, body, headers) {
  const answer = await call(tenant, method, path, body, headers);
  if (answer.status !== 200 && answer.status !== 201) throw new Error(`${tenant} ${method} ${path}: ${answer.status} ${answer.text.slice(0, 500)}`);
  return Object.assign(answer, { doc: JSON.parse(answer.text) });
}

// --- Data ---

async function seed(shop) {
  const add = async (doctype, ...docs) => { for (const doc of docs) await ok(shop.tenant, 'POST', doctype, doc); };
  await add('Company', { legal_name: 'Synthetic company', tax_code: '0000000000', address: 'x', tax_method: 'Deduction' });
  await add('Store', { code: 'BENCH', title: 'Synthetic store', address: 'x' });
  await add('Warehouse', { code: 'BAR', title: 'Bar', store: 'BENCH' });
  await add('UoM', ...[['L', true], ['ML', true], ['KG', true], ['G', true], ['CUP', false], ['BOTTLE', false]].map(([code, fractions]) => ({ code, title: code, allow_fractions: fractions })));
  await add('TaxCategory', { code: 'VAT8', receipt_label: 'VAT', rate_percent: VAT });
  await add('ItemGroup', ...['COFFEE', 'BOTTLES', 'INGREDIENTS'].map((code, i) => ({ code, title: code, sort_order: i + 1 })));
  await add('Item', { code: 'MILK', title: 'Milk', group: 'INGREDIENTS', stock_unit: 'L', stocked: true, units: [{ unit: 'ML', factor: 0.001 }] },
    { code: 'BEANS', title: 'Beans', group: 'INGREDIENTS', stock_unit: 'KG', stocked: true, units: [{ unit: 'G', factor: 0.001 }] });
  await add('ModifierGroup', { code: 'SIZE', title: 'Size', min_choices: 1, applies_to: [{ group: 'COFFEE' }],
    options: [{ code: 'M', title: 'Medium' }, { code: 'L', title: 'Large', price_change: 10_000, size: 'L' }] });
  for (let n = 1; n <= shop.menu; n++) {   // six drinks to four bottles
    const drink = n % 10 < 6, code = `${drink ? 'CF' : 'BT'}${String(n).padStart(3, '0')}`, price = (drink ? 30_000 : 10_000) + (n % 20) * 1000;
    await add('Item', { code, title: `Synthetic item number ${n}`, group: drink ? 'COFFEE' : 'BOTTLES', stock_unit: drink ? 'CUP' : 'BOTTLE', stocked: !drink, sellable: true, sale_price: price, tax_category: 'VAT8' });
    if (drink) {
      for (const [size, grams, ml] of [['', 18, 200], ['L', 25, 300]]) {
        await add('Recipe?submit=true', { item: code, size, ingredients: [{ item: 'BEANS', quantity: grams, unit: 'G' }, { item: 'MILK', quantity: ml, unit: 'ML' }] });
      }
    }
    (drink ? shop.drinks : shop.bottles).push({ code, price });
  }
  await add('Account', ...['152 Asset', '1111 Asset', '112 Asset', '1381 Asset', '3381 Liability', '331 Liability', '33311 Liability', '511 Income', '632 Expense', '642 Expense']
    .map((a) => a.split(' ')).map(([account_number, root_type]) => ({ account_number, account_name: account_number, root_type })));
  await add('InventoryAccounts', { inventory_account: '152', cost_of_goods_sold: '632', receipt_counterpart: '331', issue_expense: '642', count_shortage: '1381', count_surplus: '3381' });
  await add('PosAccounts', { cash: '1111', bank: '112', revenue: '511', vat_payable: '33311', cash_shortage: '1381', cash_surplus: '3381', difference_limit: 0 });
  await add('StockEntry?submit=true', { purpose: 'Receipt', warehouse: 'BAR', items: [{ item: 'MILK', qty: 100_000, unit: 'L', unit_cost: 32_000 }, { item: 'BEANS', qty: BEANS, unit: 'KG', unit_cost: 250_000 },
    ...shop.bottles.map(({ code }) => ({ item: code, qty: 100_000, unit: 'BOTTLE', unit_cost: 4_000 }))] });
}

/** Asks for the version to sell with, as a till does. When the menu has changed, this stores the new book. */
async function currentBook(tenant) {
  const answer = await call(tenant, 'POST', 'PosPriceBook', {});
  const body = JSON.parse(answer.text);
  if (answer.status === 201) return { version: body.name, answer };
  if (answer.status === 409 && body.code === 'pos.price-book.unchanged') return { version: body.params.version, answer };
  throw new Error(`price book: ${answer.status} ${answer.text.slice(0, 500)}`);
}

let registers = 0;
async function openShift(shop) {
  const register = `R${++registers}`;
  await ok(shop.tenant, 'POST', 'PosRegister', { receipt_prefix: register, title: register, store: 'BENCH', warehouse: 'BAR', device: register });
  const { doc } = await ok(shop.tenant, 'POST', 'PosShift', { register, device: register, opening_cash: OPENING });
  return { name: doc.name, start: `${register}-${doc.data.business_date.slice(2).replaceAll('-', '')}-`, counter: 0, cash: 0 };
}

const aSecond = () => new Promise((resolve) => setTimeout(resolve, 1100));   // times of shifts and sales have whole seconds, and no sale may be older than its shift

/** The beans that are left are those that were not sold: every sale so far has moved the stock. */
async function checkStock(shop) {
  const answer = await send('GET', `${BASE}/api/stock/balances?warehouse=BAR&item=BEANS`, { Authorization: `Bearer ${token}`, 'X-Astra-Tenant': shop.tenant });
  const left = answer.status === 200 ? Number(JSON.parse(answer.text)[0]?.qty) : NaN;
  if (!(Math.abs(BEANS - shop.grams / 1000 - left) < 0.0001)) throw new Error(`${shop.grams} g of beans were sold, and the stock is ${answer.status} ${answer.text.slice(0, 300)}`);
}

function receiptId() {   // a UUIDv7
  const b = randomBytes(16);
  b.writeUIntBE(Date.now(), 0, 6);
  b[6] = 0x70 | (b[6] & 0x0f);
  b[8] = 0x80 | (b[8] & 0x3f);
  return b.toString('hex').replace(/^(.{8})(.{4})(.{4})(.{4})/, '$1-$2-$3-$4-');
}

const pick = (list) => list[Math.floor(Math.random() * list.length)];
const line = (item, price, options) => ({ item, ...(options && { options }), quantity: 1, unit_price: price, discount: 0, net: price, tax_rate: VAT, tax: Math.round(price * VAT / (100 + VAT)) });

async function sell(shop, shift) {
  const drink = pick(shop.drinks), bottle = pick(shop.bottles), large = Math.random() < 0.5;
  const lines = [line(drink.code, drink.price + (large ? 10_000 : 0), `SIZE:${large ? 'L' : 'M'}`), line(bottle.code, bottle.price)];
  const total = lines[0].net + lines[1].net, id = receiptId();
  const sale = { receipt_id: id, receipt_number: shift.start + String(++shift.counter).padStart(4, '0'), shift: shift.name, device_time: new Date().toISOString().replace(/\.\d+/, ''),
    clock_offset: 0, price_book: shop.version, lines, total, payments: [{ method: 'Cash', amount: total, tendered: total }] };
  const answer = await ok(shop.tenant, 'POST', 'PosSale?submit=true', sale, { 'Idempotency-Key': id });
  if (answer.doc.docstatus !== 1 || answer.doc.data.price_check !== 'OK') throw new Error(`not sold as expected: ${answer.text.slice(0, 800)}`);
  shift.cash += total;
  shop.grams += large ? 25 : 18;
  return answer.ms;
}

// --- Measurements ---

const sorted = (values) => [...values].sort((a, b) => a - b);
const percentile = (values, p) => sorted(values)[Math.max(0, Math.ceil(values.length * p) - 1)];

async function sales(shop, senders, seconds) {
  await signIn();
  const shifts = [];
  for (let n = 0; n < senders; n++) shifts.push(await openShift(shop));
  await aSecond();
  const times = [], start = performance.now(), end = start + seconds * 1000;
  await Promise.all(shifts.map(async (shift) => { while (performance.now() < end) times.push(await sell(shop, shift)); }));
  const seconds_taken = (performance.now() - start) / 1000;
  await checkStock(shop);
  return { menu: shop.menu, senders, sales: times.length, per_second: times.length / seconds_taken, p50: percentile(times, 0.5), p95: percentile(times, 0.95), max: Math.max(...times), load: loadavg()[0] };
}

async function book(shop) {
  await signIn();
  const unchanged = [], whole = [], changed = [];
  let last;
  for (let n = 0; n < 20; n++) {
    unchanged.push((await currentBook(shop.tenant)).answer.ms);
    whole.push((last = await ok(shop.tenant, 'GET', `PosPriceBook/${shop.version}`)).ms);
  }
  for (const item of shop.drinks.slice(0, 10)) {   // somebody changed a price: the first till that asks has the new book made and stored
    item.price += 1000;
    await ok(shop.tenant, 'PUT', `Item/${item.code}`, { sale_price: item.price });
    const { version, answer } = await currentBook(shop.tenant);
    if (answer.status !== 201) throw new Error('the changed menu has no new book');
    shop.version = version;
    changed.push(answer.ms);
  }
  const zipped = await call(shop.tenant, 'GET', `PosPriceBook/${shop.version}`, undefined, { 'Accept-Encoding': 'gzip' });
  return { menu: shop.menu, bytes: last.bytes, gzip_bytes: zipped.encoding === 'gzip' ? zipped.bytes : null, load: loadavg()[0],
    ...Object.fromEntries(Object.entries({ unchanged, whole, changed }).flatMap(([name, t]) => [[`${name}_p50`, percentile(t, 0.5)], [`${name}_max`, Math.max(...t)]])) };
}

async function close(shop, count) {
  await signIn();
  const shift = await openShift(shop);
  await aSecond();
  await Promise.all([1, 2, 3, 4].map(async () => { while (shift.counter < count) await sell(shop, shift); }));
  await signIn();
  await checkStock(shop);
  const counted = await ok(shop.tenant, 'PUT', `PosShift/${shift.name}`, { counted_cash: OPENING + shift.cash });
  const closed = await ok(shop.tenant, 'POST', `PosShift/${shift.name}/submit`);
  if (closed.doc.docstatus !== 1 || counted.doc.data.counted_receipts !== count) throw new Error(`not closed as expected: ${closed.text.slice(0, 800)}`);
  return { sales: count, count_ms: counted.ms, close_ms: closed.ms, load: loadavg()[0] };
}

// --- Run ---

const say = (text) => console.log(`${new Date().toTimeString().slice(0, 8)} ${text}`);
const raw = { sales: [], book: [], close: [] };
async function measured(kind, run) {
  const result = await run;
  raw[kind].push(result);
  say(`${kind}: ${Object.entries(result).map(([k, v]) => `${k}=${typeof v === 'number' ? Math.round(v * 10) / 10 : v}`).join(' ')}`);
}

await signIn();
const shops = MENUS.map((menu, i) => ({ tenant: TENANTS[i], menu, drinks: [], bottles: [], version: null, grams: 0 }));
for (const shop of shops) {
  say(`data for a menu of ${shop.menu} items`);
  await seed(shop);
  shop.version = (await currentBook(shop.tenant)).version;
}
say('warming up, not counted');
for (const shop of shops) {
  await sales(shop, 4, 30);
  await book(shop);
}
for (let r = 0; r < REPEATS; r++) for (const shop of shops) await measured('book', book(shop));
for (let r = 0; r < REPEATS; r++) for (const senders of SENDERS) for (const shop of shops) await measured('sales', sales(shop, senders, SECONDS));
for (let r = 0; r < REPEATS; r++) for (const count of SHIFTS) await measured('close', close(shops[0], count));
agent.destroy();

// --- Report: the middle repeat, and in brackets the lowest and the highest one ---

const digits = (v) => (v >= 100 ? v.toFixed(0) : v.toFixed(1));
function spread(rows, field) {
  const values = sorted(rows.map((r) => r[field]));
  return `${digits(percentile(values, 0.5))} (${digits(values[0])}–${digits(values.at(-1))})`;
}
const report = [`${REPEATS} repeats: the middle one, and in brackets the lowest and the highest. Times in ms.`, '',
  '| Items in the menu | Senders | Sales per second | 50 % | 95 % |', '| ---: | ---: | ---: | ---: | ---: |'];
for (const menu of MENUS) {
  for (const senders of SENDERS) {
    const rows = raw.sales.filter((r) => r.menu === menu && r.senders === senders);
    report.push(`| ${menu} | ${senders} | ${spread(rows, 'per_second')} | ${spread(rows, 'p50')} | ${spread(rows, 'p95')} |`);
  }
}
report.push('', '| Items in the menu | Size, KB | Compressed, KB | Menu unchanged | Whole book | New book after a changed price |', '| ---: | ---: | ---: | ---: | ---: | ---: |');
for (const menu of MENUS) {
  const rows = raw.book.filter((r) => r.menu === menu);
  report.push(`| ${menu} | ${digits(rows[0].bytes / 1000)} | ${rows[0].gzip_bytes ? digits(rows[0].gzip_bytes / 1000) : 'not compressed'} | ${spread(rows, 'unchanged_p50')} | ${spread(rows, 'whole_p50')} | ${spread(rows, 'changed_p50')} |`);
}
report.push('', '| Sales in the shift | Saving the count | Closing |', '| ---: | ---: | ---: |');
for (const count of SHIFTS) {
  const rows = raw.close.filter((r) => r.sales === count);
  report.push(`| ${count} | ${spread(rows, 'count_ms')} | ${spread(rows, 'close_ms')} |`);
}
writeFileSync(`${OUT}/raw.json`, `${JSON.stringify(raw, null, 1)}\n`);
writeFileSync(`${OUT}/report.md`, `${report.join('\n')}\n`);
console.log(report.join('\n'));
