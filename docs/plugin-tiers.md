# Plugin tiers: the core, for contributors

This is the developer entry point to the part of Astra that lets behaviour change while the system runs: the three
plugin tiers, the release and rollout control plane, price rules as data, and the layered pricing that uses all of
them. It describes what runs in this repository today. Measured numbers are in [benchmark.md](benchmark.md); the long
narrative with the design reasoning is in the plan's [guide](../plans/261029-0017-plugin-tiers-flagship-video/guide.md)
(Vietnamese); the rule language is in [pricing-rules.md](pricing-rules.md) and the Wasm ABIs are in
[overlay-wasm.md](overlay-wasm.md#4-abi-của-các-slot-wasm-đọc-trước-khi-viết-một-module).

## 1. The idea in one table

The less a piece of code is trusted, the more freely it may change, and the tighter it is confined. Every runtime
change goes through one release path: save a draft, an admin approves it, it runs on one pod as a canary, it is promoted
to every pod or rolled back by itself.

| Tier | Who writes it | Where it runs | What it may do | How it ships |
| --- | --- | --- | --- | --- |
| **0, compiled in** | core developers | the kernel JVM | everything, and it is the only tier that writes the general and stock ledgers | new image, rolling update |
| **0, rules as data** | business analysts on the Desk | Drools inside the kernel, behind an allowlist | add price lines, nothing else | release: save, approve, canary by pod |
| **1, isolated JVM** | trusted integration developers | a class loader per plugin version | its SPI interface and the network origins its manifest grants | release: hot swap, canary by pod, auto rollback |
| **2, Wasm** | anyone, including an AI agent | the Chicory sandbox: no host functions, memory and time limits | pure computation on the input it is given | release: hot reload, canary by pod |

Three properties hold for every dynamic tier:

1. **Proposing is not approving.** Anyone with `create` on `AppRelease` (the `release-bot` role an AI token gets
   included) can save a draft. Only `admin` can submit it. A Tier 1 jar is not even loaded before approval: saving
   reads its manifest only.
2. **A failure never blocks business.** A plugin that fails, times out or answers nonsense is skipped and the previous
   layer stands: the standard tariff, the rule price, the waybill left Pending for the next tick.
3. **Every result says where it came from.** Each price line names its rule or plugin, each waybill records
   `fastship@1.1.0 on <pod>`, each response carries `X-Astra-Pod`, each release records its SHA-256, its `generator`
   (`human` or `claude-code`) and who approved it.

## 2. Code map

| Concern | Where | Read first |
| --- | --- | --- |
| Contracts every tier and app sees | `astra-spi` → `io.astra.spi.app`, `.release`, `.integration`, `.pricing`, `.script` | `SlotContract`, `Releases`, `AstraPlugin`, `PluginContext`, `PartnerHttp` |
| Tier 1 host | `astra-plugin-host` → `io.astra.pluginhost.jvm` | `IsolatedJvmHost` (load, unload, leak check), `PluginClassLoader` (SPI + JDK only), `LoadedPlugin` (bulkhead, breaker, deadline), `GrantedPartnerHttp`, `PluginManifest` |
| Tier 2 sandbox | `astra-plugin-host` → `WasmSandbox` | `callLong` (numbers in, number out), `callBytes` (bytes in, bytes out, `alloc` ABI) |
| Release and rollout | `astra-plugin-host` → `io.astra.pluginhost.rollout` | `AppReleaseHook` (vet on save, start rollout on approve), `RolloutController` (which release serves a call), `RolloutJob` (health, promote, rollback), `ReleaseStore` (SQL) |
| Release documents | `astra-plugin-host/src/main/resources/META-INF/astra/doctypes/` | `app-release.doctype.yaml`, `app-pin.doctype.yaml` |
| Rules as data | `astra-kernel` → `io.astra.kernel.rules` | `RuleValidator` (the safety boundary), `RuleEngine` (compile per SHA-256, deadline, fired-rule cap) |
| Pod identity | `astra-kernel` → `io.astra.kernel.cluster.PodIdentity` | `POD_NAME` from the downward API, the `X-Astra-Pod` header |
| The slots of the demo app | `astra-apps/express` | `IntegrationSlots` (`carrier.booking`, `einvoice.issue`), `PricingSlots` (`pricing.base`, `pricing.customer`), `AnomalyDetector.Slot` (`ops.anomaly`) |
| The slot of the point of sale | `astra-apps/pos` | `RetailInvoiceSlot` (`einvoice.retail`, with a trial before approval), `RetailInvoiceJob` |
| Callers of the slots | `astra-apps/express` | `LayeredPricing`, `CarrierBookingJob`, `EInvoiceJob`, `AnomalyDetector` |
| Sample Tier 1 plugins | `astra-apps/express-integrations/` (built with everything else as plain jars; the server does not contain them, and `scripts/build-plugins.sh` collects them for upload) | `fastship-1.0.0`, `fastship-1.1.0`, `fastship-1.2.0-bad`, `einvoice-vn`, `einvoice-kh`, `retail-einvoice-sepay` |
| Sample Wasm modules | `astra-apps/express/wasm/` (Rust) | `astra-pricing-pdk`, `khaigia-shopabc`, `anomaly-ops`, `tet-promo`, `runaway` |

Business apps reach the platform through `astra-spi` only. A plugin jar sees `io.astra.spi.*` and the JDK, nothing
else: not the kernel, not Quarkus, not Jackson, not another plugin.

## 3. Life of a release

```mermaid
sequenceDiagram
    actor Dev as Author (human or AI token)
    actor Admin
    participant API as REST /api/doc/AppRelease
    participant Hook as AppReleaseHook
    participant DB as PostgreSQL (astra_doc, RLS)
    participant Job as RolloutJob (every pod, every 2 s)
    participant Ctl as RolloutController (every pod)

    Dev->>API: POST draft (slot, tier, artifact base64)
    API->>Hook: beforeSave
    Hook->>Hook: SHA-256, size; Tier 1: read manifest only; Wasm/rules: self-test in sandbox
    Hook->>DB: stage Draft, generator human|claude-code
    Admin->>API: POST /submit (approval)
    API->>Hook: onSubmit
    Hook->>Hook: Tier 1: the slot may try the jar on samples (SlotContract.trial) and refuse it
    Hook->>DB: Live if nothing serves the slot yet, else Canary on this pod; supersede older canaries
    loop every 2 s
        Job->>DB: heartbeat, add this pod's calls/errors/p99
        Ctl->>DB: re-read serving releases and pins of known tenants
        Job->>DB: promoter (advisory lock): extend canary to next pod, go Live and retire the old release, or roll back
    end
    Ctl-->>Ctl: call routed: customer pin, tenant pin, canary on this pod, else Live
```

Details that matter when you change this code:

- **Routing order** (`RolloutController.resolve`): a pin for the customer, then a pin for the tenant, then the slot's
  canary if this pod is one of its canary pods, then the slot's live release. A pin that names a version that no longer
  serves (missing or rolled back) falls through to the next rule, so a slot never goes dark for a customer. Releases
  scoped to a customer serve only that customer.
- **No message bus.** Pods converge by re-reading PostgreSQL every two seconds (and on first use after boot). One pod
  at a time is the promoter, chosen by `pg_try_advisory_xact_lock`.
- **Every stage change is guarded.** The promoter only patches a release that is still `Canary` (`ReleaseStore.patchIf`),
  so an admin's cancel between read and write is never overwritten, and the old live release is retired only if the
  new one really went Live.
- **Health** is counted per tenant and release on each pod (`Health`), flushed to the release every tick. A window that
  cannot be written is kept for the next tick, so a canary's errors are never lost.
- **Promotion**: `promote_after` healthy calls per canary pod adds the next pod; a canary on every pod becomes Live.
  **Rollback**: more than `error_budget` of at least five calls failing rolls the canary back on every pod at once.
- **Unload**: a version nothing references any more is drained (two seconds), stopped, and its class loader is watched
  through a `WeakReference`. A loader still reachable after a few GC nudges is logged once as a leak.

## 4. Isolation and failure behaviour

| Fault | What stops it | What the business sees |
| --- | --- | --- |
| Tier 1 plugin slow or hung | deadline from the manifest (`runtime.timeout`), interrupt | `PluginException("timeout")`; booking stays Pending, retried next tick |
| Tier 1 plugin overloaded | bulkhead of `max-concurrency` permits **per tenant and release**, rejects at once | `PluginException("rejected")`; other tenants unaffected |
| Tier 1 plugin keeps failing | circuit breaker **per tenant and release** (`failure-rate` over `window`) | calls fail fast with `open` for one window |
| Tier 1 plugin calls an ungranted host | `GrantedPartnerHttp` origin check | `CapabilityDeniedException`; warned once per origin, then debug |
| Tier 1 partner answers gigabytes | 4 MB body cap in `GrantedPartnerHttp` | the call fails, the plugin handles it |
| Tier 1 jar is a zip bomb | inflate counted while reading, 64 MB and 10,000 entries cap | draft refused on save |
| Wasm module loops or traps | Chicory deadline and memory pages (`astra.scripts.*`) | that layer skipped, previous price kept |
| Customer plugin answers a bad operation | `CustomerPricingPlugin.apply` guardrails (locked lines, factors 0–2, no overflow, floor) | whole answer dropped, rule price kept |
| Rule set unsafe | `RuleValidator` allowlist: no single quotes, backslashes, text blocks, loops, `new`, reflection, imports beyond two | draft refused on save |
| Rule set slow at run time | 200 ms deadline (`astra.rules.deadline-ms`), 500 fired rules | standard tariff for that order, failure counted on the release |
| Bad build approved | canary on one pod, error budget | rolled back by itself, other pods never served it |

## 5. Extending the core

### Add a slot

A slot is a place where your app calls a release. Declare it with a CDI bean implementing `SlotContract`:

```java
@ApplicationScoped
static class Carrier implements SlotContract {
    @Override public String slot() { return "carrier.booking"; }
    @Override public String tier() { return "isolated-jvm"; }          // or "wasm", "rules"
    @Override public Class<?> spi() { return CarrierAdapter.class; }    // Tier 1 only: the interface the jar implements
    // trial(copies) tries a Tier 1 jar while an admin approves it; without it a jar is first called after approval
    // selfTest(byte[]) runs Wasm modules and rule sets once on sample input at save; throw DocValidationException to refuse
}
```

Then call it through `Releases`:

```java
// Tier 1: a proxy that runs in the plugin's bulkhead and counts towards the release's health
releases.plugin("carrier.booking", customer, CarrierAdapter.class)
        .ifPresent(bound -> record(bound.target().book(shipment), bound.label()));

// Tier 2 or rules: run the artifact yourself, then report the outcome for the canary decision
releases.artifact("pricing.customer", customer).ifPresent(a -> {
    long t = System.nanoTime();
    try { /* scripts.callBytes(a.bytes(), ...) */ releases.record(a, true, System.nanoTime() - t); }
    catch (RuntimeException e) { releases.record(a, false, System.nanoTime() - t); /* fall back */ }
});
```

Rules for a caller: never let a plugin failure fail the user's request (fall back and record why), call Tier 1
plugins that reach the network from a background job rather than inside a user's transaction (see
`CarrierBookingJob`, `EInvoiceJob`), pass a business key (order, waybill) so a retry is idempotent at the partner,
and run a job's items a few at a time with `JobBatches.forEach` (shuffled, bounded): serially, one network call after
another, a job tops out near ten items a second.
New SPI interfaces go in `astra-spi`, use only JDK types and `record`s, and must not expose kernel types.

### Write a Tier 1 plugin

A plugin is a plain jar that depends on `astra-spi` (scope `provided`) and nothing else at run time. Its entrypoint has
a public no-argument constructor and implements `AstraPlugin` plus the slot's SPI. Copy
`astra-apps/express-integrations/fastship-1.1.0` as a starting point. The manifest `META-INF/astra-app.yaml`:

| Field | Required | Default | Meaning |
| --- | --- | --- | --- |
| `id`, `version` | yes | | identity, shown as `id@version` in logs and documents |
| `tier` | yes | | must be `isolated-jvm` |
| `entrypoint` | yes | | fully qualified class name |
| `spi` | yes | | the `io.astra.spi` interface; must match the slot's `spi()` |
| `capabilities.network` | no | none | origins (`scheme://host[:port]`) `PartnerHttp` may reach |
| `runtime.timeout` | no | `300ms` | deadline per call (`ms` or `s`) |
| `runtime.http-timeout` | no | `runtime.timeout` | limit for each `PartnerHttp` request, its body included. When it is shorter than the call, a request that the call has no time left for is not started and fails with a `RetryLaterException`, so the plugin still knows whether anything was sent |
| `runtime.max-concurrency` | no | `32` | bulkhead permits per tenant |
| `runtime.circuit-breaker.failure-rate`, `.window` | no | `0.5`, `30s` | breaker opens at this failure share (after 10 calls) for one window |
| `config` | no | none | string settings, the same for every tenant, read with `PluginContext.config()`; never a secret, because the jar is in the database |
| `provenance` | no | | informational; the release records the real `generator` |

What differs by tenant, such as credentials at a partner, comes from `PluginContext.settings()`. The operator enters each
value as a file `<tenant>.<plugin id>.<name>` in `astra.partners.directory`, on Kubernetes through the Secret
`astra-partners` ([example](retail-invoices.md#enter-the-credentials-of-a-shop)). A plugin gets its own values for the
tenant that was bound when the platform made the call, and nothing outside a call. The host blanks the values out in
exceptions and in `PluginContext.log()`, except those that `config` has a default for and those shorter than six
characters. It also finds them escaped in JSON or in a URL, and in Base64 as in a `Basic` header, but no other
transformation. It does not look into what a plugin returns, so return none. Whoever approves a jar trusts its `id`: a jar
that claims the ID of another plugin would be given the values of that one. A hostile jar needs no such trick: it runs in
the server process and can read the files of every tenant itself, so the approval is the only guard.

`PartnerHttp` sends headers only to granted origins. It never follows a redirect; the plugin gets the 3xx answer.

Keep no per-tenant state in fields: one instance serves every tenant that runs the same jar. Release it with
`POST /api/doc/AppRelease` (`slot`, `tier: isolated-jvm`, `artifact` as base64), then an admin submits it.
`scripts/demo-tiers.sh` scene T1a shows the whole flow against the k3d cluster.

### Write a Wasm plugin or a rule set

- Wasm: the ABI of each slot and a Rust example are in [overlay-wasm.md](overlay-wasm.md); the Rust PDK for
  `pricing.customer` is `astra-apps/express/wasm/astra-pricing-pdk`. Build with `scripts/build-wasm.sh`.
- Rules: the allowed language and the publish flow are in [pricing-rules.md](pricing-rules.md). A rule set is saved as
  a `PricingRuleset`, whose submit creates the `AppRelease` an admin approves.

## 6. Testing

| What | Command | Notes |
| --- | --- | --- |
| Everything in the reactor | `./mvnw test` | PostgreSQL, Redis and Seata through Dev Services; 180 tests |
| Tier 1 host only (fast, no Docker) | `./mvnw -pl astra-plugin-host -am test` | `PartnerSettingsTest`: whose settings a plugin gets, and where they never appear. `IsolatedJvmHostTest`: isolation, hot swap under load, leak, bulkhead and breaker per tenant, zip bomb |
| Release and rollout end to end | `./mvnw -pl astra-server -am test -Dtest=ReleaseRolloutTest` | canary by pod, promote, rollback, pins, approval rules, no code before approval |
| Rules | `./mvnw -pl astra-kernel test` and `-Dtest=StandardTariffRulesTest` in `astra-server` | validator attacks; the rule set reproduces the old tariff on 864 cases |
| Sample plugins | `./mvnw -pl astra-apps/express-integrations -am -amd test` | no Docker and nothing to install first |
| Benchmarks | `scripts/bench/plugin-tiers/run-jvm.sh`, `run-cluster.sh` | see [benchmark.md](benchmark.md) |

`TestPlugins` (in `astra-plugin-host` test sources) compiles a plugin jar from a Java snippet in memory, with
deterministic bytes, so a test can build exactly the misbehaving plugin it needs. Write the test that proves your change
first: every fix in this area so far came with one.

### Threads and class loading

Request handlers run on virtual threads. Code that loads or initialises many classes lazily must not do it there for
the first time under load: class initialisation pins a virtual thread to its carrier, and when every carrier is pinned
behind a class-loading lock held by an unmounted virtual thread the JVM stops making progress (this hung a pod in the
benchmark, see [benchmark.md](benchmark.md#4-lỗi-benchmark-tìm-ra-và-đã-sửa)). The core therefore:

- runs Drools quotes and compiles on a platform thread pool (`RuleEngine.threads`), one compile per SHA-256 at a time;
- warms Drools, the Wasm sandbox and Seata's undo-log parsers in `StartupEvent` observers, before readiness.

Follow the same pattern when you add an engine (a template engine, a scripting runtime, a serializer).

## 7. Operating it

| Setting | Default | Effect |
| --- | --- | --- |
| `POD_NAME` (env, downward API) | host name | canary targets pods by this name; returned as `X-Astra-Pod` |
| `astra.partners.directory` (`ASTRA_PARTNERS_DIRECTORY`) | `/etc/astra/partners` | what plugins are given for each tenant; read again by every call |
| `astra.rollout.every` | `2s` | rollout tick: heartbeat, health flush, re-read, promote (off in tests) |
| `astra.scripts.max-memory-pages` | `16` (1 MB) | Wasm memory ceiling |
| `astra.scripts.max-timeout-ms` | `200` | ceiling on any Wasm deadline a caller asks for |
| `astra.rules.deadline-ms` | `200` | wall-clock budget of one rule quote; past it the order uses the fallback tariff |

Watch the kernel log for `rollout <tenant>: …` (stage changes on every pod), `rolled back`, `PartnerHttp denied`,
`class loaders still reachable after unload` and `rule set failed … standard tariff used`. The live state of every
release (stage, pods, calls, errors, p99) is on the `AppRelease` list in the Desk and through MCP `release_status`.

## 8. Known limits

Say these out loud when you evaluate or extend the core:

- **Tier 1 is for trusted code.** Java 25 has no `SecurityManager`; the class loader hides the kernel and the network is
  granted per origin, but a plugin could still burn CPU, allocate memory or start threads. Code you do not trust
  belongs in Tier 2. Saving a jar never runs it; approving it does.
- **Rules run in the kernel JVM.** The allowlist validator is the safety boundary (reviewed, with the attacks as
  regression tests). Deadlines are interrupt-based, so CPU-bound code is stopped only because the language admits no
  loops; process-level CPU limits are the long-term answer.
- **Deadlines are wall-clock.** On a saturated CPU a rule set or module can miss its deadline and the order falls back
  to the previous layer. [benchmark.md](benchmark.md) measures how often; size pods so this stays rare.
- **Idempotency depends on the partner.** The platform retries with the same business key; a provider plugin for a
  service that is not idempotent must look the order up before issuing again. Only `einvoice.retail` checks this
  before approval, with trial receipts and two separately loaded copies of the plugin; the check runs inside the
  approving request and calls the plugin's service.
- **Canary is by pod, not by percentage of requests**, and releases are pinned by SHA-256 only: no signatures, SBOM or
  OCI registry yet.
- **One customer's orders serialise on its credit row.** Submitting an order reserves credit through a Seata AT branch
  on one BMS row per customer; the global lock makes that row a queue. Measured ceiling: about 60 orders a second for a
  single customer on the benchmark cluster, while 40 customers sustained 160 a second. A busy customer past that needs
  a different credit model (reserved blocks, TCC), see [benchmark.md](benchmark.md).
- `CustomerProfileJob` profiles the first 500 customers of a tenant, once per five minutes on one pod.
