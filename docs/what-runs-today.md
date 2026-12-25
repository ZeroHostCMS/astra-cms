# What Runs Today

Requirements: JDK 25, Docker Desktop, `kubectl`, and `k3d` (k3s in Docker). The Maven wrapper is included.

```bash
# Tests: starts a throwaway PostgreSQL via Dev Services and proves tenant isolation end to end
./mvnw -pl astra-server -am test

# Option A: local dev with live reload (PostgreSQL + Redis + Keycloak on :8180 via Docker Compose)
make infra-up && make dev

# Option B: local Kubernetes (k3d: 2 kernel pods, PostgreSQL, Redis, Keycloak, Seata, Rust CDC worker, Traefik ingress)
make k3d-up          # API on http://localhost:8080/api, login page under /auth (ASTRA_PUBLIC_URL to change)
make demo            # two tenants, hooks, naming series, row-level security, validation
make demo-iam        # sign-in, tenant roles, permissions, member provisioning, self-join
make k3d-down

# Astra Express: the courier demo from docs/use-case-01.md (full feature set on Option B; scripts need Bash 5)
make demo-seed       # two tenants of orders, waybills, tickets, ledger and overlays, through the REST API
open http://localhost:8080/desk/                  # metadata-driven Desk UI (+ /desk/compare.html)
make demo-express    # 15 scenes; SCENES="4 5" PAUSE=0 to pick and skip pauses
make demo-hrm && make demo-stms && make demo-sso   # HR and payroll, vehicle routing, SAML SSO + SCIM
make demo-tiers      # plugin tiers 0/1/2, canary by pod, rollback, rules as data; PAUSE=0 runs straight through
scripts/mcp-claude.sh tuan saigon-express          # register Astra's MCP server with Claude Code

# Benchmarks of the plugin tiers (docs/benchmark.md)
scripts/bench/plugin-tiers/run-jvm.sh              # in-process: cost per tier, pricing layers, hot swap, leaks (no Docker)
scripts/bench/plugin-tiers/run-cluster.sh          # on k3d: orders/s through layered pricing, rollouts under traffic
```

What the demo exercises, all from real code in this repository:

| Mechanism | Where |
| --- | --- |
| Tenant resolved from `X-Astra-Tenant` or subdomain, bound in a `ScopedValue`, never a parameter | `astra-kernel` `TenantResolverFilter`, `astra-spi` `TenantContext` |
| Row-level security on every statement via a transaction-local setting; kernel refuses to start as a superuser or `BYPASSRLS` role | `astra-doctype` `DocumentStore`, `RowLevelSecurityGuard`, Flyway `V1__astra_doc.sql` |
| DocType loaded from app YAML, validated, served at `/api/doc/{doctype}` and `/api/doctype` | `astra-doctype` registry and resources |
| Cluster-safe, per-tenant naming series (`ART-00001`): gap-free, or block-allocated with `gapless: false` | `SeriesService` |
| Tier 0 app contributing a DocType and a lifecycle hook through `astra-spi` only | `astra-apps/cms` |
| Virtual threads per request (`@RunOnVirtualThread`), Quarkus 3.39 on JDK 25 | `DocResource`, `astra-server` |
| Sign-in through Keycloak 26 with the Astra login theme (vi/en); bearer tokens verified by the server; tenant roles from Keycloak groups `/tenants/<tenant>/<role>`; tenant admins provision members and public users self-join | `astra-iam`, `deploy/keycloak`, [docs/iam-mobile-integration.md](iam-mobile-integration.md) |
| DocType permission rules per tenant role (`read`, `create`, `write`, `if-owner`), enforced by the generated API | `DocPermissions`, `article.doctype.yaml` |
| `read: own`: a role reads only the documents its user owns; lists filter by owner in SQL, another person's document answers 404 in REST and not found in MCP, and replicas, the general and stock ledgers and app tools need full read | `PermissionRule`, `DocPermissions`, `DocumentStore.page` |
| Submittable lifecycle (draft → submitted → cancelled → amend) with hooks that write other documents in the same transaction | `DocumentStore.submit/cancel/amend`, `DocumentService`, `astra-apps/express` |
| Create and submit in one transaction (`POST /api/doc/{doctype}?submit=true`), and repeat a create request safely with `Idempotency-Key`: the repeat answers with the document the first request made ([contract](blueprint/doctype-engine.md#3-document-lifecycle-versions-and-amendments)) | `DocResource`, `DocumentStore.create`, `IdempotencyStore`, `V11__idempotency.sql` |
| `projected: true` fields become online expression indexes (`CREATE INDEX CONCURRENTLY`) on the leakproof `astra_field` accessor, so list filters use them under row-level security; `projected: materialised` adds a typed column for range filters (`field__gt`, `__lt`) | `ProjectionIndexer`, `MaterialisedProjections`, `GET /api/doctype/{name}/projections` |
| Child tables: a `Table` field holds up to 500 rows of a DocType declared `kind: child`, with the same checks as the document's own fields; errors name the row (`lines[2].qty`), rows keep a `row_id` across edits, Desk edits them as a grid, and `pii` cells are masked for agents | `ChildRows`, `DocumentValidator`, `Document.rows` |
| Link fields validated inside the tenant; read-only fields owned by hooks; dated series (`ORD-.YYYYMMDD.-.#######`) | `DocumentStore`, `DocumentValidator`, `SeriesService` |
| Desk UI generated from DocType metadata, with an API inspector and a two-tenant compare view | `astra-server` `META-INF/resources/desk` |
| Append-only ledger (triggers refuse `UPDATE`, `DELETE` and `TRUNCATE`), monthly partitions, balanced double entry, reversals; a posting date must be between ten years before and one year after the tenant's today; maker/checker (segregation of duties) on submit | `V3__ledger.sql`, `V12__ledger_months.sql`, `LedgerStore`, `GeneralLedger` SPI, `DocPermissions` |
| Stock ledger: quantity and value per item and warehouse in an append-only, month-partitioned table, posted in the transaction of the document that moves the stock. Moving-average cost; stock may go below zero, is then costed at the last known rate, and the next receipt posts the difference as a revaluation. A voucher posts once and is reversed at its original value, and goods that a reversal would leave at an absurd cost are revalued at the last known rate; every change of value is returned to the caller for the general ledger. Balances can be rebuilt from the ledger. Whoever may read all `Warehouse` documents may read it at `GET /api/stock/balances` and `/api/stock/entries`; cashiers may not. Limit: movements are valued in the order they are posted, so one with an earlier date keeps its date but does not change the cost of anything posted before it. `StockEntry` and `StockCount` post to it | `V10__stock_ledger.sql`, `StockLedgerStore`, `StockValue`, `StockLedger` SPI, `StockResource` |
| Per-tenant DocType overlays applied at runtime, without a restart | `Overlays`, `DocTypeOverlays`, `tenants/*/overlays` |
| Languages, time zones and currencies per tenant: errors with stable codes in English and Vietnamese by `Accept-Language`, translated DocType labels and content, business dates in the tenant's zone, ISO 4217 amounts, exchange rates and a ledger that keeps the transaction and the base amount ([guide](internationalisation.md)) | `Catalog`, `LocaleResolverFilter`, `TenantSettingsService`, `BusinessClock`, `ExchangeRateService`, `LedgerStore`, `V9__ledger_currency.sql` |
| ERP core: master data that business apps share: `Company` (one per tenant), `Store`, `Warehouse`, `UoM`, `ItemGroup`, `Item` with other units and their factors, `TaxCategory`, `Customer` and `Account`, with VAT-inclusive sale prices and permissions for cashiers, store managers and accountants. An item that has moved in the stock ledger keeps its stock unit, and one with a stock balance stays stocked. No purchasing or point of sale yet, and no document uses the tax method so far | `astra-apps/erp-core`, `ItemHook`, `StoreHook`, `CompanyHook` |
| Recipes: a submitted `Recipe` says what one sellable item, or a batch of them, is made of, for one size or for every size without a recipe of its own; `l` and `L` are one size. Ingredients are stocked items in any unit the item lists, and waste is a percentage added to the quantity: 200 ml with 5% takes 210 ml. Submitting a recipe replaces the active one of that item and size in the same transaction; cancelling it leaves none. `Consumption` turns sold lines, with ingredients added, taken away or set to a share of the recipe ("no sugar", "half sugar"), into the quantities to take from stock; what it cannot take, such as an ingredient whose unit was removed, is reported and does not stop the sale. Admins and store managers write recipes, accountants read them, cashiers and `release-bot` do not see them. Nothing calls `Consumption` yet: there is no sale document | `astra-apps/erp-stock`, `RecipeHook`, `RecipeExpander`, `Consumption` SPI |
| Stock documents: `StockEntry` (goods received, issued or transferred, in any unit the item lists) and `StockCount` (what was counted in a warehouse; an item may be counted in several units; submitting takes the difference from the stock at that moment and dates the count that day, so a month-end count must be submitted on the last day of the month). Submitting posts the stock ledger and one voucher in the general ledger in one transaction, and cancelling takes both back. A receipt is worth exactly quantity times price, rounded to the currency. `InventoryAccounts`, one per tenant, names the accounts, with another inventory account per warehouse where needed; a warehouse that holds stock keeps its account, and an account becomes an inventory account only while its balance is zero. Change the inventory accounts at a quiet time: the change waits for the documents that are posting, which can take long when they post without a pause. Whoever enters a receipt or an issue may pick a `StockReason` ("Owed to supplier", "Staff meals") and never an account: the accountant has given each reason its account, and without one the usual account of `InventoryAccounts` applies. A document that posted to an account which holds stock now cannot be cancelled. `make demo-seed` fills in accounts and reasons for the Vietnamese demo tenants; they are a proposal that an accountant must confirm. Admins and store managers work with the documents, accountants read them and set accounts and reasons, cashiers and the agents' `release-bot` see none of them. Limits: an inventory account stays equal to the stock only while nobody posts to it by other means, and the cost goes into stock as entered, and input VAT is not booked separately, so a company under the deduction method enters prices without VAT and books that VAT itself | `astra-apps/erp-stock`, `StockEntryHook`, `StockCountHook`, `InventoryAccountsHook`, `StockReasonHook`, `StockDocumentsTest` |
| Tier 2 sandbox: tenant WebAssembly (Rust-built) on Chicory with memory cap and deadline | `astra-plugin-host`, `astra-apps/express/wasm` |
| MCP server (Streamable HTTP) with the caller's token, tenant and permissions; `pii` fields masked; app-contributed tools | `astra-ai`, `McpTool` SPI |
| Rust CDC worker decoding `pgoutput` into replica tables; Sync-Aware LSN (`X-Tx-LSN`, `X-Required-LSN` → `202 Sync Pending`) | `astra-cdc-rust`, `SyncAwareLsnFilter`, `ReplicaResource` |
| Apache Seata 2.6 global transactions: AT branch on a module schema, TCC branch on Redis, kernel commits last | `astra-tx-seata`, `OrderCreditHook`, `PickupCapacity` |
| HRM (HR and payroll) on Frappe HRMS concepts: attendance drives payment days, a Payroll Entry computes salary slips in parallel on virtual threads, the courier KPI bonus is tenant Wasm, and submit posts one accrual voucher through `GeneralLedger` in the same transaction | `astra-apps/hrm`, `PayrollEntryHook`, `SalaryCalculator` |
| STMS: vehicle routing with Timefold Solver (capacity and time windows as hard constraints), re-solving on live events, MCP tools and a dispatch copilot (the language model is a scripted mock for the demo; the solver and tools are real) | `astra-apps/stms`, `RoutePlanner`, `Replanner`, `DispatchCopilot` |
| SAML 2.0 SSO through Keycloak brokering (signed assertions, IdP groups become tenant roles) and per-tenant SCIM 2.0 Users/Groups at `/scim/v2`, with the tenant taken from the token | `deploy/keycloak/realm`, `astra-iam` `ScimResource`, `ScimDirectory` |
| Tier 1 isolated-JVM plugins (a class loader per version that sees only the JDK and the SPI, bulkhead, `PartnerHttp` capability) and one release path for Tier 1, Tier 2 and rules: approval by an admin, canary by pod, automatic rollback, per-tenant and per-customer pins; prices as Drools rules that analysts edit (allowlist-checked), inherited by a customer's own Wasm pricing plugin | `astra-plugin-host` `jvm`, `rollout`; `astra-kernel` `rules`; `astra-apps/express-integrations`; `LayeredPricing` |

Not in the thin slice yet: row-level permission conditions, signed artifacts and SBOM for releases, audit hash-chain, field encryption, Apache Doris, AI agents beyond MCP tools, and a full Desk (dashboards, reports). The [roadmap](roadmap.md) sequences them. The [tour](tour.md) shows the demo in one video.
