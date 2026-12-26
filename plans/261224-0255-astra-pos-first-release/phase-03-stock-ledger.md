---
phase: 3
title: "Stock ledger"
status: completed
priority: P1
effort: ""
dependencies: [2]
---

# Phase 3: Stock ledger

## Goal

The kernel keeps quantity and value per item and warehouse in an append-only ledger, in the same transaction as the document that moves stock.

## Design

Follow `LedgerStore`: engine in `astra-doctype`, contract in `astra-spi`, no access from Tier 1 plugins.

**Migration `V10__stock_ledger.sql`**

- `astra_stock_ledger`: append-only by trigger (`TRUNCATE` included), monthly partitions without a default partition, forced row-level security on parent and partitions. Columns: tenant, posting date, item, warehouse, `qty numeric(18,6)`, `rate numeric(28,6)`, `value numeric(18,4)`, whether it is a purchase, balance quantity and value after the row, voucher type, number and row, kind (`Movement`, `Revaluation`, `Reversal`), who and when.
- `astra_stock_balance`: one row per tenant, item and warehouse with quantity, value and last rate. It is a cache of the ledger and can be rebuilt from it.
- Unique key per voucher row and kind, held in a non-partitioned guard table, so a movement cannot post twice.

**SPI `io.astra.spi.stock.StockLedger`**

- `post(voucherType, voucherNo, date, movements)` returns the cost of each movement, needed for cost of goods sold.
- `reverse(voucherType, voucherNo)` mirrors a voucher at its original cost.
- `balance(item, warehouse)` and `balances(warehouse)`.

**Rules**

- Moving average. Every value is rounded to the decimals of the tenant's base currency (none for VND) when it is posted to stock, so both ledgers carry exactly the same amounts. The remainder stays with the goods left. Rates keep six decimals.
- Only purchases at a rate above zero set the last known rate; free goods do not. A return or a transfer sets it only when none is known and its own rate is above zero.
- After a reversal the value is corrected to quantity times last known rate when goods are left and their value is zero, has the opposite sign, or gives an average more than 2 times or less than half that rate. The correction is returned as a `Revaluation`. An average that was already that far off before the reversal, and that the reversal did not move by the same factor, is left alone.
- A document posts stock first, then the general ledger. A cancel reverses stock, then the general ledger, and then posts the `Revaluation` rows that the stock reversal returned.
- A posting date lies between 10 years before and 1 year after the business date.
- Lock balance rows in sorted (item, warehouse) order to avoid deadlocks.
- Going out below zero is allowed and costed at the last known rate. The next receipt posts a `Revaluation` row for the difference and returns it, so the caller posts the same amount to the general ledger.
- Once an item has moved, its stock unit cannot change. `StockLedger` tells the item hook in `erp-core` whether it has.
- Movements are valued in the order they are posted. Backdated revaluation is not in this release, so a posting date earlier than the item's last movement is recorded with its date but does not rewrite later costs. Document this limit.

## Files

- Create `astra-spi/.../stock/StockLedger.java`, `astra-doctype/.../stock/StockLedgerStore.java`, `astra-doctype/.../api/StockResource.java`, `V10__stock_ledger.sql`
- Modify both `messages*.properties` of `astra-doctype`, and the partition maintenance next to `LedgerPartitions`
- Create `astra-server/src/test/java/io/astra/server/StockLedgerTest.java`

## Verification

- [x] A hand-calculated sequence of receipts, sales, a negative balance and a revaluation matches to the last digit.
- [x] 50 concurrent sales of the same two items in opposite order end with the right balance and no deadlock.
- [x] `UPDATE` and `DELETE` on the ledger fail for the app role.
- [x] Raw SQL under tenant A sees no row of tenant B, on the parent and on a partition.
- [x] A rolled-back document leaves no movement.
- [x] Changing the stock unit of an item that has moved is refused; before any movement it is allowed.
- [x] Rebuilding balances from the ledger gives the stored balances.

## Risks

A popular ingredient is one locked row per warehouse, which serialises that shop's sales. Measure it at 20 sales per second for one warehouse before changing the design.
