// What the till needs of the browser it runs in. Everything else in this folder but the screen can run without one.
import { openStore } from './store.js';

/** How often a page that stays open looks for a new version of the till. */
const UPDATE = 6 * 3600_000;

export function browser() {
  installWorker();
  return {
    fetch: (...args) => fetch(...args),
    store: openStore(indexedDB),
    now: () => Date.now(),
    elapsed: () => performance.now(),
    chance: () => Math.random(),
    random: (bytes) => crypto.getRandomValues(bytes),
    sha256: async (text) => new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text))),
    locks: navigator.locks,
    tabStorage: sessionStorage,
    location: {
      url: () => new URL(location.href),
      assign: (url) => location.assign(url),
      replace: (url) => history.replaceState(null, '', url),
    },
    channel: typeof BroadcastChannel === 'undefined' ? null : new BroadcastChannel('astra-pos'),
    persist: async () => (await navigator.storage?.persisted?.()) || (await navigator.storage?.persist?.()) || false,
    after: (ms, run) => {
      const id = setTimeout(run, ms);
      return () => clearTimeout(id);
    },
    every: (ms, run) => { setInterval(run, ms); },
    /** The connection may be back, or the device was asleep. */
    onWake: (run) => {
      addEventListener('online', run);
      document.addEventListener('visibilitychange', () => { if (!document.hidden) run(); });
    },
  };
}

/** The service worker keeps the files of the till for a reload without a connection. Selling does not depend on it. */
function installWorker() {
  if (!navigator.serviceWorker) return;
  navigator.serviceWorker.register('./sw.js', { scope: './' }).catch(() => { });
  const look = () => navigator.serviceWorker.ready.then((r) => {
    r.update().catch(() => { });
    r.active?.postMessage('update');
  });
  look();
  addEventListener('online', look);
  setInterval(look, UPDATE);
}
