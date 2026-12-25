---
title: "Astra POS: first release for cafés and small food shops"
description: "Child tables, shared ERP master data, a stock ledger with recipes, and an offline-capable POS whose promotions an agent can propose and a person approves."
status: in-progress
priority: P1
effort: ""
branch: feat/astra-pos
tags: [feature, backend, frontend, database, api]
blockedBy: []
blocks: []
created: 2026-12-24
---

# Astra POS: first release for cafés and small food shops

## Outcome

A café in Vietnam can open a shift, sell with sizes and toppings, take cash or VietQR, keep selling without internet, refund, close the shift and count cash. Stock is right after every synced sale and the books balance after every shift. An agent can propose a promotion backtested on past receipts; only a person can approve it.

## Decisions

Accepted by the user on 2026-12-24: cafés and small food shops first; Vietnam first; stock posts per sale and accounting per shift; AI stays out of checkout.

Made while planning, open to change:

| Decision | Reason |
| --- | --- |
| Recipes are in scope | A café sells drinks but stocks milk and coffee; without recipes its stock figures mean nothing |
| Promotions are declarative data, not Drools | Drools runs only on the server. The same promotion must give the same price on an offline till |
| The server re-prices each sale but never refuses one for a price or stock difference | The customer has already paid and left; it flags the sale for review instead |
| Stock may go negative | An offline till cannot check stock; negatives are reported, not blocked |
| A new `einvoice.retail` slot | Changing `EInvoiceProvider` would break the released courier plugins |
| A cashier reads only their own sales and shifts; managers read every store of the tenant | Reads are all or nothing per DocType today. Phase 2 adds `read: own`; limits per store wait for row-level permission conditions |
| Sale costs live in their own DocType | There are no field-level permissions, so a cost on the sale would be visible to cashiers |
| No segregation of duties on promotions | A one-person café must be able to approve what an agent drafted with the owner's token |
| One tenant is one company, with many stores | Enough for the target shops; multi-company consolidation comes later |
| Stock values are rounded to the base currency when posted | Otherwise the stock ledger and the inventory account drift apart by rounding; the remainder stays with the goods left |
| After a reversal, an average cost more than 2 times or less than half the last purchase rate is corrected to that rate | Cancelling out of order can otherwise leave goods worth nothing or several times their price |

## Non-goals

SaaS sign-up, plans and billing (the next plan); managers limited to one store; purchase orders and supplier payables; tables, reservations and split bills; loyalty and gift cards; delivery marketplaces; automatic bank confirmation of QR payments; barcode scales, ESC/POS printers and cash drawers; batches, serials and expiry; native mobile apps.

## Public contracts

| Surface | Contract |
| --- | --- |
| DocType YAML | `kind: child`; `{ name: lines, type: Table, options: PosSaleLine }`; `read: own` in a permission rule |
| Errors | Fields in rows are reported as `lines[2].qty`, with existing codes |
| REST | `POST /api/doc/{doctype}?submit=true` with `Idempotency-Key`: create and submit in one transaction, safe to retry |
| SPI | New `io.astra.spi.stock.StockLedger`; `DocumentService.lock`; `io.astra.spi.integration.RetailInvoiceProvider` |
| Roles | `cashier`, `store-manager` |
| Screen | `/pos/` |

## Phases

| # | Phase | Status |
|---|-------|--------|
| 1 | [Child tables](./phase-01-child-tables.md) | Completed |
| 2 | [Shared ERP master data](./phase-02-erp-core-master-data.md) | Completed |
| 3 | [Stock ledger](./phase-03-stock-ledger.md) | Completed |
| 4 | [Recipes and stock documents](./phase-04-recipes-and-stock-documents.md) | Completed |
| 5 | [Atomic, retry-safe submit](./phase-05-atomic-idempotent-submit.md) | Completed |
| 6 | [Shift, sale and return](./phase-06-pos-shift-sale-return.md) | Completed |
| 7 | [Shift close and posting](./phase-07-shift-close-and-posting.md) | Completed |
| 8 | [POS screen and offline mode](./phase-08-pos-screen-offline.md) | In progress |
| 9 | [Retail e-invoice](./phase-09-retail-einvoice.md) | In progress |
| 10 | [Agent promotions and shift investigator](./phase-10-agent-promotions-and-shift-investigator.md) | In progress |
| 11 | [Demo, documentation and review](./phase-11-demo-docs-review.md) | Pending |

Order: 1, 2, 3, 4 in sequence. Phase 5 needs only 1. Phase 6 needs 4 and 5. After 6, phases 7 to 10 can proceed, except that 10 needs 7. Phase 11 is last.

## Acceptance criteria

- [ ] A sale taken offline and sent three times creates one receipt, one stock movement and one e-invoice.
- [ ] The device and the server give the same total for every shared pricing test case.
- [ ] After closing a shift, the voucher balances and equals the sum of its receipts; stock value in the stock ledger equals the inventory accounts.
- [ ] Two tenants cannot see each other's items, stock, sales or shifts, in REST, MCP and raw SQL under the app role.
- [ ] `release-bot` can draft and backtest a promotion and gets 403 when it tries to submit one, and no MCP tool can submit for any caller.
- [ ] A cashier cannot read another cashier's sales, or any cost, through REST or MCP.
- [ ] Apps import only `io.astra.spi.*`; the courier, HRM and STMS tests still pass unchanged in meaning.
- [ ] `./mvnw test` passes.

## Rules for every phase

Clean room: no ERPNext code, schema, field lists or UI. Every caller-visible message has a code in `messages.properties` and `messages_vi.properties`. Back up the database before trying a migration on existing data. New DocType files are added to `watched-resources` in `application.yml`.

## Must be settled before a real shop goes live

1. **Tax and invoice rules.** Secondary sources disagree on thresholds and on who must issue invoices from a cash register, and none found covers returns. An accountant must confirm the tax methods, accounts, required invoice content and return handling against the current decrees.
2. **E-invoice provider.** Phase 9 proves the flow with the partner sandbox. A real shop needs a contract and credentials with a licensed provider.

Neither blocks development of phases 1 to 8.
