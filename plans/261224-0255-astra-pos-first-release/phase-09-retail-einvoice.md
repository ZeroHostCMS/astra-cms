---
phase: 9
title: "Retail e-invoice"
status: completed
priority: P2
effort: ""
dependencies: [6]
---

# Phase 9: Retail e-invoice

## Goal

Each submitted sale gets an electronic invoice through a country plugin, without delaying checkout.

## Gate

First, read the current Vietnamese decrees and circulars from official sources and record the required content, timing, thresholds and treatment of returns in `research/vn-retail-einvoice.md`. Have an accountant confirm it. The contract below may change as a result. If this is not confirmed, the phase may still run on the sandbox, but nothing may claim legal compliance.

## Design

- New slot `einvoice.retail` with `io.astra.spi.integration.RetailInvoiceProvider`. The request has seller, store, register, optional buyer (name, tax code), decimal quantities, unit, unit price, discount, tax rate per line, tax method, payment method and the receipt ID.
- Operations: `issue` and `correct` (for a return). The answer has number, tax authority code, lookup code and status.
- `RetailInvoiceJob` follows `EInvoiceJob`: claim, call outside the transaction, write system fields. Statuses: Pending, Pending (no provider), Issuing, Issued, Refused.
- The provider must be idempotent on the receipt ID, or look it up before issuing again. The self-test of the slot checks this.
- The receipt prints without waiting. A reprint shows the lookup code when it exists.
- A return waits until its original is issued.
- Buyer name and tax code are `pii`.

**Decisions**

- The state of an invoice is a document of its own, `PosInvoice`, one for each submitted sale or return and created in the same transaction. A submitted receipt never changes, and an invoice that fails or waits does not touch it.
- The Vietnamese provider is SePay eInvoice, chosen by the product owner on 2026-12-25. The plugin is `retail-einvoice-sepay`; the SPI and the POS app know nothing about SePay. Its API answers later, so issuing has a state "accepted, not finished". Its unique `reference_code` is derived from the receipt ID, which is what prevents a second invoice.
- Open with SePay and the accountant: whether it offers invoices generated from a cash register, quantities with more than two decimals, sales that arrive on a later day, and whether a decreasing adjustment is right for returned goods.
- The buyer is part of the sale: `buyer_name`, `buyer_tax_code`, `buyer_address`, `buyer_email`, all optional and `pii`.

## Files

- Create `astra-spi/.../integration/RetailInvoiceProvider.java`, `RetailInvoiceJob` and the slot contract in `astra-apps/pos`
- Create plugin `astra-apps/express-integrations/retail-einvoice-sepay` and extend the partner sandbox
- Create `astra-server/src/test/java/io/astra/server/RetailInvoiceTest.java`

## Verification

- [x] A provider that times out after issuing does not produce a second invoice. `RetailInvoiceTest.aProviderThatTimesOutAfterIssuingMakesNoSecondInvoice`.
- [x] With no provider pinned, sales continue and are invoiced once one is approved. `RetailInvoiceTest.withoutAProviderSalesGoOnAndAreInvoicedOnceThereIsOne`.
- [ ] 0.35 kg at 8% tax gives the same amounts on the receipt and the invoice. **Partly:** the invoice carries the amounts of such a receipt (`RetailInvoiceTest.theProviderGetsTheAmountsOfTheReceipt`), but the test builds the receipt itself, because the till sells whole pieces only.
- [x] Existing `einvoice-vn` and `einvoice-kh` jars load unchanged. Checked by hand with jars built from `main` and from 0.1.0; the Vietnamese one also issued invoices after both upgrades. No test in the repository repeats this.

Still open before the first real invoice: an accountant has not confirmed the rules, and nobody has contacted SePay's sandbox. The steps are in [docs/retail-invoices.md](../../docs/retail-invoices.md).

## Extension check

A second country must need only a new plugin and tax data. Prove it by running the same test with a stub provider for another country and currency.
