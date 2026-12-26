// Text to a QR code, after ISO/IEC 18004: byte mode, error correction level M (about 15 % may be damaged or covered), the
// smallest of the versions 1 to 40 that holds the text, and the mask with the lowest penalty.

/** For versions 1 to 40 at level M: error correction codewords in each block, and the number of blocks. */
const CORRECTION = [10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26,
  26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28];
const BLOCKS = [1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16,
  17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49];
const BYTE_MODE = 0b0100;
const PADDING = [0xec, 0x11];
/** The light margin that a scanner needs around the code, in modules. */
const QUIET = 4;

const MASKS = [
  (y, x) => (y + x) % 2 === 0,
  (y) => y % 2 === 0,
  (y, x) => x % 3 === 0,
  (y, x) => (y + x) % 3 === 0,
  (y, x) => (Math.floor(y / 2) + Math.floor(x / 3)) % 2 === 0,
  (y, x) => y * x % 2 + y * x % 3 === 0,
  (y, x) => (y * x % 2 + y * x % 3) % 2 === 0,
  (y, x) => ((y + x) % 2 + y * x % 3) % 2 === 0,
];

/**
 * @param {string} text  written as UTF-8
 * @returns {boolean[][]} rows of modules without the margin; true is dark
 * @throws {RangeError} when the text is longer than the largest code holds (2,331 bytes)
 */
export function qrMatrix(text) {
  const bytes = new TextEncoder().encode(text);
  const version = smallestVersion(bytes.length);
  const size = 17 + 4 * version;
  const modules = Array.from({ length: size }, () => new Array(size).fill(false));
  const fixed = Array.from({ length: size }, () => new Array(size).fill(false));   // not data, and so never masked
  drawPatterns(modules, fixed, version);
  drawData(modules, fixed, withCorrection(dataCodewords(bytes, version), version));

  let best = null;
  let least = Infinity;
  MASKS.forEach((mask, number) => {
    const candidate = modules.map((row, y) => row.map((dark, x) => dark !== (!fixed[y][x] && mask(y, x))));
    drawFormat(candidate, number);
    const points = penalty(candidate);
    if (points >= least) return;
    best = candidate;
    least = points;
  });
  return best;
}

/**
 * The dark modules as one path, for a white `<svg>` with the viewBox `0 0 size size`; one unit is one module, and the
 * margin is included. Dark on light in every theme: many scanners do not read a light code on a dark ground.
 *
 * @param {boolean[][]} matrix
 * @returns {{size: number, path: string}}
 */
export function qrPath(matrix) {
  let path = '';
  matrix.forEach((row, y) => {
    for (let x = 0; x < row.length; x++) {
      if (!row[x]) continue;
      const start = x;
      while (row[x + 1]) x++;
      const width = x - start + 1;
      path += `M${start + QUIET} ${y + QUIET}h${width}v1h-${width}z`;
    }
  });
  return { size: matrix.length + 2 * QUIET, path };
}

// --- Codewords ------------------------------------------------------------------------------------------------------

/** Bits of the length field in byte mode. */
function lengthBits(version) { return version < 10 ? 8 : 16; }

/** All codewords of a version, data and correction: the modules that no pattern uses, in groups of eight. */
function totalCodewords(version) {
  const size = 17 + 4 * version;
  const centres = alignmentCentres(version).length;
  let modules = size * size - 3 * 64 - 31 - 2 * (size - 16);   // finders with their margin, format with the dark module, timing
  if (centres > 0) modules -= (centres * centres - 3) * 25 - (centres - 2) * 2 * 5;   // alignment patterns, less where they cross the timing
  if (version >= 7) modules -= 36;
  return Math.floor(modules / 8);
}

function dataLength(version) { return totalCodewords(version) - CORRECTION[version - 1] * BLOCKS[version - 1]; }

function smallestVersion(length) {
  for (let version = 1; version <= 40; version++) {
    if (4 + lengthBits(version) + 8 * length <= 8 * dataLength(version)) return version;
  }
  throw new RangeError(`${length} bytes do not fit into a QR code`);
}

function dataCodewords(bytes, version) {
  const capacity = 8 * dataLength(version);
  const bits = [];
  const put = (value, count) => { for (let i = count - 1; i >= 0; i--) bits.push(value >> i & 1); };
  put(BYTE_MODE, 4);
  put(bytes.length, lengthBits(version));
  for (const byte of bytes) put(byte, 8);
  put(0, Math.min(4, capacity - bits.length));
  put(0, (8 - bits.length % 8) % 8);
  for (let i = 0; bits.length < capacity; i++) put(PADDING[i % 2], 8);
  const out = [];
  for (let i = 0; i < bits.length; i += 8) out.push(bits.slice(i, i + 8).reduce((byte, bit) => byte << 1 | bit, 0));
  return out;
}

/** Cuts the data into blocks, the shorter ones first, adds the correction of each, and interleaves them. */
function withCorrection(data, version) {
  const count = BLOCKS[version - 1];
  const correction = CORRECTION[version - 1];
  const short = Math.floor(data.length / count);
  const shortBlocks = count - data.length % count;
  const divisor = generator(correction);
  const blocks = [];
  for (let i = 0, start = 0; i < count; i++) {
    const end = start + short + (i < shortBlocks ? 0 : 1);
    blocks.push(data.slice(start, end));
    start = end;
  }
  const checks = blocks.map((block) => remainder(block, divisor));
  const out = [];
  for (let i = 0; i <= short; i++) for (const block of blocks) if (i < block.length) out.push(block[i]);
  for (let i = 0; i < correction; i++) for (const check of checks) out.push(check[i]);
  return out;
}

// --- Reed-Solomon over GF(256) with the polynomial 11D ----------------------------------------------------------------

function multiply(a, b) {
  let product = 0;
  for (let bit = 7; bit >= 0; bit--) {
    product = product << 1 ^ (product >> 7) * 0x11d;
    if (b >> bit & 1) product ^= a;
  }
  return product;
}

/** The product of (x - 2^i) for i below `degree`, highest power first, without the leading 1. */
function generator(degree) {
  let polynomial = [1];
  let root = 1;
  for (let i = 0; i < degree; i++) {
    const next = [...polynomial, 0];
    polynomial.forEach((factor, at) => { next[at + 1] ^= multiply(factor, root); });
    polynomial = next;
    root = multiply(root, 2);
  }
  return polynomial.slice(1);
}

function remainder(data, divisor) {
  const rest = new Array(divisor.length).fill(0);
  for (const byte of data) {
    const factor = byte ^ rest.shift();
    rest.push(0);
    divisor.forEach((value, i) => { rest[i] ^= multiply(value, factor); });
  }
  return rest;
}

// --- Modules --------------------------------------------------------------------------------------------------------

/** Where the centres of the alignment patterns are, in both directions. */
function alignmentCentres(version) {
  if (version === 1) return [];
  const count = Math.floor(version / 7) + 2;
  const last = 10 + 4 * version;
  const step = version === 32 ? 26 : Math.ceil((last - 6) / (count - 1) / 2) * 2;
  return [6, ...Array.from({ length: count - 1 }, (_, i) => last - step * (count - 2 - i))];
}

function drawPatterns(modules, fixed, version) {
  const size = modules.length;
  const set = (y, x, dark) => {
    modules[y][x] = dark;
    fixed[y][x] = true;
  };
  for (let i = 0; i < size; i++) {
    set(6, i, i % 2 === 0);
    set(i, 6, i % 2 === 0);
  }
  for (const [cy, cx] of [[3, 3], [3, size - 4], [size - 4, 3]]) {
    for (let y = Math.max(0, cy - 4); y <= Math.min(size - 1, cy + 4); y++) {
      for (let x = Math.max(0, cx - 4); x <= Math.min(size - 1, cx + 4); x++) {
        const ring = Math.max(Math.abs(y - cy), Math.abs(x - cx));
        set(y, x, ring !== 2 && ring !== 4);
      }
    }
  }
  const centres = alignmentCentres(version);
  const last = centres.length - 1;
  centres.forEach((cy, i) => centres.forEach((cx, j) => {
    if (i === 0 && j === 0 || i === 0 && j === last || i === last && j === 0) return;   // a finder is there
    for (let y = -2; y <= 2; y++) for (let x = -2; x <= 2; x++) set(cy + y, cx + x, Math.max(Math.abs(y), Math.abs(x)) !== 1);
  }));
  for (let i = 0; i < 9; i++) {   // kept free for the format, which depends on the mask
    if (i !== 6) {
      set(8, i, false);
      set(i, 8, false);
    }
    if (i < 8) {
      set(8, size - 1 - i, false);
      set(size - 1 - i, 8, false);
    }
  }
  if (version >= 7) {
    const bits = version << 12 | checkBits(version, 12, 0x1f25);
    for (let i = 0; i < 18; i++) {
      const dark = (bits >> i & 1) === 1;
      const far = size - 11 + i % 3;
      const near = Math.floor(i / 3);
      set(near, far, dark);
      set(far, near, dark);
    }
  }
}

/** The remainder of `value` shifted by `degree` bits, divided by a generator of that degree. */
function checkBits(value, degree, polynomial) {
  let rest = value << degree;
  for (let bit = 31 - Math.clz32(rest); bit >= degree; bit--) if (rest >> bit & 1) rest ^= polynomial << bit - degree;
  return rest;
}

/** Level M (written 00) and the mask, twice: around the upper left finder, and shared between the other two. */
function drawFormat(modules, mask) {
  const size = modules.length;
  const bits = (mask << 10 | checkBits(mask, 10, 0x537)) ^ 0x5412;
  for (let i = 0; i < 15; i++) {
    const dark = (bits >> i & 1) === 1;
    if (i < 8) {
      modules[i < 6 ? i : i + 1][8] = dark;
      modules[8][size - 1 - i] = dark;
    } else {
      modules[8][i === 8 ? 7 : 14 - i] = dark;
      modules[size - 15 + i][8] = dark;
    }
  }
  modules[size - 8][8] = true;
}

/** Two columns at a time from the right, up and down in turns, around everything that is fixed. */
function drawData(modules, fixed, codewords) {
  const size = modules.length;
  let at = 0;
  let up = true;
  for (let right = size - 1; right > 0; right -= 2) {
    if (right === 6) right = 5;   // the upright timing pattern has a column of its own
    for (let step = 0; step < size; step++) {
      const y = up ? size - 1 - step : step;
      for (const x of [right, right - 1]) {
        if (fixed[y][x]) continue;
        modules[y][x] = at < 8 * codewords.length && (codewords[at >> 3] >> 7 - (at & 7) & 1) === 1;   // a few modules may be left over
        at++;
      }
    }
    up = !up;
  }
}

/** The points of the standard for what confuses a scanner: runs, blocks, shapes like a finder, too much of one colour. */
function penalty(modules) {
  const size = modules.length;
  const columns = modules.map((_, x) => modules.map((row) => row[x]));
  let points = 0;
  for (const line of [...modules, ...columns]) {
    for (let start = 0, end; start < size; start = end) {
      end = start + 1;
      while (end < size && line[end] === line[start]) end++;
      if (end - start >= 5) points += end - start - 2;
    }
    const text = line.map((dark) => (dark ? '1' : '0')).join('');
    for (const shape of ['10111010000', '00001011101']) {
      for (let at = text.indexOf(shape); at >= 0; at = text.indexOf(shape, at + 1)) points += 40;
    }
  }
  let dark = 0;
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      if (modules[y][x]) dark++;
      if (y + 1 < size && x + 1 < size && modules[y][x] === modules[y][x + 1] && modules[y][x] === modules[y + 1][x] && modules[y][x] === modules[y + 1][x + 1]) points += 3;
    }
  }
  return points + 10 * Math.floor(Math.abs(20 * dark - 10 * size * size) / (size * size));
}
