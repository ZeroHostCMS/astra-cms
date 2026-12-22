# Continuous Change Without Breaking: The Compatibility Contract

> **Target design.** This page describes where Astra CMS is going. Code samples here may not compile yet. What runs today is listed in [What runs today](../what-runs-today.md); the other design pages are in the [blueprint index](../../README.md).

## 1. The SPI is the ABI

* Apps depend only on `astra-spi`. Extension points carry `alpha` / `beta` / `stable` maturity.
* **Deprecation policy:** a deprecated `stable` element keeps working at least **12 months or 3 minor releases**, with a structured warning naming the replacement.
* **Kernel N runs apps built for SPI N-1** through a compatibility shim.
* **Conformance suite:** golden apps from every supported SPI version, plus every registered tenant overlay, run in CI. A change that breaks one does not ship.

## 2. Versions coexist; tenants pin

* N app versions side by side; old versions stay until no tenant pins them and no call is in flight.
* Per-tenant pins for app versions and API versions. Upgrading one tenant does not touch another.
* Generated APIs are date-versioned and served side by side.

## 3. Data evolves without locks

| Data | Mechanism | DDL in production | Rollback |
| --- | --- | --- | --- |
| DocType fields, overlays | Zero-DDL JSONB; schema versions with upcasters on read, lazy rewrite on write; online projections | Never for fields | Instant |
| Ledgers | Expand / contract enforced by CI; append-only rows never rewritten | Additive, online | Previous version reads expanded schema |
| Data patches | Idempotent, versioned, run per tenant on rollout, resumable | n/a | Compensating patch |
| Events | `schemaVersion` on every event; consumers declare ranges; upcasters | n/a | Old consumers keep working |
| Cache | Keys include app and schema version; cluster-wide invalidation | n/a | No stale reads across versions |

## 4. Zero-downtime matrix

| Change | Mechanism | Downtime | Time to rollback |
| --- | --- | --- | --- |
| Tier 1 / Tier 2 app, overlay, server script | Hot-swap, canary, drain | 0 | Seconds, cluster-wide, automatic |
| Tier 0 app | New image, rolling update under PodDisruptionBudget, global transactions drained | 0 | Minutes |
| DocType field, form, permission, workflow | Metadata version, zero-DDL | 0 | Instant |
| Ledger schema | Expand / contract | 0 | Previous app still runs |
| Prompt, model, agent policy | Versioned artifacts on the same rollout path | 0 | Seconds |
| Kernel minor / major | Rolling with SPI N-1 shim / blue-green, tenants migrate by pin | 0 | Minutes / switch traffic back |
| PostgreSQL / Redis / Seata TC | Standard HA; kernel retries with idempotent TCC | 0 for reads, sub-second failover for writes | n/a |

## 5. Change is observable

Every rollout is an event correlated with metrics. **DORA metrics per app** (deployment frequency, lead time, change failure rate, time to restore) are built in.
