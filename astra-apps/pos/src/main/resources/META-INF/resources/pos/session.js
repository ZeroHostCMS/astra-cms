// Who is signed in, with the Authorization Code flow and PKCE.
//
// The tokens live in the session storage of the tab: they survive a reload, which a till without a connection needs, and
// they are gone with the tab, so whoever opens the till next on a shared device is nobody until they sign in, unless the
// browser is asked to bring a closed tab back. They are
// never written to IndexedDB, where the sales are, and never reach the service worker's cache. A script that runs in
// the page could read them from any of these places; what protects them is that the till loads no code of others.
// The open shift does not depend on them: selling goes on, and sending waits for the cashier.
import { TillError, Unreachable } from './errors.js';

const TOKENS = 'astra-pos.session';
const PENDING = 'astra-pos.sign-in';
/** The ID token of a session that has ended here and perhaps not at the identity provider. It opens nothing. */
const LEFT = 'astra-pos.left';
/** From typing the password to the answer: a first sign-in may ask for more, such as a new password. In seconds. */
const JUST_NOW = 600;
/** Tokens are renewed this long before they expire. */
const EARLY = 15_000;

const claims = (idToken) => JSON.parse(atob(idToken.split('.')[1].replaceAll('-', '+').replaceAll('_', '/')));

/** When the password was given, and when the answer was written, both by the clock of the identity provider. */
function typedJustNow(idToken) {
  try {
    const { auth_time: typed, iat } = claims(idToken);
    return iat - typed <= JUST_NOW;   // false when one is missing
  } catch {
    return false;
  }
}

/** The user id that a token of the identity provider names. */
function subjectOf(idToken) {
  try {
    return claims(idToken).sub ?? null;
  } catch {
    return null;
  }
}

const base64url = (bytes) => btoa(String.fromCharCode(...bytes)).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '');

/**
 * @param {Object} env
 * @param {typeof fetch} env.fetch
 * @param {() => number} env.now
 * @param {(ms: number, run: () => void) => (() => void)} env.after
 * @param {(bytes: Uint8Array) => Uint8Array} env.random
 * @param {(text: string) => Promise<Uint8Array>} env.sha256
 * @param {Storage} env.tabStorage
 * @param {{url: () => URL, assign: (url: string) => void, replace: (url: string) => void}} env.location
 * @param {() => Promise<{issuer: string, posClientId: string}>} config
 * @param {() => string} language
 */
export function createSession({ fetch, now, after, random, sha256, tabStorage, location }, config, language) {
  let session = load(TOKENS);
  let refreshing = null;

  function load(key) {
    try { return JSON.parse(tabStorage.getItem(key)); } catch { return null; }
  }

  function keep(next) {
    const left = session?.id;
    session = next;
    try {
      if (!next && left) tabStorage.setItem(LEFT, left);
      if (next) tabStorage.setItem(TOKENS, JSON.stringify(next));
      else tabStorage.removeItem(TOKENS);
    } catch { /* the session then lasts until the next reload */ }
  }

  const home = () => new URL('./', location.url()).href.replace(/[?#].*$/, '');
  const endpoint = (settings, name) => `${settings.issuer}/protocol/openid-connect/${name}`;

  /** Where the identity provider ends its session. Without the last ID token it asks first whether somebody wants to sign out. */
  function farewell(settings, idToken, state) {
    const query = new URLSearchParams({ client_id: settings.posClientId, post_logout_redirect_uri: home(), ui_locales: language() });
    if (idToken) query.set('id_token_hint', idToken);
    if (state) query.set('state', state);
    return `${endpoint(settings, 'logout')}?${query}`;
  }

  /**
   * Leaves the page for the identity provider, first to end the session that it may still have. The device is shared: while
   * it knows the last cashier, its form takes no other name, only their password. From there finish() goes on to the form.
   */
  async function begin(tenant) {
    const settings = await config();
    const state = base64url(random(new Uint8Array(16)));
    tabStorage.setItem(PENDING, JSON.stringify({ state, tenant: tenant ?? null, leaving: true }));
    location.assign(farewell(settings, session?.id ?? tabStorage.getItem(LEFT), state));
  }

  /** Goes to the form. The password is asked for even if a session is left after all. */
  async function toForm(tenant) {
    const settings = await config();
    const verifier = base64url(random(new Uint8Array(32)));
    const state = base64url(random(new Uint8Array(16)));
    tabStorage.setItem(PENDING, JSON.stringify({ verifier, state, tenant }));
    location.assign(`${endpoint(settings, 'auth')}?${new URLSearchParams({ client_id: settings.posClientId, redirect_uri: home(), response_type: 'code',
      scope: 'openid', code_challenge: base64url(await sha256(verifier)), code_challenge_method: 'S256', prompt: 'login', state, ui_locales: language() })}`);
  }

  /**
   * Goes on when the identity provider has sent the browser back.
   * @returns {Promise<?{tenant: ?string}>} null when nobody has signed in by it
   */
  async function finish() {
    const query = location.url().searchParams;
    if (!query.has('state')) return null;
    const pending = load(PENDING);
    tabStorage.removeItem(PENDING);
    location.replace(home());   // a code works once: a reload must not try it again
    const answered = query.has('code') || query.has('error');
    const asked = pending !== null && pending.state === query.get('state');
    if (!answered) {
      if (!asked || !pending.leaving) return null;
      keep(null);
      tabStorage.removeItem(LEFT);
      await toForm(pending.tenant);
      return null;
    }
    if (!asked || pending.leaving || !query.has('code')) throw new TillError('till.sign-in-failed', {}, language());
    const settings = await config();
    const tokens = await exchange(settings, { grant_type: 'authorization_code', code: query.get('code'), redirect_uri: home(), code_verifier: pending.verifier });
    // The address could have been changed on the way so that nobody was asked.
    if (!tokens || !typedJustNow(tokens.id)) throw new TillError('till.sign-in-failed', {}, language());
    keep({ ...tokens, user: null });
    return { tenant: pending.tenant };
  }

  /** New tokens; null when the identity provider refuses, and Unreachable when it does not answer. */
  async function exchange(settings, parameters) {
    const abort = new AbortController();
    const calledOff = after(30_000, () => abort.abort());
    try {
      const res = await fetch(endpoint(settings, 'token'), { method: 'POST', cache: 'no-store', signal: abort.signal,
        body: new URLSearchParams({ client_id: settings.posClientId, ...parameters }) });
      const answer = await res.json();
      if (res.status === 400 || res.status === 401) return null;
      if (!res.ok || !answer.access_token) throw new Unreachable();
      return { access: answer.access_token, refresh: answer.refresh_token, id: answer.id_token, expires: now() + answer.expires_in * 1000 };
    } catch {
      throw new Unreachable();
    } finally {
      calledOff();
    }
  }

  /**
   * An access token; null when somebody has to sign in.
   * @param {string} [refused] a token that the server did not accept, whatever this device's clock says about it
   */
  async function token(refused) {
    if (!session) return null;
    if (session.access !== refused && now() < session.expires - EARLY) return session.access;
    refreshing ??= renew(session).finally(() => { refreshing = null; });
    return refreshing;
  }

  async function renew(old) {
    const tokens = old.refresh ? await exchange(await config(), { grant_type: 'refresh_token', refresh_token: old.refresh }) : null;
    if (session?.access !== old.access) return session?.access ?? null;   // signed out or in again meanwhile
    keep(tokens && { ...old, ...tokens, refresh: tokens.refresh ?? old.refresh, id: tokens.id ?? old.id });
    return session?.access ?? null;
  }

  return {
    begin,
    finish,
    token,
    /** Whether there is somebody to send for. The tokens may still turn out to have expired. */
    live: () => session !== null,
    user: () => session?.user ?? null,
    /** The id of whoever signed in, known before the server has said who that is; null when nobody has. */
    subject: () => (session ? session.user?.id ?? subjectOf(session.id) : null),
    setUser(user) { if (session) keep({ ...session, user }); },
    /** The server or the identity provider does not accept the session any more. */
    drop() { keep(null); },
    /** Ends the session here, and at the identity provider when it can be reached. */
    async end(online) {
      const id = session?.id;
      keep(null);
      if (!online) return;
      const settings = await config();
      tabStorage.removeItem(LEFT);
      location.assign(farewell(settings, id));
    },
  };
}
