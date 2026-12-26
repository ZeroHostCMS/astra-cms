// The page of the till as the server sends it, content policy included, with the fake server of the tests behind the real
// till.js. What goes wrong on the way is set from outside.
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { extname } from 'node:path';
import { fakeBook } from '../../astra-apps/pos/src/test/js/fake-menu.js';
import { FakeServer } from '../../astra-apps/pos/src/test/js/fake-server.js';

const root = new URL('../../', import.meta.url);
const pos = new URL('astra-apps/pos/src/main/resources/META-INF/resources/pos/', root);
const TYPES = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.webmanifest': 'application/manifest+json' };
const HEADERS = { authorization: 'Authorization', 'x-astra-tenant': 'X-Astra-Tenant', 'if-match': 'If-Match', 'idempotency-key': 'Idempotency-Key' };

export async function serveRealTill() {
  const server = new FakeServer(() => Date.now());
  const { version, fetchedAt, old, ...content } = fakeBook();
  server.book = { version: 'book-9', content };
  const settings = await readFile(new URL('astra-server/src/main/resources/application.yml', root), 'utf8');
  const policy = /Content-Security-Policy: "(.*)"/.exec(settings)[1];

  const world = {
    server,
    who: 'mai',          // signs in next: mai is a manager, an and binh are cashiers
    down: false,
    hold: '', gone: '',  // a file that never arrives, and one that is refused
    /** What happens to a request for a receipt: null, 'lost' (never arrived), 'unanswered' (saved, then the connection breaks), or an answer. */
    fault: () => null,
    receipts: () => server.receipts(),
    returns: () => server.receipts().filter((r) => r.data.kind === 'Return'),
    /** Sends a file that was held back after all. */
    async release() {
      const name = world.hold;
      world.hold = '';
      const body = await readFile(new URL(name, pos));
      for (const response of held.splice(0)) response.writeHead(200, { 'content-type': TYPES[extname(name)] }).end(body);
    },
    close() { http.close(); http.closeAllConnections(); },
  };
  const held = [];

  const http = createServer(async (request, response) => {
    const url = new URL(request.url, origin);
    let body = '';
    for await (const chunk of request) body += chunk;
    if (world.down) return request.socket.destroy();
    const json = (status, value) => response.writeHead(status, { 'content-type': 'application/json', Date: new Date().toUTCString() }).end(JSON.stringify(value));
    const headers = Object.fromEntries(Object.entries(request.headers).map(([name, value]) => [HEADERS[name] ?? name, value]));
    const answer = () => server.answer({ url: url.href, path: url.pathname, query: url.searchParams, method: request.method, headers, body: body || undefined });
    const send = async (made) => { const r = server.response(made); response.writeHead(r.status, Object.fromEntries(r.headers)).end(await r.text()); };

    if (url.pathname === '/api/iam/config') return json(200, { issuer: `${origin}/id/realms/astra`, posClientId: 'astra-pos' });
    if (url.pathname.startsWith('/api/doc/PosSale')) {
      const fault = world.fault({ method: request.method, submits: url.searchParams.has('submit') });
      if (fault === 'unanswered') answer();
      if (typeof fault === 'string') { world.down = true; return request.socket.destroy(); }
      if (fault) return json(fault.status, fault.body);
    }
    if (url.pathname.startsWith('/api/')) return send(answer());
    if (url.pathname.endsWith('/auth')) return response.writeHead(302, { location: server.authorize(url.href, world.who) }).end();
    if (url.pathname.endsWith('/logout')) {
      const home = new URL(url.searchParams.get('post_logout_redirect_uri'));
      if (url.searchParams.has('state')) home.searchParams.set('state', url.searchParams.get('state'));
      return response.writeHead(302, { location: home.href }).end();
    }
    if (url.pathname.startsWith('/id/')) return send(server.answer({ url: 'https://id.test/token', body: new URLSearchParams(body) }));

    const name = url.pathname.replace('/pos/', '') || 'index.html';
    if (name === world.hold) return held.push(response);
    if (name === world.gone) return response.writeHead(404).end();
    try {
      const file = await readFile(new URL(name, pos));
      return response.writeHead(200, { 'content-type': TYPES[extname(name)] ?? 'application/octet-stream', 'Content-Security-Policy': policy.replace('${astra.iam.issuer}', `${origin}/id/realms/astra`) }).end(file);
    } catch {
      return response.writeHead(404).end();
    }
  });
  await new Promise((resolve) => { http.listen(0, '127.0.0.1', resolve); });
  const origin = `http://127.0.0.1:${http.address().port}`;
  world.url = `${origin}/pos/`;
  return world;
}
