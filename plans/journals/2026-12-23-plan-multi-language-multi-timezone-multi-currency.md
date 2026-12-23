---
title: "Plan: multi-language, multi-timezone, multi-currency"
date: 2026-12-23
summary: "Scouted the repo and wrote a nine-phase plan for i18n, tenant time zones and multi-currency; nothing implemented yet."
---

# Plan: multi-language, multi-timezone, multi-currency

## What happened
- Scouted astra-cms: about 300 hard-coded English error strings, `LocalDate.now()` on the server zone (series, ledger, express hooks), `ShippingFeeHook` pinned to Asia/Ho_Chi_Minh, `Currency` fields are bare numbers materialised as bigint hundredths, `astra_ledger` has no currency column, and there is no tenant settings store.
- Wrote `plans/261223-0246-i18n-timezone-currency` (plan.md and nine phase files). `ak plan validate` passes. No code changed.

## Decision
User decisions (2026-12-23):
- Languages cover API messages by `Accept-Language` with stable codes, DocType and Select label translations, and translatable content fields. Desk UI is out of scope. English and Vietnamese ship.
- The tenant time zone decides business dates; `X-Astra-Timezone` only changes how Datetime values are rendered.
- Every amount has an ISO 4217 code, the tenant has a base currency, there is an ExchangeRate DocType, and the ledger stores transaction and base amounts.

Design choices in the plan (mine, open to review):
- `TenantSettings` is a DocType under row-level security, one document per tenant.
- The error body keeps `error` (English by default, wording unchanged) and adds `code` and `params`, so existing tests stay valid.
- Translations live under `data._i18n`; `data.<field>` stays the default-locale value so indexes, filters and CDC are untouched.
- Materialised currency columns move from hundredths to a fixed scale of 4.
- `astra_ledger` gains nullable `currency`, `txn_debit`, `txn_credit`, `exchange_rate`; `debit` and `credit` become base-currency amounts, so the append-only table needs no UPDATE.

## Next steps
- User reviews the plan, then implementation starts at phase 1 on branch `feat/i18n-timezone-currency`.
- Back up the database before the two migrations (currency scale, ledger currency).

> Historical work record — not durable authority. Prefer docs/specs/ADRs for current decisions.
