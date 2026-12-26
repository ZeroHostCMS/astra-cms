---
phase: 8
title: "POS screen and offline mode"
status: completed
priority: P1
effort: ""
dependencies: [6]
---

# Phase 8: POS screen and offline mode

## Goal

A cashier sells quickly on a tablet or phone browser, with or without internet.

## Design

- Plain HTML, CSS and ES modules like Desk, with no build step. Served from the `pos` app at `/pos/`; confirm in step 1 that Quarkus serves `META-INF/resources` from an app jar.
- Screens: sign in, choose register, open shift, sell, choose modifiers, pay, receipt, returns, close shift, sync status. English and Vietnamese.
- Touch targets of at least 44 px, usable at 360 px width, keyboard search, and state never shown by colour alone.
- Printing uses the browser with an 80 mm receipt and an order ticket for the bar.
- VietQR is generated on the device from the store's bank details, amount and receipt number.

**Offline**

- A service worker caches the app. IndexedDB holds the price book (menu, modifiers, promotions, settings), the open shift and the outbox. Images are cached separately and are optional.
- A sale is written to the outbox before the receipt is shown. The receipt says "not synced yet" until the server confirms.
- The outbox sends in order using phase 5, with the receipt ID as the idempotency key. Network errors and 5xx retry with growing delays. A 4xx moves the sale to "needs attention" and does not block the others.
- Unsynced sales are never deleted automatically. The app requests persistent storage and warns when it is refused.
- Opening and closing a shift, and returns, need a connection. Closing also needs an empty outbox on that device.
- Tokens can expire offline: selling goes on under the cashier who opened the shift, and syncing waits for that cashier to sign in again. Signing in as someone else does not send their sales.
- The price book carries a version. While online, the till asks for a book when a shift opens, when the connection returns, and every 15 minutes; an unchanged menu costs one small answer. A book fetched more than 24 hours ago shows a warning.
- The till uses the version that this request names, in the new book or in the 409 answer. It never picks the newest book from a list, because an older book can be stored after a newer one.
- Several tabs: one holds the outbox using the Web Locks API.

**Rules the server already expects**

- An exempt item, and any item under the direct tax method, is sent with an empty VAT rate. A rate of 0 means something else and is flagged as a mismatch.
- The receipt counter restarts for each register and business date. The server refuses a counter more than 100,000 above the start of the shift, so a counter that never restarts would one day stop every sale.
- A receipt has at most 200 lines of up to 10,000 pieces. Equal lines are grouped the same way every time, because one line of three can be priced differently from three lines of one.
- A device that lost its data in the middle of a shift cannot rebuild its counter from the cashier's own sales, because a return made by a manager in that shift is hidden from the cashier. Its first sale must be sent online, and on `pos.sale.receipt-number-taken` it tries the next number.
- A 503 with `Retry-After` means "send the same request again", also when an earlier request with the same key is still running (`doc.idempotency.busy`). A 409 `doc.idempotency.conflict` means the key was used for different content; it needs attention and is never retried.
- After `pos.shift.closed` the till stores `late` in the outbox before it sends the sale again, so that every later repeat is the same request. Should the original request still be repeated after its late version was accepted, the 409 `doc.idempotency.conflict` means that the server has the sale: look it up by its receipt ID before showing "needs attention".
- A sale is created and submitted in one request. A draft left behind can never be submitted once its shift is closed.
- Receipts are searched by `printed_number`, which can belong to two receipts when one was late. Show both with their time and total before anything is returned.
- A cashier has one count and one correction, then a store manager counts or closes. The screen says so before the first count.
- The till stops selling before the count. When a sale or return followed it all the same, closing answers `pos.shift.receipts-after-count` and the till asks for a new count.
- A store manager or an admin may send the unsent sales of a cashier who does not come back. The receipt keeps the cashier's name and records who sent it. When the sale turns out to be on the server already, that is success, not an error.

**Decisions**

- The parts meet in one file: `till.js` is everything but the screen, and its comment is the contract. `pricing.js`, `vietqr.js` and `qr.js` are pure functions.
- The bank account for VietQR is a `PosBankAccount` document, one for the tenant and optionally one per store. Only an admin or an accountant writes it, because whoever can change it can redirect the customers' money. Everybody who sells may read it.
- No third-party library and no request to another host, so nothing at the counter depends on someone else's server.

## Files

- Create `astra-apps/pos/src/main/resources/META-INF/resources/pos/`: `index.html`, `pos.css`, `app.js`, `pricing.js`, `outbox.js`, `store.js`, `vietqr.js`, `sw.js`, `manifest.webmanifest`
- Create `astra-apps/pos/src/test/js/` run with `node --test`; expose it as a `make` target
- Modify `deploy/keycloak/realm/astra-realm.json`: client `astra-pos` with PKCE and `/pos/*` redirects; modify `application.yml` and `IdentityResource.java` for its client ID
- Create a price book read in the `pos` app. Apps have no REST surface today, so either compose it from `/api/doc` calls or place the resource in `astra-server` as `StmsCopilotResource` does. Prefer the first, and measure it with 300 items.

## Verification

- [x] `pricing.js` passes the same cases as `PriceCalculator`.
- [x] Browser walkthrough: go offline, sell 5 times, reload, reconnect; the server has exactly 5 sales.
- [x] Killing the tab during a sync neither loses nor repeats a sale.
- [ ] A drink with two modifiers paid in cash takes at most 6 taps. Accepted at 7 taps for now; to be judged with staff at a counter.
- [x] No access token is stored in the service worker cache.
- [x] Item and customer text is written with `textContent`, never as HTML.

## Risks

- iOS may clear storage of a site not added to the home screen. Installing is part of till setup, and unsynced sales show a count at all times.
- A lost or wiped device loses its unsynced sales. State this limit in the documentation.
