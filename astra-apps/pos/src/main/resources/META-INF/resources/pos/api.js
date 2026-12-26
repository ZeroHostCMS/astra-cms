// Requests to the server. It tells answers of Astra from everything else that may answer on a bad connection.
import { Unreachable } from './errors.js';

const TIMEOUT = 30_000;
/** What the server itself may answer without saying why: a token it does not accept, a request it cannot read, an error in it. */
const UNEXPLAINED = [400, 401, 413, 500];
/** A slower answer says too little about the time at which the server wrote it. */
const SLOWEST_FOR_CLOCK = 5_000;

/**
 * @typedef {Object} Answer
 * @property {number} status
 * @property {boolean} ok
 * @property {any} data
 * @property {?string} code        what the server refused; for a rejected document its first problem
 * @property {string[]} codes      all problems of a rejected document, else just the code
 * @property {Object} params
 * @property {?string} message     ready to show, in the language of the request
 * @property {?number} retryAfter  milliseconds
 * @property {?string} next        cursor of the next page
 */

/**
 * @param {Object} env
 * @param {typeof fetch} env.fetch
 * @param {() => number} env.now
 * @param {(ms: number, run: () => void) => (() => void)} env.after   runs later; returns how to call it off
 * @param {() => string} language
 * @param {(contact: {online: boolean, offset?: number}) => void} heard   after every request
 */
export function createApi({ fetch, now, after }, language, heard) {

  /** @returns {Promise<Answer>} or throws Unreachable */
  async function request(method, path, { body, headers = {}, token, tenant } = {}) {
    const all = { Accept: 'application/json', 'Accept-Language': language(), ...headers };
    if (token) all.Authorization = `Bearer ${token}`;
    if (tenant) all['X-Astra-Tenant'] = tenant;
    if (body !== undefined) all['Content-Type'] = 'application/json';
    const abort = new AbortController();
    const calledOff = after(TIMEOUT, () => abort.abort());
    try {
      const sent = now();
      // No redirect and no cache: a hotel's sign-in page or an old answer must never pass for the server's.
      const res = await fetch(path, { method, headers: all, body, cache: 'no-store', redirect: 'error', signal: abort.signal });
      const received = now();
      const answer = read(res, await res.text());
      heard({ online: true, offset: clockOffset(res.headers.get('Date'), sent, received) });
      return answer;
    } catch {
      heard({ online: false });
      throw new Unreachable();
    } finally {
      calledOff();
    }
  }

  return { request };
}

/** Whole seconds that the device is ahead of the server; undefined when the answer does not tell. */
export function clockOffset(date, sent, received) {
  const written = date ? Date.parse(date) : NaN;
  if (Number.isNaN(written) || received < sent || received - sent > SLOWEST_FOR_CLOCK) return undefined;
  const offset = Math.round(((sent + received) / 2 - (written + 500)) / 1000);   // the header leaves out half a second on average
  return offset === 0 ? 0 : offset;   // not -0
}

function read(res, body) {
  let data = null;
  try { data = body ? JSON.parse(body) : null; } catch { data = undefined; }
  const known = data !== null && typeof data === 'object' && typeof data.code === 'string';
  // What stands in front of the server speaks for itself, not for the server.
  if (res.ok && (data === undefined || data === null)) throw new Unreachable();
  if (!res.ok && !known && !UNEXPLAINED.includes(res.status)) throw new Unreachable();
  const details = known && Array.isArray(data.details) ? data.details : [];
  const wait = Number(res.headers.get('Retry-After'));
  return {
    status: res.status,
    ok: res.ok,
    data: data ?? null,
    code: res.ok || !known ? null : details[0]?.code ?? data.code,
    codes: res.ok || !known ? [] : details.length ? details.map((d) => d.code) : [data.code],
    params: (known && data.params) || (details[0]?.field ? { field: details[0].field } : {}),
    message: !known || res.ok ? null : details.length ? details.map((d) => d.message).join('\n') : data.error,
    retryAfter: wait > 0 ? wait * 1000 : null,
    next: res.headers.get('X-Next-Cursor'),
  };
}
