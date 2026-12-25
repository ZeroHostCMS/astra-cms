---
phase: 6
title: "Shift, sale and return"
status: in-progress
priority: P1
effort: ""
dependencies: [4, 5]
---

# Phase 6: Shift, sale and return

## Goal

The server accepts shifts, sales and returns, prices them and moves stock.

## Design

New app `astra-apps/pos`.

| DocType | Notes |
| --- | --- |
| `PosRegister` | One till: store, warehouse, receipt prefix, payment methods, bound device |
| `PosShift` (submittable) | Draft is open, submitted is closed. Opening cash, register, cashier, business date |
| `PosSale` (submittable) | Named by `receipt_id`, a UUIDv7 made on the device. Rows: `lines`, `payments` |
| `ModifierGroup` | Sizes, toppings, sugar and ice levels, with price changes and ingredient changes |
| `PosPromotion` (submittable) | Declarative promotion; see below |

**Sale**

- Human-readable receipt number: register prefix, date and device counter. It is unique because one register is bound to one device.
- Payments: `Cash` with change, or `VietQR` confirmed by the cashier. The document says who confirmed; it never claims the bank did.
- Submit calls `Consumption` and `StockLedger`, and saves the consumed ingredients and cost in a `PosSaleCost` document, so a return reverses exactly that. It is separate because cashiers may read the sale but not its cost.
- A sale keeps the device time and the server's receive time. A clock more than 10 minutes off is flagged.
- At most one open shift per register, enforced under a lock on the register.

**Price and promotion**

- `PriceCalculator` takes the menu, modifiers, active promotions, the time and the cart. It uses integer minor units only.
- `PosPromotion` supports: percent off, amount off, buy N get M, and combo price; limited by items or groups, weekdays, hours, dates and stores. Conflicts are settled by priority, then by the best price for the customer. One promotion per line.
- `store-manager` and `admin` may submit a promotion, including their own draft; `release-bot` may only create drafts. Stopping one early is a cancel.
- Each sale stores the price book version the device used. The server recalculates with that version. A difference sets `price_check: Mismatch` with both totals; the sale is still accepted.
- Shared cases in `pos-pricing-cases.json` are run by Java here and by JavaScript in phase 8.

**Return**

- A return is a `PosSale` of kind `Return` linked to the original, belonging to the current shift.
- The original is locked; the total returned can never exceed what was sold, including across several returns.
- Each line has `restock`: false by default for made drinks, true for packaged goods.
- Only `store-manager` and `admin` may submit a return. The hook checks this through `Caller`, because a DocType rule cannot tell a return from a sale. A submitted sale is corrected by a return, not a cancel.

## Files

- Create `astra-apps/pos/`: DocTypes, `PosShiftHook`, `PosSaleHook`, `PriceCalculator`, `PriceBook`, `PosPromotionHook`, message files
- Create `astra-apps/pos/src/main/resources/META-INF/astra/pos/pos-pricing-cases.json`
- Create unit tests beside `PriceCalculator` and `astra-server/src/test/java/io/astra/server/PosSaleTest.java`

## Verification

- [ ] At least 60 shared pricing cases, including midnight, weekday limits, rounding and competing promotions.
- [ ] A tampered price is accepted, flagged and visible to the manager.
- [ ] Two simultaneous returns of the same line cannot refund it twice.
- [ ] A cashier sells only in a shift they opened, reads only their own sales and shifts, and gets 403 on `PosSaleCost`.
- [ ] A cashier who submits a return gets 403.
- [ ] Payments must equal the total; change is given only from cash.
