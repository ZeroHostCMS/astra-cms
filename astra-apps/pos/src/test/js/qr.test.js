import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { test } from 'node:test';
import { qrMatrix, qrPath } from '../../main/resources/META-INF/resources/pos/qr.js';

const drawn = (matrix) => matrix.map((row) => row.map((dark) => (dark ? '#' : '.')).join(''));

/** Bytes that a code of version 1, 2, ... 40 holds at level M, from the capacity table of ISO/IEC 18004. */
const CAPACITY = [14, 26, 42, 62, 84, 106, 122, 152, 180, 213, 251, 287, 331, 362, 412, 450, 504, 560, 624, 666,
  711, 779, 857, 911, 997, 1059, 1125, 1190, 1264, 1370, 1452, 1538, 1628, 1722, 1809, 1911, 1989, 2099, 2213, 2331];

test('a short text as another encoder draws it', () => {
  assert.deepEqual(drawn(qrMatrix('thanh toan don')), [
    '#######..##...#######',
    '#.....#...#.#.#.....#',
    '#.###.#.#.##..#.###.#',
    '#.###.#.#..#..#.###.#',
    '#.###.#.##..#.#.###.#',
    '#.....#.#...#.#.....#',
    '#######.#.#.#.#######',
    '........#............',
    '#.#####....#..#####..',
    '.##....#.##..####...#',
    '.##..###.######...##.',
    '...#....#..#.#.#.##..',
    '#....##.##.#..#....#.',
    '........#.......#.###',
    '#######..#####...###.',
    '#.....#.#.#.##.#.##.#',
    '#.###.#.#..##.##...##',
    '#.###.#.#....#####...',
    '#.###.#.#####.##.....',
    '#.....#...#.#..#.##..',
    '#######.#.#.#.###..#.',
  ]);
});

test('the smallest version that holds the text is taken', () => {
  CAPACITY.forEach((bytes, i) => {
    assert.equal(qrMatrix('x'.repeat(bytes)).length, 21 + 4 * i, `${bytes} bytes`);
    if (i < 39) assert.equal(qrMatrix('x'.repeat(bytes + 1)).length, 25 + 4 * i, `${bytes + 1} bytes`);
  });
  assert.throws(() => qrMatrix('x'.repeat(2332)), RangeError);
  assert.equal(qrMatrix('đ'.repeat(7)).length, 21);   // two bytes each
  assert.equal(qrMatrix('đ'.repeat(8)).length, 25);
});

test('codes of every version stay as they were when other programs could read them', () => {
  const hash = createHash('sha256');
  for (const bytes of CAPACITY) {
    const text = Array.from({ length: bytes }, (_, i) => String.fromCharCode(33 + (7 * i + i * i % 11) % 94)).join('');
    hash.update(drawn(qrMatrix(text)).join('\n'));
  }
  assert.equal(hash.digest('hex'), '1582f100d8f7286db608ad0a918d1a93c4cfd188c5a69efc2b3e2aa430d75f91');
});

test('the path draws the dark modules inside a margin of four', () => {
  assert.deepEqual(qrPath([[true, true, false], [false, false, false], [true, false, true]]), { size: 11, path: 'M4 4h2v1h-2zM4 6h1v1h-1zM6 6h1v1h-1z' });
  const matrix = qrMatrix('path');
  const { size, path } = qrPath(matrix);
  const back = matrix.map((row) => row.map(() => false));
  for (const [, x, y, width] of path.matchAll(/M(\d+) (\d+)h(\d+)v1h-\3z/g)) back[y - 4].fill(true, x - 4, x - 4 + Number(width));
  assert.equal(size, matrix.length + 8);
  assert.deepEqual(back, matrix);
});
