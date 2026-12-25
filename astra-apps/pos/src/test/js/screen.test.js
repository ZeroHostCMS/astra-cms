// The rules that every screen file keeps, read from the files themselves.
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { test } from 'node:test';
import { TEXTS, firstLanguage, textsFor } from '../../main/resources/META-INF/resources/pos/texts.js';

const pos = new URL('../../main/resources/META-INF/resources/pos/', import.meta.url);
const read = (name) => readFileSync(new URL(name, pos), 'utf8');
const mine = readdirSync(pos).filter((f) => /^(screen-.*|app|ui|print|draft|cart|texts)\.js$/.test(f));

test('both languages have the same texts, and the same ones take values', () => {
  const shape = (texts) => Object.entries(texts).map(([name, text]) => `${name}:${typeof text === 'function' ? text.length : typeof text}`).sort();
  assert.deepEqual(shape(TEXTS.en), shape(TEXTS.vi));
});

test('every text that a screen uses exists, and every text is used', () => {
  const used = new Set(mine.filter((f) => f !== 'texts.js').flatMap((f) => [...read(f).matchAll(/\bt\.([a-zA-Z]+)/g)].map((m) => m[1])));
  assert.deepEqual([...used].filter((name) => !(name in TEXTS.vi)), []);
  assert.deepEqual(Object.keys(TEXTS.vi).filter((name) => !used.has(name)), []);
  assert.throws(() => textsFor('vi').noSuchText);
});

test('the first language is the saved one, then that of the browser, then Vietnamese', () => {
  assert.equal(firstLanguage('en', ['vi-VN']), 'en');
  assert.equal(firstLanguage(null, ['fr-FR', 'en-US']), 'en');
  assert.equal(firstLanguage(null, ['fr-FR']), 'vi');
});

test('no screen writes HTML, calls a server or names another host', () => {
  for (const file of [...mine, 'index.html', 'pos.css']) {
    const text = read(file).replaceAll('http://www.w3.org/2000/svg', '');
    assert.doesNotMatch(text, /innerHTML|outerHTML|insertAdjacentHTML|document\.write|\bfetch\(|XMLHttpRequest|indexedDB|serviceWorker|https?:\/\//, file);
  }
});

test('texts and signs stand out enough in both colour schemes', () => {
  const css = read('pos.css');
  const schemes = [...css.matchAll(/:root \{([^}]*)\}/g)].map((m) => Object.fromEntries([...m[1].matchAll(/--([a-z-]+): (#[0-9a-f]{6})/g)].map((v) => [v[1], v[2]])));
  assert.equal(schemes.length, 2);
  const light = (hex) => [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16) / 255).map((c) => (c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4)).reduce((sum, c, i) => sum + c * [0.2126, 0.7152, 0.0722][i], 0);
  const contrast = (a, b) => (Math.max(light(a), light(b)) + 0.05) / (Math.min(light(a), light(b)) + 0.05);
  const pairs = [['ink', 'bg'], ['ink', 'panel'], ['ink', 'warn-soft'], ['ink', 'bad-soft'], ['ink', 'accent-soft'], ['ink', 'ok-soft'], ['muted', 'bg'], ['muted', 'panel'], ['muted', 'line'], ['muted', 'accent-soft'], ['accent', 'panel'], ['accent', 'bg'], ['accent', 'accent-soft'],
    ['accent-ink', 'accent'], ['ok', 'ok-soft'], ['ok', 'panel'], ['ok', 'bg'], ['warn', 'warn-soft'], ['bad', 'bad-soft'], ['bad', 'panel'], ['panel', 'bad']];
  for (const [i, colours] of schemes.entries()) {
    for (const [text, ground] of pairs) assert.ok(contrast(colours[text], colours[ground]) >= 4.5, `${['light', 'dark'][i]}: ${text} on ${ground} has ${contrast(colours[text], colours[ground]).toFixed(2)}`);
    for (const ground of ['panel', 'bg']) assert.ok(contrast(colours.edge, colours[ground]) >= 3, `${['light', 'dark'][i]}: edge on ${ground} has ${contrast(colours.edge, colours[ground]).toFixed(2)}`);
  }
});

test('the watch over the start needs no other file and stands before the first one that the page waits for', () => {
  const page = read('index.html');
  const watch = page.indexOf('<script>');
  assert.ok(watch > 0 && watch < page.indexOf('rel="stylesheet"'), 'a script behind a style sheet does not run until that has arrived');
  assert.ok(watch < page.indexOf('type="module"'));
  assert.match(read('app.js'), /dataset\.loaded/, 'the page tells the watch that it has started');
});
