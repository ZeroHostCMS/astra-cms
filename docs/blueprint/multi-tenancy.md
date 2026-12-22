# Multi-Tenancy

> **Target design.** This page describes where Astra CMS is going. Code samples here may not compile yet. What runs today is listed in [What runs today](../what-runs-today.md); the other design pages are in the [blueprint index](../../README.md).

Multi-tenancy is a kernel property, not an app feature. Every kernel service applies the tenant boundary itself, so an app or agent cannot cross it.

## 1. Tenant model

`Tenant` is a `setup` DocType owned by the kernel, so onboarding, suspension and offboarding are ordinary, audited document lifecycles.

```yaml
# Tenant document (kernel DocType)
name: acme-vn
status: active                      # provisioning | active | suspended | offboarding | archived
organisation: acme-group            # optional parent for group-wide sharing and reporting
isolation: shared-rls               # shared-rls | database-per-tenant | cluster-per-tenant
region: vn                          # enforced by ResidencyPolicy on storage, cache, backup, search, LLM
identity:
  resolution: [ subdomain, oidc-claim ]     # acme-vn.astra.example | token claim "tid"
  providers: [ { type: oidc, issuer: "https://login.acme.vn" }, { type: saml, metadata: "..." } ]
  scim: enabled
keys: { provider: aws-kms, byok: true, rotation: 90d }
apps:                                # globally installed, enabled here with pins and config
  - { id: io.astra.erp.accounts, pin: "1.x" }
  - { id: com.acme.vn-localisation, pin: "2.3.1", config: config/vn-loc.yaml }
overlays: [ overlays/*.overlay.yaml ]
api-version: "2026-03-01"
plan: enterprise                     # feature flags and quotas come from the plan, overridable per tenant
quotas: { users: 500, storage-gb: 2000, agent-tokens-per-month: 50_000_000, requests-per-sec: 2000 }
features: { ai-agents: true, marketplace: false }
```

## 2. Tenant resolution and context

Requests resolve the tenant in this order: custom domain or subdomain, OIDC token claim, explicit header for service accounts, path prefix for the Desk. The result is bound once per request in a `ScopedValue` and inherited by every virtual thread, structured-concurrency subtask, hook, job and agent call. Kernel services read the tenant from that scope; **no API accepts a tenant as a caller-supplied parameter**.

A user can belong to several tenants. Switching tenant is a new session with a new scope; permissions are evaluated per tenant.

## 3. Isolation profiles

| Profile | Data | Keys | Compute | Use for |
| --- | --- | --- | --- | --- |
| `shared-rls` (default) | One PostgreSQL cluster; `tenant_id` column + row-level security on every table, including ledgers and audit; partitioning by tenant hash for large tables | Per-tenant data keys under the tenant's KMS | Shared pods, bulkheads per tenant and per app | Most tenants; thousands per pod |
| `database-per-tenant` | Own database (same or dedicated PostgreSQL cluster); same schema; RLS still on | BYOK | Shared pods | Regulated customers, strict data separation, large tenants |
| `cluster-per-tenant` | Dedicated PostgreSQL, Redis, storage; dedicated Astra pods | HYOK / HSM | Dedicated | Sovereign or air-gapped deployments |

Tenants move between profiles with `astra tenant migrate --to database-per-tenant`: snapshot, dual-write window, cutover, verify, with no downtime for reads and a sub-second write pause at cutover.

## 4. What is scoped per tenant

| Area | Per-tenant behaviour |
| --- | --- |
| DocType data and ledgers | `tenant_id` + RLS; partitioning for high-volume DocTypes |
| Metadata | Base DocTypes are global; overlays, pins and feature flags are tenant-scoped; the effective metadata is cached per `(tenant, metadata-version)` |
| Apps | Installed globally, enabled per tenant, pinned per tenant, configured per tenant with JSON-Schema validation |
| Cache | L1/L2 keys include tenant and metadata version; invalidation is tenant-aware |
| Events and jobs | Routed with tenant context; scheduled jobs run per tenant with fair scheduling and per-tenant concurrency caps |
| Transactions | Seata resource keys and Redis hash tags include the tenant |
| Search and vectors | Per-tenant indexes or tenant-filtered partitions |
| Object storage | Per-tenant prefix or bucket, per-tenant keys |
| Identity | Per-tenant identity providers, MFA policy, SCIM, session policy |
| AI | Per-tenant model provider, region pin, budgets, PII redaction policy, approval gates, opt-out |
| Compliance | Per-tenant RoPA, DSAR, retention schedules, residency, audit export |
| Observability | Every span, metric and log tagged with tenant; per-tenant dashboards and SLOs |

## 5. Organisations and sharing

An `Organisation` groups tenants (a holding company with subsidiaries, a franchise network, an agency and its clients). Within an organisation, DocTypes can be declared `shareable` with an explicit policy (read-only masters such as Item or Chart of Accounts templates, consolidated reporting across subsidiaries). Sharing is always opt-in, logged, and expressed as metadata; the default remains strict isolation. Multi-company ERP within one tenant is handled by the `Company` DocType and is unrelated to tenancy.

## 6. Fairness, quotas and metering

* **Bulkheads per tenant and per app**: virtual-thread concurrency limits, request rate limits, job concurrency, and agent token budgets. A noisy tenant degrades itself, not its neighbours.
* **Quotas** come from the plan and can be overridden per tenant; breaches produce events and, where configured, soft limits before hard limits. Quotas cover compute and storage **and metadata**: projections and indexes per DocType and per tenant, overlay count, app versions kept warm.
* **Metering** emits usage records (requests, storage, jobs, agent tokens, seats) as a `ledger` DocType for billing integrations. Astra does not do billing itself; it supplies the usage data a billing system needs.

## 7. Tenant lifecycle

| Step | Mechanism |
| --- | --- |
| Provision | `astra tenant create` or Admin API: creates the Tenant document, keys, region placement, enables apps, runs fixtures and patches, verifies with the conformance suite |
| Customise | Overlays, pins, configuration, identity providers; all versioned and audited |
| Suspend | Requests rejected with a tenant-specific status; jobs paused; data retained |
| Export | Full export (DocTypes, files, audit, metadata, overlays) in an open format for portability and DSAR-scale requests |
| Offboard | Retention schedule applied; cryptographic erasure by key destruction; ledgers retained under legal obligation with pseudonymised references; deletion evidence recorded |
| Migrate | Between isolation profiles or regions with the dual-write cutover described above |

## 8. Single-tenant mode

`tenancy.mode: single` keeps every mechanism but fixes one tenant, so a self-hosted deployment for one company pays no tenancy overhead and can later switch to `multi` without a data migration.
