import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import test from 'node:test';

const read = (path) => readFileSync(new URL(path, import.meta.url), 'utf8');

test('the policy of the server lets the page run the scripts that are written in it, and no others', () => {
  const policy = /Content-Security-Policy: "(.*)"/.exec(read('../../../../../astra-server/src/main/resources/application.yml'))[1];
  const allowed = /script-src ([^;]*);/.exec(policy)[1].split(' ').filter((s) => s.startsWith("'sha256-"));
  const page = read('../../main/resources/META-INF/resources/pos/index.html');
  const inline = [...page.matchAll(/<script(?![^>]*\ssrc=)[^>]*>([\s\S]*?)<\/script>/g)].map((m) => `'sha256-${createHash('sha256').update(m[1]).digest('base64')}'`);
  assert.deepEqual(allowed, inline, 'write these into script-src');
  assert.doesNotMatch(page, /\son\w+=/, 'a handler in an attribute never runs');
});
