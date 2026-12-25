---
phase: 4
title: "Recipes and stock documents"
status: in-progress
priority: P1
effort: ""
dependencies: [3]
---

# Phase 4: Recipes and stock documents

## Goal

A shop can receive goods, count stock and say what each drink is made of.

## Before this phase

The general ledger (`astra_ledger`) needs its own change first, because stock documents will post to it all day:

- Creating a month still takes an `ACCESS EXCLUSIVE` lock on the whole table and blocks every tenant until the transaction commits.
- `LedgerStore.ensurePartition` remembers a partition even when the transaction that created it rolled back. Later rows of that month then land in the default partition, and creating the month fails from then on.
- The application role can `TRUNCATE` the table, for all tenants at once.

The remedy is the one used for the stock ledger in `V10__stock_ledger.sql`: build the month as a finished table and attach it, have no default partition, remember nothing, and refuse `TRUNCATE`. In addition, rows already in the default partition must be moved to their months. Back up the database before that migration.

## Design

New app `astra-apps/erp-stock`.

- **`Recipe`** (submittable): sellable item, yield, ingredient rows (item, quantity, unit, waste percent). One active recipe per item and size. An ingredient must be a stocked item; recipes inside recipes are not in this release.
- **`StockEntry`** (submittable), with purposes:

| Purpose | Stock | General ledger |
| --- | --- | --- |
| Receipt | In, at the entered cost | Debit inventory, credit cash, bank or payable |
| Issue (waste, staff meals) | Out | Debit the chosen expense, credit inventory |
| Transfer | Out and in at the same cost | None, when both warehouses share an account |

- **`StockCount`** (submittable): counted quantities. Submit posts the difference from the balance at that moment. The expected quantity is filled by a hook and read-only.
- Accounts come from an `InventoryAccounts` settings DocType, not constants. Ship a Vietnamese starter set that an accountant must confirm.
- A revaluation returned by `StockLedger.post` is posted to cost of goods sold in the same voucher. Stock is posted before the general ledger, and every returned row once. A receipt posts the value the stock ledger returns, not its own product of quantity and rate.
- Cancel reverses the stock, then the general ledger, and then posts the `Revaluation` rows the stock reversal returned to cost of goods sold.

## Files

- Create `astra-apps/erp-stock/`: DocTypes, `StockEntryHook`, `StockCountHook`, `RecipeHook`, `RecipeExpander`, message files
- Modify root `pom.xml`, `astra-bom`, `astra-server/pom.xml`, `application.yml`
- Create `astra-server/src/test/java/io/astra/server/StockDocumentsTest.java`

`RecipeExpander` turns item, size, toppings and quantity into ingredient movements. The POS app must not import it across modules, so its result is reached through a small SPI interface, `io.astra.spi.stock.Consumption`.

## Verification

- [x] Receiving 2 cartons of 12 litres adds 24 litres at the right unit cost.
- [ ] Selling 1 latte with an extra shot consumes the expected milk and coffee.
- [ ] Changing a recipe does not change the cost of past sales.
- [x] Inventory accounts equal stock value after each document and after each cancel.
