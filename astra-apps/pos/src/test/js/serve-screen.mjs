// Serves the screen of the till with the fake till behind it, for looking at it without a server or a database:
//
//   node astra-apps/pos/src/test/js/serve-screen.mjs [port]
//
// Only files below astra-apps/pos/src are served, and only to this computer.

import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('../..', import.meta.url));
const pos = '/main/resources/META-INF/resources/pos/';
const types = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8', '.svg': 'image/svg+xml', '.png': 'image/png', '.webmanifest': 'application/manifest+json' };

export function serveScreen(port = 0) {
  const server = createServer(async (request, response) => {
    const path = decodeURIComponent(new URL(request.url, 'http://localhost').pathname);
    if (path === '/' || path === '/pos/') return response.writeHead(302, { location: pos + new URL(request.url, 'http://localhost').search }).end();
    const type = (name) => ({ 'content-type': types[extname(name)] ?? 'application/octet-stream', 'cache-control': 'no-store' });
    if (path === pos + 'till.js') return response.writeHead(200, type(path)).end("export { createTill } from '/test/js/fake-till.js';");
    const full = normalize(join(root, path === pos ? pos + 'index.html' : path));
    try {
      if (!full.startsWith(root)) throw new Error('outside');
      const body = await readFile(full);
      return response.writeHead(200, type(full)).end(body);
    } catch {
      return response.writeHead(404).end();
    }
  });
  return new Promise((resolve) => { server.listen(port, '127.0.0.1', () => resolve({ server, url: `http://127.0.0.1:${server.address().port}${pos}` })); });
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const { url } = await serveScreen(Number(process.argv[2] ?? 0));
  console.log(url);
}
