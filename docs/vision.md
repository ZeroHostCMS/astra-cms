# Vision: Software After Software

> **Shorten the journey from an idea to a production-ready capability from months to days, or even hours, while keeping humans in control of critical decisions.**

**How the architecture serves the vision.** Each step of the loop from need to capability maps to a concrete part of the platform:

| Step | What makes it possible in Astra |
| --- | --- |
| **Understand the need** | Every DocType, event and job is an MCP tool, scoped by role and tenant, so an agent reads the same business data a user sees and nothing more. |
| **Create the capability** | A capability is metadata: a new DocType is one YAML file, a business rule is one hook class, a script is one Wasm function. Each task is narrow enough for an agent to finish. |
| **Test the change** | `astra-plugin-testkit` contract, capability and budget assertions give a pass/fail loop. AI-generated code defaults to the Tier 2 Wasm sandbox and records its `provenance.generator`. |
| **Ship without breaking** | Zero-DDL schema changes, side-by-side app versions, per-tenant pinning, canary rollout and automatic rollback. Tenant customisations live in overlays that survive upgrades. |
| **Keep humans in control** | Workflow approvals, Submit/Cancel/Amend on documents, an append-only ledger, full audit, and environment policy that decides which tier agent-written code may run in. |

**Astra CMS is building toward Software After Software.** The parts that run today are listed in [Project Status](../README.md#project-status); the agent-driven loop end to end is on the [Roadmap](roadmap.md).

---

## Why Astra Exists

ERPNext proved something the enterprise software industry had mostly given up on: one open platform can run a company's content, commerce, accounting, inventory, manufacturing, HR and projects, and small teams can customise it without forking it. The reason is Frappe's core idea, not any single module: **the application is metadata**. A DocType defines a document's fields, validation, permissions, form, list, API and workflow as data, and everything else (REST, UI, reports, print, notifications) is generated from it.

Astra takes that idea and rebuilds it for four constraints Frappe was never designed for:

1. **Throughput and latency at cluster scale.** Java 25 virtual threads, Generational ZGC, Quarkus build-time wiring, in-process plugin isolation. High tenant density per pod instead of per-site processes, a goal to be proven by benchmark rather than assumed.
2. **Change every day without breaking yesterday.** Zero-DDL DocTypes (customising a form never locks a table), side-by-side app versions, per-tenant pinning, canary rollout with auto-rollback, a versioned SPI with a written deprecation policy, and tenant customisations stored as overlays that survive every upgrade.
3. **Agents as authors and users.** Agents build apps against typed extension points with a sandbox and a test kit; agents use the platform through an MCP tool surface generated from the same DocTypes, under the same permissions and audit.
4. **Compliance as a property of the metadata.** Every DocType field carries classification, retention, legal basis and residency. Records of processing, data-subject requests, retention schedules, audit trails and access reviews are generated from that metadata, so an operator can reach SOC 2 Type II, ISO 27001 and GDPR readiness without reworking the data model later.

An Astra application is a kernel plus a declared set of plugins ("apps") whose DocTypes compose into one system. `astra build` turns that declaration into an immutable image. Astra CMS is the first app. Astra ERP (accounts, stock, selling, buying, manufacturing, HR, projects, CRM) is the second, built on the same platform in the way ERPNext is built on Frappe, with no shared code between the two.

---

## Design References

| Platform | What they do | What Astra borrows |
| --- | --- | --- |
| **Frappe / ERPNext** | DocType metadata drives schema, form, API, permissions, workflow. Apps are installable units with hooks. Custom Fields and Property Setters let a site customise core DocTypes without forking, and survive upgrades. Submittable documents (draft → submitted → cancelled, amend creates a new revision) give accounting-grade immutability. Bench runs many sites. | The DocType model, the app-as-plugin model, customisation-as-overlay, the submittable lifecycle, and the "everything generated from metadata" discipline. Rebuilt in Java with zero-DDL storage, cluster rollout, and tiers of isolation Frappe does not have. |
| **Linux kernel** | Never break userspace. | `astra-spi` is the userspace ABI. |
| **Kubernetes** | Alpha → beta → GA APIs; deprecated GA APIs keep working 12 months or 3 releases; rolling updates under PodDisruptionBudgets. | SPI maturity levels, the same deprecation window, kernel rolling upgrades that drain global transactions. |
| **Stripe** | Dated API versions pinned per account. | App versions and public API versions pinned per tenant. |
| **Erlang / OTP** | Old and new code coexist; running calls finish on old code. | Side-by-side plugin versions, drain before release. |
| **Shopify Functions** | Merchant logic as Wasm with deterministic, per-run instruction limits. | Tier 2 Wasm sandbox with budgets and per-invocation metrics. |
| **Cloudflare Workers** | In-process isolates instead of containers. | In-process plugin isolation instead of a microservice per customisation. |
| **Envoy / Proxy-Wasm** | Control plane distributes Wasm filters to every proxy. | Plugin control plane delivering the same version to every pod, including late joiners. |
| **VS Code** | Extensions in a separate host against a stable typed API. | Typed extension points + isolation = a large but not fragile ecosystem. |
| **Google SRE / Netflix** | Canary, error budgets, automated rollback. | Health-gated rollout steps, auto-rollback, DORA metrics per plugin. |
| **Alibaba → Apache Seata** | Distributed transaction coordination (AT and TCC modes). | AT on PostgreSQL, TCC on Redis Cluster, smart bypass when not transactional. |
| **Model Context Protocol (Linux Foundation / AAIF)** | Open standard for exposing tools to AI agents. | DocTypes and extension points projected as MCP tools under the same permissions. |
