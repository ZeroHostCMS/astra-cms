// Keeps the files of the till, so that it opens without a connection. It keeps nothing else: no answer of the server, no
// token, no sale.
//
// The files are kept as whole sets. A page gets all of its files from the set that was the newest when it was opened, so
// a new version of the till never reaches a page that is already selling; the next time it is opened, it is the new one.
'use strict';

/** Every file of the till, `./` being index.html. A test compares the list with the folder. */
const FILES = ['./', 'api.js', 'app.js', 'apple-touch-icon.png', 'browser.js', 'cart.js', 'draft.js', 'errors.js', 'icon-192.png', 'icon-512.png',
  'icon-maskable-512.png', 'icon.svg', 'manifest.webmanifest', 'outbox.js', 'pos.css', 'pricing.js', 'print.js', 'qr.js', 'receipts.js',
  'screen-close.js', 'screen-options.js', 'screen-pay.js', 'screen-receipt.js', 'screen-receipts.js', 'screen-return.js', 'screen-sell.js',
  'screen-start.js', 'screen-status.js', 'session.js', 'store.js', 'texts.js', 'till-texts.js', 'till.js', 'ui.js', 'values.js', 'vietqr.js'];

const SET = 'astra-pos-files-';
/** Which set is the newest, and which one each open page has. */
const NOTES = 'astra-pos-notes';
/** A page that is just being opened may not be listed among the open ones yet. */
const OPENING = 5 * 60_000;

const here = (file) => new URL(file, self.registration.scope).href;

/** Notes are changed one after the other. */
let line = Promise.resolve();
function noted(change) {
  const result = line.then(async () => {
    const cache = await caches.open(NOTES);
    const stored = await cache.match(here('notes'));
    const notes = stored ? await stored.json() : { newest: null, pages: {} };
    const answer = change ? await change(notes) : undefined;
    if (change) await cache.put(here('notes'), new Response(JSON.stringify(notes)));
    return answer ?? notes;
  });
  line = result.catch(() => { });
  return result;
}

/** What the page may load, as the server says it: a page from the cache must be as well protected as one from the server. */
const POLICY = 'Content-Security-Policy';

const KIND = { js: 'javascript', css: 'css' };

/** All files as the server has them now, with a digest of their content; an error when one is not what it should be. */
async function download() {
  const files = await Promise.all(FILES.map(async (file) => {
    const res = await fetch(here(file), { cache: 'reload', redirect: 'error' });
    const type = res.headers.get('Content-Type') ?? '';
    const wanted = file === './' ? 'html' : KIND[file.split('.').pop()];
    if (!res.ok || (wanted && !type.includes(wanted))) throw new Error(`no such file: ${file}`);
    return { file, type, policy: res.headers.get(POLICY), body: await res.arrayBuffer() };
  }));
  const digests = await Promise.all(files.map(async (f) => hex(await crypto.subtle.digest('SHA-256', f.body))));
  const digest = hex(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(files.map((f, i) => `${f.file} ${digests[i]} ${f.policy ?? ''}`).join('\n'))));
  return { files, digest };
}

const hex = (buffer) => [...new Uint8Array(buffer)].map((b) => b.toString(16).padStart(2, '0')).join('');

let updating = null;

function update() {
  updating ??= (async () => {
    const { files, digest } = await download();
    const { newest } = await noted();
    if (newest !== SET + digest) {
      // While a new version is rolled out, some files may come from a server with the old one. Two equal looks rule that out
      // well enough; otherwise the next update tries again.
      if ((await download()).digest !== digest) throw new Error('the files are being changed');
      const cache = await caches.open(SET + digest);
      await Promise.all(files.map((f) => cache.put(here(f.file), new Response(f.body, { headers: { 'Content-Type': f.type, ...(f.policy ? { [POLICY]: f.policy } : {}) } }))));
      await noted((notes) => { notes.newest = SET + digest; });   // only a set that is complete becomes the newest
    }
    await tidy();
  })().finally(() => { updating = null; });
  return updating;
}

/** Tells a page when it was opened with older files than the newest. One that has no set yet was opened before there was any. */
async function compare(page) {
  if (!page) return;   // it has gone meanwhile
  const { newest, pages } = await noted((notes) => {
    if (notes.newest) notes.pages[page.id] ??= { set: notes.newest, at: Date.now() };
    return notes;
  });
  if (newest && pages[page.id].set !== newest) page.postMessage('new-files');
}

/** Deletes the sets that no open page has. */
async function tidy() {
  const open = new Set((await self.clients.matchAll({ type: 'window', includeUncontrolled: true })).map((c) => c.id));
  const { newest, pages } = await noted((notes) => {
    for (const [id, page] of Object.entries(notes.pages)) if (!open.has(id) && Math.abs(Date.now() - page.at) > OPENING) delete notes.pages[id];
  });
  const used = new Set([newest, ...Object.values(pages).map((p) => p.set)]);
  for (const name of await caches.keys()) if (name.startsWith(SET) && !used.has(name)) await caches.delete(name);
}

self.addEventListener('install', (event) => {
  event.waitUntil(update().then(() => self.skipWaiting()));   // safe while a page is open: it keeps its set
});

self.addEventListener('activate', (event) => { event.waitUntil(self.clients.claim()); });

self.addEventListener('message', (event) => {
  // Without a connection there is nothing to update, but newer files may be here already.
  if (event.data === 'update') event.waitUntil(update().catch(() => { }).then(() => compare(event.source)));
});

self.addEventListener('fetch', (event) => {
  const { request } = event;
  if (request.method !== 'GET' || !request.url.startsWith(self.registration.scope)) return;
  const path = request.url.slice(self.registration.scope.length).replace(/[?#].*$/, '');
  const file = path === '' || path === 'index.html' ? './' : path;
  if (FILES.includes(file)) event.respondWith(serve(event, file));
});

async function serve(event, file) {
  try {
    const opens = event.request.mode === 'navigate' && event.resultingClientId;
    const notes = await noted(opens ? (n) => { if (n.newest) n.pages[event.resultingClientId] = { set: n.newest, at: Date.now() }; return n; } : undefined);
    const set = opens ? notes.newest : notes.pages[event.clientId]?.set ?? notes.newest;
    const kept = set && await (await caches.open(set)).match(here(file));
    if (kept) return kept;
  } catch { /* a cache that cannot be read must not keep the till from opening */ }
  return fetch(event.request);
}
