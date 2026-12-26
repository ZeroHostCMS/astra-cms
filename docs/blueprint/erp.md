# Toward an ERP: Astra ERP on Astra

> **Target design.** This page describes where Astra CMS is going. Code samples here may not compile yet. What runs today is listed in [What runs today](../what-runs-today.md); the other design pages are in the [blueprint index](../../README.md).

Astra ERP is the proof that the platform is general. It is built the way ERPNext is built on Frappe: **every module is an app, every record is a DocType, every posting is a ledger entry**. It copies ERPNext's *shape*, not its code.

| Module (app) | Core DocTypes | Ledgers | Notes |
| --- | --- | --- | --- |
| `erp.core` | Company, Fiscal Year, Currency, Exchange Rate, UoM, Address, Contact | | Multi-company and multi-currency in the first release |
| `erp.accounts` | Account (chart tree), Journal Entry, Payment Entry, Sales Invoice, Purchase Invoice, Tax Template, Cost Center, Period Closing | **GL Entry** | Double-entry; postings are reversing, never edited; closing freezes periods |
| `erp.stock` | Item, Warehouse (tree), Stock Entry, Delivery Note, Purchase Receipt, Batch, Serial No, Valuation | **Stock Ledger Entry** | FIFO / moving average, backdated repost as a job, reservation via Redis TCC for flash-sale paths |
| `erp.selling` | Customer, Quotation, Sales Order, Pricing Rule | | Pricing rules are an extension point other apps and tenants implement |
| `erp.buying` | Supplier, RFQ, Purchase Order | | |
| `erp.manufacturing` | BOM, Work Order, Job Card, Routing | | |
| `erp.hr` | Employee, Leave, Attendance, Payroll Entry, Salary Slip | **Payroll Ledger** | |
| `erp.projects` | Project, Task, Timesheet | | |
| `erp.crm` | Lead, Opportunity, Campaign | | |
| `erp.assets` | Asset, Depreciation Schedule | GL via `erp.accounts` | |

**What runs of this today** serves a [point of sale](../pos.md) and is smaller than the table. The apps are named `erp-core`, `erp-stock` and `pos`, and their DocTypes differ from the ones above:

| Target | Runs today | Not built |
| --- | --- | --- |
| `erp.core` | `Company` (one per tenant), `Store`, `Warehouse`, `UoM`, `ItemGroup`, `Item`, `TaxCategory` with later rates, `Customer`, `Account`; `ExchangeRate` is in the kernel | Several companies in a tenant, fiscal years, addresses and contacts |
| `erp.accounts` | An append-only general ledger that apps post balanced vouchers to | Journal, payment and invoice documents, period closing |
| `erp.stock` | An append-only stock ledger with moving-average cost, `StockEntry`, `StockCount`, `StockReason`, `InventoryAccounts`, and `Recipe` for what is made to order | FIFO, batches, serial numbers, reposting of earlier dates |
| Not in the table | `pos`: registers, shifts, sales and returns, price books, promotions, and electronic invoices through a Tier 1 plugin, tried only against an imitation of the provider | |

Platform features that ERP needs and the kernel already provides:

* **Posting a Sales Invoice** touches GL Entry, Stock Ledger Entry, customer outstanding, and inventory reservations in Redis. That is one `@AstraGlobalTransactional` method: Postgres via Seata AT, Redis via TCC, all-or-nothing.
* **Month-end close** on 50 pods: period locks are DocType state, enforced by the kernel's lifecycle hooks, not by application code remembering to check.
* **Localisation** (Vietnam e-invoice, VAT, chart of accounts) ships as a Tier 1 app with overlays and fixtures, pinned per tenant, upgraded independently of `erp.accounts`.
* **Multi-currency core** already runs: amounts with an ISO 4217 code, `ExchangeRate`, and ledger entries that keep the transaction and the base amount ([guide](../internationalisation.md)). Revaluing open foreign balances and posting exchange gains and losses belong to `erp.accounts` and are not built.
* **Agents in the back office:** "create a journal entry for this bank statement line", "explain this variance" run as `AgentContributor` with role-scoped MCP tools over DocTypes, budgets, and audit.
