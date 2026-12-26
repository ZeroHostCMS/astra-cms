import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const FOLDER = new URL('../../main/resources/META-INF/resources/pos/', import.meta.url);
const CODE = readFileSync(new URL('sw.js', FOLDER), 'utf8');
const SCOPE = 'https://till.test/pos/';

/** A browser as the service worker sees it. */
class Browser {
  caches = new Map();
  pages = new Set();
  version = 'v1';
  online = true;
  requested = [];
  answer = null;      // for a file, instead of the usual

  start() {
    const listeners = {};
    const cacheOf = (name) => {
      if (!this.caches.has(name)) this.caches.set(name, new Map());
      const entries = this.caches.get(name);
      return { match: async (url) => entries.get(url)?.clone(), put: async (url, res) => { entries.set(url, res); } };
    };
    const self = { registration: { scope: SCOPE }, skipWaiting: async () => { }, addEventListener: (type, l) => { listeners[type] = l; },
      clients: { claim: async () => { }, matchAll: async () => [...this.pages].map((id) => ({ id })) } };
    const context = vm.createContext({ self, crypto, Response, URL, TextEncoder, Date, console,
      caches: { open: async (name) => cacheOf(name), keys: async () => [...this.caches.keys()], delete: async (name) => this.caches.delete(name) },
      fetch: async (request) => this.fetch(typeof request === 'string' ? request : request.url) });
    vm.runInContext(CODE, context);
    this.listeners = listeners;
    this.files = vm.runInContext('FILES', context);
  }

  async fetch(url) {
    this.requested.push(url);
    if (!this.online) throw new TypeError('network');
    const file = url.slice(SCOPE.length).replace(/\?.*/, '') || './';
    const type = file === './' ? 'text/html' : file.endsWith('.js') ? 'text/javascript' : file.endsWith('.css') ? 'text/css' : 'application/octet-stream';
    return this.answer?.(file) ?? new Response(`${file} ${this.version}`, { headers: { 'Content-Type': type } });
  }

  async fire(type, event = {}) {
    let work;
    this.listeners[type]({ waitUntil: (p) => { work = p; }, ...event });
    await work;
  }

  /** What a page that asks for newer files is told. */
  async update(id = 'any') {
    const told = [];
    await this.fire('message', { data: 'update', source: { id, postMessage: (m) => told.push(m) } });
    return told;
  }

  /** What a page gets for {@code file}: its text, or undefined when the service worker leaves it alone. */
  async get(url, { page, opens = false, method = 'GET' } = {}) {
    let answer;
    if (opens) this.pages.add(page);
    this.listeners.fetch({ request: { url: new URL(url, SCOPE).href, method, mode: opens ? 'navigate' : 'cors' }, clientId: opens ? '' : page, resultingClientId: opens ? page : '',
      respondWith: (p) => { answer = p; } });
    return answer && (await answer).text();
  }
}

async function installed() {
  const browser = new Browser();
  browser.start();
  await browser.fire('install');
  return browser;
}

test('the list holds every file of the folder and no other', () => {
  const browser = new Browser();
  browser.start();
  const folder = readdirSync(FOLDER);
  const served = folder.filter((f) => f !== 'sw.js').map((f) => (f === 'index.html' ? './' : f));
  assert.deepEqual(served.filter((f) => !browser.files.includes(f)), [], 'missing without a connection');
  // One file too many and nothing is kept at all. Without its screen the till is only a library, and the list is of no use.
  if (folder.includes('index.html')) assert.deepEqual([...browser.files].filter((f) => !served.includes(f)), [], 'not there');
});

test('the till opens without a connection, also at the address that the sign-in comes back to', async () => {
  const browser = await installed();
  browser.online = false;
  assert.equal(await browser.get('./', { page: 'a', opens: true }), './ v1');
  assert.equal(await browser.get('./?code=x&state=y', { page: 'b', opens: true }), './ v1');
  assert.equal(await browser.get('till.js', { page: 'a' }), 'till.js v1');
});

test('an open page keeps its version, and the next one has the new files', async () => {
  const browser = await installed();
  await browser.get('./', { page: 'old', opens: true });
  browser.version = 'v2';
  await browser.update();
  assert.equal(await browser.get('till.js', { page: 'old' }), 'till.js v1');
  await browser.get('./', { page: 'new', opens: true });
  assert.equal(await browser.get('till.js', { page: 'new' }), 'till.js v2');
  // Also after the browser has stopped the service worker and starts it again.
  browser.start();
  assert.equal(await browser.get('outbox.js', { page: 'old' }), 'outbox.js v1');
});

test('a page is told when newer files than its own are on the device, and never otherwise', async () => {
  const browser = await installed();
  await browser.get('./', { page: 'old', opens: true });
  assert.deepEqual(await browser.update('old'), []);
  browser.version = 'v2';
  assert.deepEqual(await browser.update('old'), ['new-files']);
  browser.online = false;
  assert.deepEqual(await browser.update('old'), ['new-files'], 'they are there, whatever the connection does');
  await browser.get('./', { page: 'new', opens: true });
  assert.deepEqual(await browser.update('new'), [], 'or it would reload for ever');
  // Opened before there was a service worker: from then on it is one with the files of that moment.
  assert.deepEqual(await browser.update('first'), []);
  browser.online = true;
  browser.version = 'v3';
  assert.deepEqual(await browser.update('first'), ['new-files']);
});

test('a page from the cache has the policy of the server, and a changed policy makes a new set', async () => {
  const browser = new Browser();
  let policy = "connect-src 'self' https://id.test/";
  browser.answer = (file) => (file === './' ? new Response('page', { headers: { 'Content-Type': 'text/html', 'Content-Security-Policy': policy } }) : null);
  browser.start();
  await browser.fire('install');
  const kept = async (page) => {
    let answer;
    browser.pages.add(page);
    browser.listeners.fetch({ request: { url: SCOPE, method: 'GET', mode: 'navigate' }, clientId: '', resultingClientId: page, respondWith: (p) => { answer = p; } });
    return (await answer).headers.get('Content-Security-Policy');
  };
  assert.equal(await kept('a'), policy);
  policy = "connect-src 'self' https://moved.test/";
  assert.deepEqual(await browser.update('a'), ['new-files']);
  assert.equal(await kept('b'), policy);
});

test('files that no page has any more are deleted', async () => {
  const browser = await installed();
  await browser.get('./', { page: 'old', opens: true });
  const realNow = Date.now;
  browser.version = 'v2';
  browser.pages.clear();
  try {
    Date.now = () => realNow() + 3600_000;
    await browser.update();
  } finally {
    Date.now = realNow;
  }
  assert.equal([...browser.caches.keys()].filter((k) => k.startsWith('astra-pos-files-')).length, 1);
});

test('a set that is incomplete, mixed or not from the server is never used', async () => {
  const browser = await installed();
  const stillOld = async () => {
    await browser.update();
    await browser.get('./', { page: 'p', opens: true });
    assert.equal(await browser.get('till.js', { page: 'p' }), 'till.js v1');
  };
  browser.version = 'v2';
  browser.answer = (file) => (file === 'outbox.js' ? new Response('gone', { status: 404 }) : null);
  await stillOld();
  browser.answer = () => new Response('<html>Wi-Fi', { headers: { 'Content-Type': 'text/html' } });
  await stillOld();
  let n = 0;
  browser.answer = (file) => (file === 'till.js' ? new Response(`till.js from server ${n++}`, { headers: { 'Content-Type': 'text/javascript' } }) : null);
  await stillOld();
});

test('nothing but the files of the till goes through it', async () => {
  const browser = await installed();
  for (const url of ['/api/doc/PosSale', '/api/iam/me', 'https://id.test/token', 'unknown.png', 'sw.js']) assert.equal(await browser.get(url, { page: 'a' }), undefined, url);
  assert.equal(await browser.get('./', { page: 'a', method: 'POST' }), undefined);
  assert.ok(browser.requested.every((url) => url.startsWith(SCOPE)));
  const kept = [...browser.caches].flatMap(([, entries]) => [...entries.keys()]);
  assert.ok(kept.every((url) => url.startsWith(SCOPE) && !url.includes('?')));
});
