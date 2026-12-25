# Astra CMS in one video

One video and one page for the whole platform. Watch the video first; each section below says what a chapter shows, how to run it yourself, and where it stops.

<a href="https://media.zerohostcms.com/astra-cms/astra-cms-tour-en.mp4" title="Watch: Astra CMS in one video">
  <img src="tour-poster.jpg" width="820" alt="Watch: Astra CMS in one video, 6:33, English">
</a>

Length: 6:33, in English, with subtitles in the picture (also as a [text file](tour.en.srt)). The screens are real: most were captured on 23 December 2026 from the demo in this repository, and the agent, approval and rollback scenes are recordings of 11 November 2026 on two pods. Demo data is partly in Vietnamese. The narration is a synthetic voice.

| Chapter | Starts at | In one line |
| --- | --- | --- |
| [Build](#build) | 0:20 | One YAML file becomes a form, an API and a document with a life |
| [Protect](#protect) | 1:41 | Companies are separated by the database, people by their role |
| [Agents](#agents) | 2:32 | An agent has its user's rights, and can propose but not approve |
| [Release](#release) | 3:15 | A person approves; a bad version rolls itself back |
| [Adapt](#adapt) | 4:14 | Fields, language, time and money belong to each company |
| [Apps](#apps) | 4:53 | Payroll and vehicle dispatch on the same platform |
| [Run](#run) | 5:27 | Transactions, replicas, Kubernetes, load and tests |

## Try it yourself

You need JDK 25, Docker with about 8 GB, `kubectl`, `k3d`, `jq` and Bash 5.

```bash
make k3d-up                             # the whole platform on local Kubernetes
make demo-seed                          # demo companies and data, through the REST API
open http://localhost:8080/desk/        # sign in as mai / Astra@123 (administrator)
```

The other demo users are `tuan` (sales), `quang` (operations), `ha` (customer care), `khoa` and `thu` (accountants), `hanh` (HR), `linh` (dispatcher), `yen` (cashier) and `phuc` (store manager), all with the same password. The commands in the sections below run scenes in the terminal; add `PAUSE=0` to run them without stopping. The code behind each mechanism is listed in [What runs today](what-runs-today.md).

## Build

A **DocType** is one YAML file: fields, numbering, permissions and whether the document has a lifecycle. Astra generates the form, the list, the REST API, the validation and the indexes from it. Documents live in one JSONB table, so a new field needs no `ALTER TABLE`.

**Hooks** are plain Java classes that run inside the write transaction. The wrong phone number and weight come back together in one HTTP 422, and nothing is written. The Desk, the REST API and the MCP server all pass through the same hooks.

A submittable document moves from **draft** to **submitted** to **cancelled**. Submitting an order creates the waybill and the ledger entry in the same transaction. Cancelling posts a reversal; amending creates a new draft linked to the old one. Waybill scans and support tickets are hooks too: a step cannot be skipped, and a complaint that mentions damage is raised to high priority with a 24-hour deadline.

```bash
make demo-express SCENES="2 3 4 5 6"
```

Read next: [customer-order.doctype.yaml](../astra-apps/express/src/main/resources/META-INF/astra/doctypes/customer-order.doctype.yaml), [ShippingFeeHook](../astra-apps/express/src/main/java/io/astra/apps/express/ShippingFeeHook.java), [storage benchmark](benchmark-doctype-jsonb-the-right-way.md).

**Limits.** Removing a field makes older documents that still hold it impossible to edit. Ticket triage is a keyword rule, not AI.

## Protect

**Tenants.** The company comes from the request header or subdomain, is checked against the user's membership, and travels to PostgreSQL inside the transaction. Row-level security does the rest: with no company set, the application role sees zero rows. If Astra is started with a superuser or a `BYPASSRLS` role, it refuses to run.

**Identity.** People sign in through Keycloak, or with a company account over SAML 2.0; SCIM 2.0 creates and deactivates users. Roles are Keycloak groups per company, and each DocType says what a role may do. The person who prepares a payment cannot approve it.

**Ledger.** Entries are double entry and append-only. A database trigger refuses `UPDATE` and `DELETE`, so a correction is always a new entry.

```bash
make demo-express SCENES="7 8 9 10"
make demo-sso
```

Read next: [security policy](../SECURITY.md), [mobile sign-in](iam-mobile-integration.md).

**Limits.** There are no row-level permission conditions yet. The table owner could still change the row-level security settings on purpose, and the superuser check runs only at startup. The demo identity provider is a second Keycloak realm, not Okta or Entra; sign-in starts from Astra only, without single logout. Tokens already issued stay valid until they expire. The ledger has no tamper-evident hash chain.

## Agents

The built-in **MCP server** takes the token of a real user. The agent gets that user's company, data and permissions. Fields marked `pii` are masked before they reach the model. A customer-care user cannot create orders, so neither can their agent.

In the video, Claude Code reads a price contract, writes a WebAssembly plugin of 7,947 bytes, replays 1,410 past orders against it, and proposes a release. Its role, `release-bot`, has no right to approve: the attempt returns HTTP 403, and the MCP server has no approve tool.

```bash
make demo-express SCENES="13"
scripts/mcp-claude.sh ha saigon-express   # connect your own Claude Code as customer care
```

At the point of sale, an agent can backtest a promotion on past receipts and propose it as a draft, and explain a shift. Managers and accountants who connect with their own account can also ask what lies behind a gap in the stock; an agent's account cannot, because that needs recipes and stock documents.

A person who approves a proposal can run `pos_promotion_backtest` on the draft with their own account to see the margins, and so whether the offer sells below cost.

**Register an agent with an account of its own that has the role `release-bot` and no other**, not with the owner's token. The server cannot tell an agent with the owner's token from the owner: the MCP server has no approve tool, but the same token can approve a promotion over the REST API, and a draft it creates with `create_document` does not carry the mark of an agent. The account in the demo is `aibot`:

```bash
scripts/mcp-claude.sh aibot saigon-express
```

For the point of sale, `release-bot` reads items and their groups, price books, promotions, shifts and their reviews. It cannot open a sale, because a sale can tell who bought; the tools calculate with sales and name them. It learns revenue and by how much an offer would change the margin, but no margin and no cost. It does not read recipes, stock documents, costs, accounts, registers, stores, warehouses or the stock balances. The only documents of the point of sale it can create are drafts of promotions, and it can change, submit or cancel none.

Read next: [AGENTS.md](../AGENTS.md), [plugin tiers guide](plugin-tiers.md).

**Limits.** MCP clients use a bearer token that lasts one hour; OAuth discovery is on the roadmap. Masking applies to MCP, not to the Desk. Agents do not run inside the platform yet.

## Release

Rules, plugins and scripts share one path: draft, approval by an administrator, canary on one pod, then live or rolled back. In the video, a deliberately faulty version tries to remove a locked price line. One call in six fails, the limit is 5%, and the release rolls back without a failed order.

Where code runs depends on how much it is trusted:

| Tier | For | Runs in | Cost of one call |
| --- | --- | --- | --- |
| 0 | The core, and price rules that analysts edit as data | The platform itself | 0.04 µs |
| 1 | Integrations: carriers, tax invoices | Its own class loader, with granted network addresses only | 5.3 µs |
| 2 | Customer and AI code | WebAssembly sandbox: no files, no network, 1 MB, a deadline | 10.7 µs |

```bash
make demo-tiers
```

Read next: [plugin tiers guide](plugin-tiers.md), [price rules](pricing-rules.md), [benchmark](benchmark.md).

**Limits.** Tier 1 isolates trusted code; it is not a sandbox. Releases are not signed yet. The first release of a slot goes live without a canary, because there is no earlier version to compare it with.

## Adapt

A **tenant overlay** adds or adjusts fields for one company, without a fork or a restart. In the demo, Hanoi asks for VAT invoice details on the same form where Saigon does not.

Each company also has its own **language, time zone and currency**. Errors carry one stable code and a sentence in the reader's language. Two orders created at the same moment are booked on the 23rd in Ho Chi Minh City and on the 22nd in Los Angeles. A dollar amount stays in dollars on the ledger line, next to its value in the company's own currency and the rate used.

```bash
make demo-express SCENES="11"
```

Read next: [overlays and Wasm](overlay-wasm.md), [languages, time zones and currencies](internationalisation.md).

**Limits.** Overlays cannot remove fields, or add hooks or permissions. Other pods see an overlay change within two seconds. The Desk's own screens are not fully translated.

## Apps

**HRM.** Attendance sets the payment days, a payroll entry calculates the salary slips in parallel, and one submit saves the slips and the accrual entry together. The courier bonus is a WebAssembly formula that belongs to the company.

**STMS.** Timefold plans vehicle routes with capacity and time windows as hard limits. When a van breaks down, its ten stops move to another vehicle, and the plan is solved again in 1.2 seconds.

```bash
make demo-hrm
make demo-stms
```

**Limits.** Payroll has no income tax, employer contributions or bank payment. Attendance has no shifts, holiday calendar or leave balances. The dispatch chat uses a scripted stand-in for a language model, which the screen says; the solver and the tools are real. Distances are straight lines, with no road map or live traffic. Each vehicle has one combined capacity total, and delivered stops are not locked when the plan is solved again.

## Run

**One transaction across systems.** Submitting an order touches the credit limit, a pickup slot in Redis and the documents, in one Apache Seata transaction. If one part refuses, all of them stay unchanged.

**Read replicas.** A Rust worker reads PostgreSQL's change log into replica tables. A reader who needs a newer version than the replica has gets HTTP 202 instead of old data.

**Under load.** At 20 orders a second on two pods, we made four releases, one of them faulty, and restarted both pods. All 1,690 orders went through.

**Tests.** Version 0.1.0 has 180 tests, many of them against real services. All passed on 23 December 2026. The video says 246, because it was recorded with the language, time zone and currency work, which is not in this version.

```bash
make demo-express SCENES="14 15"
./mvnw test
```

Read next: [benchmark](benchmark.md), [What runs today](what-runs-today.md).

**Limits.** A rolling restart has no drain time, so a request that reaches a stopping pod can fail. PostgreSQL in the demo is a single pod. The change worker polls instead of streaming.

## Not finished yet

Astra CMS is pre-release, and the public API may change. The content app has one Article type so far. The [roadmap](roadmap.md) says what comes next.

## Credits

Music: "Corporate Tower" by Mare Production ([freesound.org/s/612264](https://freesound.org/people/mareproduction/sounds/612264/)), [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/), looped excerpt, edited. Fonts: Be Vietnam Pro and JetBrains Mono, SIL Open Font License 1.1.
