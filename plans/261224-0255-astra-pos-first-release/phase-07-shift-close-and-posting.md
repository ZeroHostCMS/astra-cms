---
phase: 7
title: "Shift close and posting"
status: pending
priority: P1
effort: ""
dependencies: [6]
---

# Phase 7: Shift close and posting

## Goal

Closing a shift counts the cash and posts one balanced voucher.

## Design

- The cashier enters counted cash before seeing the expected amount. `PosShift` then shows the difference. A difference above the store's limit needs a manager to close.
- Closing takes an exclusive lock on the shift; each sale takes a shared one. A sale is therefore either in the totals or refused as `pos.shift.closed`, never missed.
- One `GeneralLedger` voucher per shift: debit cash and bank by payment method, credit revenue, credit VAT when the company uses the deduction method, debit cost of goods sold and credit inventory, and the cash difference to its own accounts. Cost and inventory are the sum of every row, revaluations included, that the stock ledger returned for the shift's sales and returns. Those values are already rounded to the base currency, so the voucher adds them up and never rounds or recalculates a cost.
- Discounts reduce revenue. Returns reduce revenue and payments, and restore cost only for restocked goods.
- Accounts come from a `PosAccounts` settings DocType. A missing account is reported when a shift opens, not at closing time.
- The voucher uses the shift's business date, so a café that closes after midnight reports on the right day.
- Totals are read in full. If the shift exceeds the read limit, closing fails with a message; it never posts a partial total.

**Late sales.** A till can come back online after its shift was closed from another device. Such a sale is accepted with `late: true`, posts its own voucher dated today, and marks the shift for review. The closed shift's figures are not changed. The device sends `late=true` only after the server answered `pos.shift.closed`.

**Reopening** a closed shift is not offered. Corrections are returns or accounting entries.

## Settle before building

- **Late sales and receipt numbers.** A new shift starts counting at the first number after the submitted receipts of its register and day (`first_counter`). An unsent sale of the closed shift may carry a number the new shift has already used. It must not be refused as `pos.sale.receipt-number-taken`, or an honest sale is lost.
- **Order of locks.** `InventoryAccounts` shared, the shift exclusive, then the ledgers. A sale takes the same order with the shift shared.
- **Sales whose stock was refused.** A sale is kept even when its stock could not be posted. Decide how a manager posts that stock later, and how closing shows it.
- **Abandoned drafts.** Closing lists the drafts of the shift, because a draft of a closed shift can never be submitted.

## Files

- Create `PosShiftCloseHook`, `ShiftTotals`, `pos-accounts.doctype.yaml`, `LateSalePosting` in `astra-apps/pos`
- Create `astra-server/src/test/java/io/astra/server/PosShiftCloseTest.java`

## Verification

- [ ] A shift with cash, QR, discounts, VAT and a return matches a hand-calculated voucher.
- [ ] The same shift under the direct tax method posts no VAT line.
- [ ] 100 sales racing one close: every accepted sale is in the voucher exactly once.
- [ ] A late sale keeps the trial balance balanced and flags its shift.
- [ ] Inventory accounts equal stock value after closing.
