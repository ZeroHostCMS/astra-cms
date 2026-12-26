# The DocType Engine

> **Target design.** This page describes where Astra CMS is going. Code samples here may not compile yet. What runs today is listed in [What runs today](../what-runs-today.md); the other design pages are in the [blueprint index](../../README.md).

The DocType engine is what makes Astra a Frappe-class platform rather than a CMS with plugins. A **DocType** is a metadata document that fully describes a kind of business record. Everything a user or an agent touches is a DocType: a blog post, a customer, a sales invoice, a stock ledger entry, a workflow definition, even a DocType itself.

## 1. What a DocType declares

```yaml
# apps/astra-erp/accounts/doctypes/sales-invoice.doctype.yaml
name: Sales Invoice
module: accounts
kind: transaction                 # master | transaction | child | setup | ledger | virtual
storage: jsonb                    # jsonb (default) | ledger (append-only relational) | virtual (adapter)
submittable: true                 # draft(0) -> submitted(1) -> cancelled(2); amend creates INV-0001-1
naming: { series: "ACC-SINV-.YYYY.-.#####" }
track-changes: true               # version history on every save
track-views: false

compliance:                       # doc-level; inherited by fields unless overridden
  classification: confidential    # public | internal | confidential | restricted
  legal-basis: contract           # GDPR Art. 6: consent | contract | legal-obligation | legitimate-interest | ...
  retention: { period: 10y, from: fiscal-year-end, reason: "tax law", then: archive }
  residency: tenant-region        # data stays in the tenant's pinned region
  controller: tenant              # tenant is controller; operator is processor

fields:
  - { name: customer,        type: Link,     options: Customer, required: true, in-list: true }
  - { name: posting_date,    type: Date,     required: true, default: today }
  - { name: currency,        type: Link,     options: Currency, fetch-from: customer.default_currency }
  - { name: items,           type: Table,    options: Sales Invoice Item }
  - { name: taxes,           type: Table,    options: Sales Taxes and Charges }
  - { name: grand_total,     type: Currency, read-only: true, in-list: true, projected: true }
  - { name: outstanding,     type: Currency, read-only: true, projected: true, allow-on-submit: true }
  - { name: status,          type: Select,   options: [Draft, Unpaid, Paid, Overdue, Cancelled], projected: true }
  - { name: customer_tax_id, type: Data,     pii: true, encrypt: field, mask: "***last4", dsar: export }
  - { name: remarks,         type: Text,     pii: possible, dsar: redact }

indexes:
  - { fields: [customer, posting_date] }       # built on projected columns, created online

permissions:
  - { role: Accounts User,    read: true, write: true, create: true, submit: true, cancel: false, amend: true }
  - { role: Accounts Manager, read: true, write: true, create: true, submit: true, cancel: true,  amend: true, perm-level: 1 }
  - { role: Sales User,       read: true, if: "owner == user OR customer IN user.customers" }   # row-level

lifecycle:                       # server-side hooks, implemented in the app (Tier 0/1) or as Wasm scripts (Tier 2)
  validate:   accounts.sales_invoice.validate
  on_submit:  accounts.sales_invoice.post_gl_and_stock     # @AstraGlobalTransactional
  on_cancel:  accounts.sales_invoice.reverse_gl_and_stock

workflow: Sales Invoice Approval  # optional state machine with roles and transitions

api:
  rest: true                      # /api/doc/Sales Invoice   (list, get, create, update, submit, cancel, amend)
  graphql: true
  mcp: { tools: [search, get, create, submit], scope: role }
  version: "2026-03-01"           # date-versioned contract, served side by side with older ones
```

Running today, beyond the sample above: field type `CurrencyCode`, the attributes `translatable` (one text per language), `currency` and `currency-field` (which currency an amount is in), and a `translations` block with labels per language. See [Languages, time zones and currencies](../internationalisation.md).

Child tables also run today. The rows' DocType declares `kind: child` and only its fields; the document names it in a `Table` field:

```yaml
name: OrderLine
kind: child
fields:
  - { name: item,   type: Link,     options: Item, required: true }
  - { name: qty,    type: Float,    required: true }
  - { name: price,  type: Currency, currency-field: currency }   # a field of the row, else of the document
  - { name: amount, type: Currency, currency-field: currency, read-only: true }
```

A write replaces the whole list; send the `version` you read in `If-Match`, and the write is refused if someone saved in between. The kernel gives each row a `row_id`; a row sent back with it keeps its read-only cells. A child DocType has no documents, permissions or naming of its own, and cannot hold `Table` or `Attach` fields, nor `projected` or `translatable` ones. Hooks read rows with `Document.rows("lines")`.

Values of `Check`, `Int` and `Float` fields are checked on every write today, also in rows, in fields an overlay adds, and in what hooks and jobs set:

| Type | Accepted | Refused, for example |
| --- | --- | --- |
| `Check` | `true` or `false` | `"yes"`, `"true"`, `1` |
| `Int` | A JSON whole number that fits 64 bits. `3.0` and `1e3` are accepted and stored as `3` and `1000`. | `3.5`, `"3"` |
| `Float` | A JSON number, or a decimal as text such as `"0.12345678901234567890"`, with at most 14 digits before the decimal point and 100 after it | `"abc"`, `"1,5"`, `"NaN"`, `1e14` |

An empty field (`null` or blank text) is accepted unless the field is `required`. A `Float` is stored as it was given; send it as text when it has more digits than a JSON number keeps (about 15). A default that its own field would refuse stops the server at startup when it is in an app's DocType, and is answered with 422 when it is in an overlay. If an overlay was stored with such a default before these checks, only that default is ignored, with a warning in the log: a field the overlay adds then has no default, and a field it modifies keeps the app's. The rest of the overlay still applies. A wrong value that was stored before these checks can still be read, and the document can be edited, submitted, cancelled and amended; only a new or changed value has to be right. A list filter with a value of the wrong type answers 422, but may also say `yes`, `no`, `1` or `0` for a `Check`. It also finds these spellings where they were stored before the checks: `gift=yes` finds `true` and an old `"yes"`, `gift=true` only `true`, and `boxes=3` an old `3.0`. Other old wrong values, such as `"maybe"` in a `Check`, cannot be found by a filter. Text with the character U+0000 is refused in every field, also inside `JSON` values, because PostgreSQL cannot store it.

A permission rule can also limit reading to the user's own documents today. `read` is `true`, `false`, `own` or `tools`; the server refuses to start on any other value:

```yaml
permissions:
  - { role: cashier, read: own, create: true, write: true }   # only documents this user created
  - { role: manager, read: true }                             # every document
```

Rules add up, so a user with both roles reads everything. With `own` alone, lists and MCP searches hold only the user's documents, and reading, updating, submitting, cancelling or amending another person's answers 404, exactly like a name that does not exist. What cannot be filtered by owner needs `read: true`: replicas, the ledger, and the DocTypes an app's MCP tool names in `reads()`. With `read: tools` a role reads no document itself, in REST or MCP, but an app's MCP tool that names the DocType in `reads()` may calculate with all of them for that role; what the tool tells is the tool's responsibility. In `GET /api/iam/me`, `read` is false for `tools`; it is true for `own` as well, and `readScope` says `all`, `own` or `none`. Hooks and background jobs are not limited. Four checks still tell that a document the user cannot read exists: creating one under a name that is taken, creating one with an `Idempotency-Key` that is taken, a `Link` to a name (accepted when it exists), and amending a document that somebody else has already amended.

## 2. Storage strategy: zero-DDL by default, ledgers where it matters

Frappe creates one table per DocType and runs DDL when you add a Custom Field. Astra never runs DDL for a form change in production, and still gives accounting-grade storage where ERP needs it.

| `storage` | Used for | How it works | DDL in production |
| --- | --- | --- | --- |
| `jsonb` (default) | Masters, transactions, settings, content | Core metadata (`id`, `tenant_id`, `doctype`, `docstatus`, `owner`, timestamps, `version`) in indexed relational columns; fields in `JSONB`. Fields marked `projected: true` get a partial **expression index** on `astra_ext.astra_field(data, 'field')`, a LEAKPROOF accessor (under row-level security PostgreSQL never uses an index on `data->>'field'`), ending in `modified_at DESC` and built `CONCURRENTLY`; generated queries use the same expression so the planner picks it up. For range filters (`field__gt`, `__lt`, ...) a field can be `projected: materialised`: a typed column (Currency as bigint ten-thousandths) added as a metadata-only change, kept in sync by a trigger, backfilled in batches in the background, then indexed `CONCURRENTLY`. High-volume transaction DocTypes can opt into `partition: month`. Stored generated columns are **not** used on existing tables because PostgreSQL rewrites the table to add them. | Never for fields. Expression indexes are online, additive, and reversible (`DROP INDEX CONCURRENTLY`); materialised projections are online but take time to backfill |
| `ledger` | General Ledger entries, Stock Ledger entries, payroll postings, audit trails | Append-only, partitioned relational tables with fixed columns. Rows are never updated; corrections are reversing entries. Written only inside `@AstraGlobalTransactional` by the owning app. Partition by period for closing and archival. | Schema owned by the app, evolved with expand/contract |
| `virtual` | External systems | A `DocTypeAdapter` maps the DocType onto an ERP, CRM, or legacy database. Same API, permissions, and tools. | n/a |

**Measured performance.** This storage design was benchmarked on 5 million orders with row-level security enabled as in production, against a relational table holding the same data. After the kernel changes that came out of the benchmark, reads on JSONB are within 0.1 ms per query and within 8 % of the relational table's throughput. On a single server the whole system, including the kernel, authentication and the database, handles 400 orders per second, about twice the peak hour of 2 million orders a day. In return, JSONB needs about 70 % more storage, and aggregate reports belong on read replicas. Monthly partitioning lowers transaction throughput, so it is worth enabling only for data lifecycle management. The [DocType JSONB benchmark](../benchmark-doctype-jsonb-the-right-way.md) has the method, the full results and the tooling to repeat the measurements on your own infrastructure.

**Projection budgets.** Flexibility must not cost performance. Each DocType has a projection and index quota (default 8 projections, 12 indexes), each tenant has an overlay projection quota, and materialised projections on DocTypes above a row threshold require an approval step. Over-quota requests fail during metadata validation, before they reach a production database.

**Hot DocTypes.** A PostgreSQL `UPDATE` rewrites the whole row, so a DocType whose few fields change many times a day (stock levels, outstanding amounts, counters, status churn) bloats and keeps vacuum busy if every field lives in JSONB. Rules for these DocTypes: keep documents small, under about 2 KB, so an update does not rewrite TOAST; leave fast-changing fields unindexed where possible so updates stay heap-only (HOT), and set `fillfactor` below 100; put counters and balances in `ledger` storage or Redis; and split a hot status field into a narrow side DocType when churn is extreme. Today's `projected: materialised` columns are a typed copy kept in sync from JSONB for range filters, so they do not make an update cheaper. For the highest-churn DocTypes, `ledger` or a relational table fits better than `jsonb`.

## 3. Document lifecycle, versions, and amendments

* **Submittable DocTypes** carry `docstatus`: draft, submitted, cancelled. Submitted documents are immutable except for fields marked `allow-on-submit`. Cancelling reverses postings; **amend** creates a new revision (`INV-0001-1`) linked to the original. That is why an invoice is handled as a financial record rather than a content item.
* **Track changes** stores a diff per save; **versions** are queryable.
* **Links** are validated on write and protect referential integrity across JSONB and ledger storage; `fetch-from` copies denormalised values at write time, the way ERP documents expect.
* **Child tables** are ordered sub-documents stored inline (JSONB) or projected (ledger) by the parent's strategy.
* **Naming series** are cluster-safe: gap-free by default (the counter row is locked until the document commits, as fiscal documents need), or `gapless: false` for high-volume documents, where each instance takes numbers from a block it reserved, about 20 times faster under concurrency.

**Create and submit in one request, and retry safely.** This runs today:

```bash
curl -X POST "$BASE/api/doc/Attendance?submit=true" -H "Idempotency-Key: 0194f1c2-7a30-7c11-9d55-3f0e8a6b2c44" ...
```

`?submit=true` creates and submits in one transaction, with the hooks and permission checks of the two separate requests. If any of it fails, nothing is saved. A DocType with `transaction: global` refuses it with `doc.submit.global-transaction`; submit those in a second request.

`Idempotency-Key` works with or without `submit=true`, on creating only, for every DocType. The client chooses a new key for each document and sends the same request with the same key until it gets an answer:

| Answer | Meaning |
| --- | --- |
| 201 | This request created the document. |
| 200 with `Idempotent-Replay: true` | An earlier request created it. The body is the document as it is now, even if it was cancelled since. No hook ran. |
| 409 `doc.idempotency.conflict` | The key was used for a different request: another body, another `submit` or another `Content-Language`. The order of fields and the spelling of numbers (`5`, `5.0`) do not count. |
| 404 `doc.not-found`, naming the key | The key was used for a document that this user may not read. |
| 403 `permission.read` | A user who may not read the DocType cannot send a key, used or not. |
| 503 `doc.idempotency.busy` with `Retry-After` | An earlier request with this key is still running. Send the same request again. |
| 503 with another code and `Retry-After` | A hook met something that changes at this moment (`RetryLaterException`). Nothing was saved. Send the same request again. |
| 422 `doc.idempotency.key-invalid`, `doc.idempotency.key-repeated` | A key is 1 to 200 visible ASCII characters without spaces or commas, and a request has one. |

A repeat that arrives while the first request is still running waits for it, for at most about ten seconds. A request that failed leaves its key free. A key belongs to one tenant and one DocType, and is deleted after 90 days; after that the same request creates a new document, unless the DocType is named by a field whose value is taken.

A hook that must not run beside another one on the same document takes `DocumentService.lock(doctype, name, SHARED | EXCLUSIVE)`, which lasts until the transaction ends. Where a steady stream of `SHARED` holders could keep an `EXCLUSIVE` one waiting, everybody first calls `takeTurn`, which serves them in order of arrival.

## 4. Customisation as overlays that survive upgrades

A tenant customises an app's DocType without forking it, and the customisation **survives every app upgrade**:

```yaml
# tenants/acme-vn/overlays/sales-invoice.overlay.yaml
doctype: Sales Invoice
app-version: ">=1.2"                       # overlay applies across upgrades within this range
add-fields:
  - { name: e_invoice_code, type: Data, label: "Mã hoá đơn điện tử", insert-after: posting_date, projected: true }
set-properties:
  - { field: remarks, required: true }
  - { field: posting_date, read-only-on-submit: true }
add-permissions:
  - { role: Tax Officer, read: true }
scripts:
  validate: com.acme.e-invoice-check        # Tier 2 Wasm server script, sandboxed
client:
  form: acme-vn/sales-invoice.form.js       # sandboxed client script for Desk
```

Overlays are data, versioned, pinned per tenant, and applied at metadata-load time. An app upgrade that removes a field an overlay depends on is caught by the **conformance check** before rollout.

## 5. Everything generated from metadata

| Generated surface | From |
| --- | --- |
| REST `/api/doc/<DocType>` (list, get, create, update, submit, cancel, amend, bulk) | DocType + permissions, date-versioned |
| GraphQL types, queries, mutations | DocType + links |
| MCP tools (`doc.search`, `doc.get`, `doc.create`, `doc.submit`, app tools) | DocType `api.mcp` + role scope |
| Desk UI: form, list, kanban, calendar, tree, report builder, dashboards, workspaces | DocType fields, `in-list`, links, child tables |
| Print formats and PDF | DocType + templates |
| Notifications, email, webhooks | DocType events |
| Search and vector index | Fields marked searchable; pgvector embeddings |
| OpenAPI, JSON Schema, TypeScript and Java client types | DocType |

## 6. Reports and scripts

* **Report Builder** (saved filters, group-by, charts) runs on projections.
* **Query reports** are parameterised SQL over projections and ledgers, reviewed and versioned like code.
* **Script reports** and **server scripts** run as Tier 2 Wasm with budgets, or Tier 1 Java for trusted apps. This is Frappe's Server Script idea with a real sandbox instead of a restricted interpreter.
