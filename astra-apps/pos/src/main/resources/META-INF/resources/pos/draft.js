// The unfinished cart, kept on the device so that a reload, a new sign-in or a closed browser does not lose it. It holds
// item codes, quantities, what was already paid and which amounts were shown in a payment code, and nothing about the buyer. Each window has a cart of its own: a lock
// that the browser drops when the window dies tells which carts belong to nobody any more.

const PREFIX = 'astra-pos.cart.';

export const newDraft = (tenant = null) => ({ key: uuid(), tenant, savedAt: null, lines: [], paid: [], coded: [] });

export function uuid() {
  if (crypto.randomUUID) return crypto.randomUUID();
  // randomUUID exists only on https and localhost.
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  return [...bytes].map((b, i) => ([4, 6, 8, 10].includes(i) ? '-' : '') + b.toString(16).padStart(2, '0')).join('');
}

const usable = (d) => d && typeof d.key === 'string' && Array.isArray(d.lines) && Array.isArray(d.paid)
  && d.lines.every((l) => typeof l.row === 'string' && typeof l.item === 'string' && Number.isInteger(l.qty) && l.qty > 0 && Array.isArray(l.options))
  && d.paid.every((p) => Number.isSafeInteger(p.amount) && p.amount > 0);

/** Resolves with true when the lock is ours, and keeps it until the window is gone. */
function hold(locks, name) {
  if (!locks) return Promise.resolve(true);
  return new Promise((resolve) => {
    locks.request(name, { ifAvailable: true }, (lock) => {
      resolve(lock !== null);
      return lock && new Promise(() => {});
    }).catch(() => resolve(true));
  });
}

/**
 * Finds the newest cart that no other window works on, or starts an empty one.
 *
 * @returns {Promise<{draft: Object, restored: boolean, save: (draft: Object) => boolean}>} `save` says whether it worked
 */
export async function claimDraft({ storage, locks, wait = (ms) => new Promise((r) => setTimeout(r, ms)) }) {
  const find = async () => {
    for (const { name, draft } of saved(storage)) if (await hold(locks, name)) return { name, draft };
    return null;
  };
  let found = await find();
  if (!found && saved(storage).length) {   // after a reload the old page may hold its lock a moment longer
    await wait(300);
    found = await find();
  }
  const name = found?.name ?? PREFIX + uuid();
  if (!found) await hold(locks, name);
  return {
    draft: found?.draft ?? newDraft(),
    restored: Boolean(found),
    save(draft) {
      try {
        if (!draft.lines.length && !draft.paid.length) storage.removeItem(name);
        else storage.setItem(name, JSON.stringify({ ...draft, savedAt: new Date().toISOString() }));
        return true;
      } catch {
        return false;
      }
    },
  };
}

function saved(storage) {
  const all = [];
  try {
    for (let i = 0; i < storage.length; i++) {
      const name = storage.key(i);
      if (!name.startsWith(PREFIX)) continue;
      try {
        const draft = JSON.parse(storage.getItem(name));
        if (usable(draft)) all.push({ name, draft });
      } catch { /* not ours, or damaged: leave it alone */ }
    }
  } catch { /* the browser refuses storage: the cart lives as long as the page */ }
  return all.sort((a, b) => String(b.draft.savedAt).localeCompare(String(a.draft.savedAt)));
}
