---
phase: 2
title: "Shared ERP master data"
status: completed
priority: P1
effort: ""
dependencies: [1]
---

# Phase 2: Shared ERP master data

## Goal

A new `astra-apps/erp-core` app owns the master data every business app shares.

## Design

| DocType | Purpose |
| --- | --- |
| `Company` | Legal name, tax code, address, tax method; at most one per tenant in this release |
| `Store` | Branch: address, default warehouse, active flag |
| `UoM` | Unit and whether fractions are allowed |
| `ItemGroup` | Menu section |
| `Item` | Code, translatable name, group, stock unit, `stocked`, `sellable`, sale price, tax category, image, active flag |
| `Warehouse` | Stock location, linked to a store |
| `TaxCategory` | Taxable with a rate (0 included) or exempt without one, and the label used on lines and invoices |
| `Customer`, `Account` | Moved from `express` unchanged |

- **Moving is safe for data:** documents are keyed by DocType name, not by app. Keep the names, fields and permissions identical; change only the owning app.
- `Customer` still carries courier fields such as `monthly_orders`. They stay for compatibility. An app-level way to extend another app's DocType is a separate decision, not part of this release.
- **Tax method** on `Company` is `Deduction` (VAT per line) or `Direct` (tax on revenue, no VAT line on the receipt). Rates are data, never Java constants.
- `sale_price` includes VAT: it is what the customer pays.
- Conversions: an `Item` has child rows of other units (`ItemUnit`) with a factor to the stock unit, for buying (1 carton = 12 litres) and for recipes (1 ml = 0.001 litres).
- Images are limited to 1 MB by the kernel. The POS list endpoint must not carry them inline; see phase 8.

**Reading only your own documents.** `PermissionRule` has all-or-nothing reads: `if-owner` narrows writes only. Add `read: own` beside `read: true`. Lists filter by owner in SQL, so paging and cursors stay correct; a single read of someone else's document answers 404, so it does not reveal that the name exists. A `Link` to somebody else's document is still accepted, so it tells that the name exists; this is kept so that a return can name a sale another cashier took. The rule applies to REST, MCP search and get, and to `/api/doctype` permissions as reported to clients. Replica and ledger reads need full read permission. Existing DocTypes behave as before.

## Files

- Create `astra-apps/erp-core/` (`pom.xml`, `ErpCoreApp.java`, DocTypes, both message files, `beans.xml`)
- Move `customer.doctype.yaml`, `account.doctype.yaml` out of `astra-apps/express`; modify `ExpressApp.java`
- Modify root `pom.xml`, `astra-bom`, `astra-server/pom.xml`, `application.yml` (roles, watched resources)
- Modify `deploy/keycloak/realm/astra-realm.json`: roles `cashier` and `store-manager` for demo tenants
- Modify `astra-spi/.../doctype/PermissionRule.java`, `astra-doctype/.../permission/DocPermissions.java`, `DocTypeLoader.java`, `DocumentStore.java`, `DocResource.java`, `ReplicaResource.java`, `astra-ai/.../McpServer.java`
- Create `astra-server/src/test/java/io/astra/server/ErpCoreTest.java`, `OwnReadPermissionTest.java`

## Steps

1. Create the module and move the two DocTypes; run the whole suite before adding anything.
2. Add the new DocTypes with Vietnamese translations, then their hooks (one company, unit factors above zero). Locking the stock unit once stock has moved needs the stock ledger, so phase 3 does it.
3. Implement `read: own` with tests for list, cursor paging, get and MCP.
4. Add roles. A cashier reads the menu but not customers, costs or the chart of accounts.

## Verification

- [x] Existing courier, HRM, STMS and Seata tests pass with no assertion changed.
- [x] A database seeded before the move serves its customers and accounts after it.
- [x] A cashier gets 403 on `Customer` and `Account`.
- [x] With `read: own`, lists and pages contain only the caller's documents, and another person's document gives 404 in REST and not found in MCP.
- [x] `erp-core` imports only `io.astra.spi.*`.
