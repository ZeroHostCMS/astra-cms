# The Plugin System ("Apps")

> **Target design.** This page describes where Astra CMS is going. Code samples here may not compile yet. What runs today is listed in [What runs today](../what-runs-today.md); the other design pages are in the [blueprint index](../../README.md).

An **app** is a plugin that ships DocTypes, lifecycle hooks, extension-point implementations, fixtures, patches, and Desk assets. Astra CMS and Astra ERP modules are apps; so is a tenant's custom module.

> **What runs today** is the thin slice of this section: the three tiers, five slots in the Express app
> (`carrier.booking`, `einvoice.issue`, `pricing.base`, `pricing.customer`, `ops.anomaly`), the `AppRelease` /
> `AppPin` release path with canary by pod and automatic rollback, and the manifest fields listed in
> [docs/plugin-tiers.md](../plugin-tiers.md#write-a-tier-1-plugin). That guide is where to start as a contributor:
> code map, life of a release, how to add a slot or write a plugin, tests, and known limits. Measured costs are in
> [docs/benchmark.md](../benchmark.md). The rest of this page is the target design.

## 1. Typed extension points

Typed Java interfaces in `astra-spi` with JSON Schema projections, validated at load, dispatched without reflection.

| Extension point | What an app contributes | Tier | MCP tool |
| --- | --- | --- | --- |
| `DocTypeContributor` | DocType definitions, fixtures, patches | 0, 1 | n/a |
| `DocLifecycleHook` | `validate`, `before_save`, `after_insert`, `on_update`, `on_submit`, `on_cancel`, `on_trash`, enrichers | 0, 1, 2 | No |
| `WorkflowContributor` | State machines with roles and transitions | 0, 1 | No |
| `ReportContributor` / `PrintFormatContributor` | Reports, print templates | 0, 1, 2 (script reports) | Optional |
| `DeskContributor` | Workspaces, dashboards, form/list customisations, client scripts | 0, 1 | No |
| `RouteContributor` / `GraphQlContributor` | Custom endpoints (`/api/method/<app>.<fn>`), schema stitching | 0, 1, 2 | Optional |
| `EventConsumer` / `JobContributor` | Event handlers, scheduled and queued jobs with leader election | 0, 1, 2 / 0, 1 | Yes (trigger) |
| `TccParticipant` / `@AstraTccAction` | Try-Confirm-Cancel branches in a Seata global transaction | 0, 1 | No |
| `LedgerContributor` + migrations | Append-only ledger tables with expand/contract migrations | 0 | No |
| `DocTypeAdapter` | Virtual DocTypes over external systems | 0, 1 | No |
| `AuthProvider` / `PolicyContributor` | Identity providers, RBAC and attribute-based policies | 0, 1 | No |
| `StorageAdapter` / `SearchAdapter` | Object storage, search and vector backends | 0, 1 | No |
| `ToolContributor` / `AgentContributor` | Capability-scoped tools and budgeted agents | 0, 1, 2 / 0, 1 | **Yes** |
| `ModelProvider` / `PromptContributor` | LLM providers behind the gateway; versioned prompts and evals | 0, 1 | No |
| `AuditSink` / `KeyProvider` / `ResidencyPolicy` | SIEM exporters, KMS/HSM key providers (BYOK), region and sovereignty rules | 0, 1 | No |
| `ConsentProvider` / `DsarHandler` / `RetentionPolicy` | Consent sources, data-subject request fulfilment for app-specific data, retention overrides | 0, 1 | No |
| `CliCommand` | `astra <app> <command>` | 0 | No |
| `ExtensionPointContributor` | New extension points, so apps are platforms for other apps | 0 | n/a |

## 2. Three isolation tiers

| | **Tier 0: Shared (build-time)** | **Tier 1: Isolated JVM (runtime)** | **Tier 2: Wasm sandbox (runtime)** |
| --- | --- | --- | --- |
| **Loading** | Compiled into the image by `astra build`; Quarkus `@BuildStep` + Jandex | Isolated `PluginClassLoader` per app version | Chicory module, pooled; Extism-compatible ABI |
| **Dispatch cost** | Direct call | `MethodHandle` bound at load, called on a virtual thread with a deadline | Chicory interpreter today (module parsed once per SHA-256, fresh instance per call); Wasm→bytecode compilation is the planned speed-up |
| **Change requires** | Image rebuild + rolling deploy | Hot-swap | Hot-swap |
| **Capabilities** | Everything, including ledgers and new extension points | DocTypes, hooks, workflows, reports, routes, events, jobs, TCC, tools, agents | Server scripts, script reports, enrichers, validators, tools, pure functions over granted host calls |
| **Failure blast radius** | Pod | Bulkhead: timeout, concurrency limit, circuit breaker | Hard sandbox: memory pages, deadline, interrupt, no ungranted host access |
| **Languages** | Java / Kotlin | Java / Kotlin | Rust, Go, C/C++, C#, Zig, AssemblyScript, JavaScript, Python (Extism PDKs) |
| **GraalVM native** | Yes | No | Yes, interpreted |
| **Default for** | Core apps (accounts, stock), anything on every request | Tenant modules, integrations | Tenant scripts, marketplace, **AI-generated code** |

## 3. The app manifest

```yaml
# astra-app.yaml
id: com.acme.vn-localisation
version: 2.3.1
spi: ">=1.2 <2"
tier: isolated-jvm
entrypoint: com.acme.vnloc.VnLocalisationApp
provenance: { author: team-finance, generator: claude-code, signed-by: acme-release-key }
depends: [ { id: io.astra.erp.accounts, version: ">=1.0" } ]
doctypes: [ doctypes/*.doctype.yaml ]
overlays: [ overlays/*.overlay.yaml ]            # customisations of other apps' DocTypes
fixtures: [ fixtures/vn-chart-of-accounts.json ]
patches:  [ patches/v2_3_0_backfill_tax_codes ]   # data patches, idempotent, versioned
capabilities:
  network: [ "https://api.einvoice.gov.vn" ]
  secrets: [ "acme/einvoice-cert" ]
  doctypes: [ Sales Invoice, Purchase Invoice, Company ]
  ledgers: [ GL Entry ]                           # read only unless tier 0
  llm: { provider: gateway, monthly-budget-usd: 100 }
tenancy: { scope: per-tenant, config-schema: config.schema.json }
runtime: { timeout: 50ms, max-concurrency: 256, circuit-breaker: { failure-rate: 0.5, window: 30s } }
compat: { keep-previous: 2, schema-upcasters: [ "v1->v2: com.acme.vnloc.upcast.V1ToV2" ] }
rollout: { strategy: canary, steps: [ 10%, 50%, 100% ], health: { error-budget: 1%, p99-ms: 20 }, auto-rollback: true }
```

## 4. Cluster rollout

**Today:** an `AppRelease` document carries the artifact (base64, pinned by SHA-256); an admin's submit puts it on one pod as a canary; pods converge by re-reading PostgreSQL every two seconds; one pod, holding a PostgreSQL advisory lock, promotes pod by pod or rolls back on the error budget. See [docs/plugin-tiers.md](../plugin-tiers.md#3-life-of-a-release).

**Target:** publish (artifact + manifest + Sigstore signature + SBOM to S3/MinIO or OCI) → verify (signature, SPI range, provenance policy) → announce (Redis Pub/Sub) → canary by pod percentage with health gates → side-by-side load, warm-up, atomic dispatch re-point, drain, leak check → automatic cluster-wide rollback on health failure → late-joining HPA pods pull current state at boot.

## 5. Security

Capabilities over permissions (Wasm links only granted host functions; isolated JVM checked at the kernel boundary with plugin identity in `ScopedValue`). Signed artifacts, SBOM, publisher allow-lists, recorded `generator`. Apps never touch kernel tables; DocType access only when declared; ledgers writable only by the owning Tier 0 app; `tenant_id` plus PostgreSQL row-level security. Every load, swap, rollback, grant, tool call and agent action is audited.
