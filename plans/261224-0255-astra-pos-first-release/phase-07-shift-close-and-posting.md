---
phase: 7
title: "Shift close and posting"
status: in-progress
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

## Decisions

**Counting.** Closing takes two requests. First the cashier saves `counted_cash` on the open shift; the answer says nothing about the expected amount. The first count is kept beside a corrected one. Then the shift is submitted, which fills in the expected cash and the difference. Expected cash is the opening cash plus cash sales less cash given back. When the difference is above the limit, a cashier's submit is refused without naming the amount, and a manager submits. The opening cash cannot be changed by a cashier once the shift is open.

**`PosAccounts`.** One document per tenant: cash, bank, revenue, VAT payable, cash shortage, cash surplus, and the limit for a cash difference with exceptions per store. Cashiers cannot read it, so they do not know the limit. None of its accounts may be an inventory account, whichever of the two settings changes. Cost of goods sold comes from `InventoryAccounts`. Opening a shift needs both documents.

**What is posted.** The voucher adds up what the receipts say. Under the direct method receipts carry no VAT, so no VAT line arises. Each `PosSaleCost` states its total and its inventory account when it is written, and closing adds those; the account is the one of that moment. A total that turns negative moves to the other side of the voucher. A shift without receipts and without a difference posts nothing.

**What cashiers see.** A cashier reads their own shift, so no cost, margin or account appears on `PosShift`.

**Stock that was not posted.** The closed shift counts the receipts whose stock was incomplete or refused. A manager corrects the stock with a `StockCount` or a `StockEntry`, which post both ledgers. There is no separate way to post a receipt again.

**Drafts.** The closed shift counts the receipts that were never submitted. They do not stop the closing.

**Late sales.**
- Stock and voucher of a late sale are both dated today. The voucher belongs to the sale.
- A late receipt always gets its printed number with `-L` appended, and `-L2` and so on when that is taken. It can therefore never take a number from a receipt of the next shift, and is never refused for its own.
- The shift counts its late sales with their total and their cash, because that cash was probably booked as a surplus when the shift closed. An accountant corrects it.
- `late` on a sale whose shift is still open is ignored. A return is never late.

**Order of locks.** `InventoryAccounts` shared, the shift (exclusive to close or for a late sale, shared for a sale), the receipt, the stock ledger, the general ledger.

## Files

- Create `PosShiftCloseHook`, `ShiftTotals`, `pos-accounts.doctype.yaml`, `LateSalePosting` in `astra-apps/pos`
- Create `astra-server/src/test/java/io/astra/server/PosShiftCloseTest.java`

## Verification

- [ ] A shift with cash, QR, discounts, VAT and a return matches a hand-calculated voucher.
- [ ] The same shift under the direct tax method posts no VAT line.
- [ ] 100 sales racing one close: every accepted sale is in the voucher exactly once.
- [ ] A late sale keeps the trial balance balanced and flags its shift.
- [ ] Inventory accounts equal stock value after closing.
- [ ] A cashier sees neither the expected cash before counting nor any cost, and cannot close with a difference above the limit.
- [ ] A late sale whose number the next shift has used is kept, and so is that shift's sale.
