// Order traffic through the layered pricing, for scripts/bench/plugin-tiers/run-cluster.sh.
// Each iteration creates one CustomerOrder (priced on create: rules, PricingRule, customer plugin) and submits it
// (waybill, ledger posting, pickup slot, one transaction). Arrival rate is fixed, so a slow server shows up as
// dropped iterations instead of a quietly lower load.
//   k6 run -e BASE=http://localhost:8080 -e RATE=20 -e DURATION=60s orders.js
// Env: TENANT (saigon-express) AS (demo) DEMO_PASSWORD CUSTOMER (C010, or a comma list) RATE DURATION
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE = (__ENV.BASE || 'http://localhost:8080').replace(/\/$/, '');
const TENANT = __ENV.TENANT || 'saigon-express';
const USER = __ENV.AS || 'demo';
const PASSWORD = __ENV.DEMO_PASSWORD || 'Astra@123';
const RATE = Number(__ENV.RATE || 10);
const DURATION = __ENV.DURATION || '60s';
const CUSTOMERS = (__ENV.CUSTOMER || 'C010').split(',');
const ZONES = ['Same city', 'Domestic', 'Domestic', 'Remote'];

export const options = {
  scenarios: {
    orders: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      // About as many VUs as orders in flight (an order takes ~50 ms), not RATE x 4: every VU keeps its own keep-alive
      // connection, and hundreds of idle ones overflow the k3d load balancer (nginx, 1,024 worker connections), which
      // then closes connections and shows up as EOF errors that have nothing to do with the server.
      preAllocatedVUs: Math.max(20, Math.ceil(RATE / 2)),
      maxVUs: Math.max(100, RATE * 5),
    },
  },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  thresholds: { order_failed: ['count>=0'], order_ok: ['count>=0'] },
};

const ok = new Counter('order_ok');
const failed = new Counter('order_failed');
const lifecycle = new Trend('order_lifecycle_ms', true);
const createMs = new Trend('step_create_ms', true);
const submitMs = new Trend('step_submit_ms', true);
const byPod = new Counter('served_by_pod');

let token = null;
let expiresAt = 0;
let issuer = null;

function fetchToken() {
  if (!issuer) {
    const cfg = http.get(`${BASE}/api/iam/config`, { tags: { name: 'setup' } });
    if (cfg.status !== 200) return null;
    issuer = cfg.json('issuer');
  }
  const r = http.post(`${issuer}/protocol/openid-connect/token`,
    { grant_type: 'password', client_id: 'astra-dev-cli', scope: 'openid', username: USER, password: PASSWORD },
    { tags: { name: 'token' } });
  if (r.status !== 200) return null;
  return { token: r.json('access_token'), expiresAt: Date.now() + (r.json('expires_in') - 30) * 1000 };
}

// One sign-in for the whole run, shared by every VU: the load must measure the order path, not Keycloak hashing a
// password for each new VU. A VU signs in again on its own only after the shared token has expired (long runs), and a
// failed fetch (server restarting) counts as a failed order instead of crashing the VU.
export function setup() {
  return fetchToken();
}

function auth(shared) {
  if (token && Date.now() < expiresAt) return token;
  if (shared && Date.now() < shared.expiresAt) {
    token = shared.token;
    expiresAt = shared.expiresAt;
    return token;
  }
  const t = fetchToken();
  if (!t) return null;
  token = t.token;
  expiresAt = t.expiresAt;
  return token;
}

function headers() {
  return { Authorization: `Bearer ${token}`, 'X-Astra-Tenant': TENANT, 'Content-Type': 'application/json' };
}

function fail(step, res) {
  failed.add(1, { step, status: String(res.status) });
  const body = (res.body || '').toString().slice(0, 160).replace(/\s+/g, ' ');
  console.error(`${new Date().toISOString()} FAIL ${step} ${res.status} ${res.headers['X-Astra-Pod'] || '-'} ${body}`);
}

export default function (shared) {
  const started = Date.now();
  if (!auth(shared)) {
    failed.add(1, { step: 'token', status: '0' });
    console.error(`${new Date().toISOString()} FAIL token - no access token`);
    return;
  }
  const order = {
    customer: CUSTOMERS[Math.floor(Math.random() * CUSTOMERS.length)],
    receiver_name: 'Khách benchmark', receiver_phone: '0901234567', receiver_address: '1 Lê Lợi',
    zone: ZONES[Math.floor(Math.random() * ZONES.length)], service: Math.random() < 0.2 ? 'Express' : 'Standard',
    weight_kg: Math.round((0.5 + Math.random() * 4) * 10) / 10,
    cod_amount: Math.random() < 0.5 ? 0 : (1 + Math.floor(Math.random() * 20)) * 50000,
    length_cm: 30, width_cm: 20, height_cm: 15,
  };
  const c = http.post(`${BASE}/api/doc/CustomerOrder`, JSON.stringify(order), { headers: headers(), tags: { name: 'create' } });
  createMs.add(c.timings.duration);
  byPod.add(1, { pod: c.headers['X-Astra-Pod'] || '-' });
  if (!check(c, { 'create 201': (r) => r.status === 201 })) return fail('create', c);
  const name = c.json('name');
  const s = http.post(`${BASE}/api/doc/CustomerOrder/${name}/submit`, null, { headers: headers(), tags: { name: 'submit' } });
  submitMs.add(s.timings.duration);
  if (!check(s, { 'submit 200': (r) => r.status === 200 })) return fail('submit', s);
  ok.add(1);
  lifecycle.add(Date.now() - started);
}
