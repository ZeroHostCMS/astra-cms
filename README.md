<div align="center">

<img src="docs/brand/astra-cms-banner.svg" width="820" alt="Astra CMS, the agent-native CMS: software that evolves through AI agents, continuous testing, and human-approved changes">

<p><b>English</b> · <a href="README.vi.md">Tiếng Việt</a></p>

[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)
[![Status](https://img.shields.io/badge/Status-Demo%20running%20%C2%B7%20pre--release-yellow.svg)](#project-status)
[![Java 25](https://img.shields.io/badge/Java-25-2c2f3a.svg)](https://openjdk.org/projects/jdk/25/)
[![Quarkus 3.39](https://img.shields.io/badge/Quarkus-3.39-4695EB.svg)](https://quarkus.io/)
[![MCP server](https://img.shields.io/badge/MCP-server%20built%20in-e09a1a.svg)](docs/tour.md#agents)
[![PRs welcome](https://img.shields.io/badge/PRs-welcome-brightgreen.svg)](CONTRIBUTING.md)

[Quick start](#quick-start) · [Demo video](#demo-video) · [Documentation](#documentation) · [Roadmap](#roadmap) · [Contributing](#contributing)

</div>

---

## What is Astra CMS?

Astra CMS is an open-source CMS built so that **AI agents can change it safely**. An agent reads the business through the Model Context Protocol (MCP) with the same permissions as the person it works for. It proposes a change as a small, testable unit: a content type in one YAML file, a business rule, or a WebAssembly plugin. Tests and a sandbox give it a pass or fail. A person approves the release. The new version reaches one pod first and rolls itself back if it misbehaves.

We call the goal **Software After Software**: shorten the journey from an idea to a production-ready capability from months to days, while people keep control of the decisions that matter.

```mermaid
flowchart LR
    A["Agent reads the business<br/>through MCP"] --> B["Agent proposes a change<br/>content type · rule · Wasm plugin"]
    B --> C["Tests and sandbox<br/>pass or fail"]
    C --> D{"A person<br/>approves"}
    D -- approved --> E["Canary on one pod"]
    D -- rejected --> B
    E -- healthy --> F["Live for the tenant"]
    E -- faulty --> G["Automatic rollback"]
```

Under the CMS is **Astra**, a metadata-driven, plugin-first platform on Java 25 and Quarkus, inspired by Frappe and written from scratch. The same platform runs the other apps in this repository (a courier back office, HR and payroll, vehicle dispatch).

## How a change ships

Each step of the loop maps to a part of the platform. The status column says how much of it runs in this repository today.

| Step | What makes it possible | Today |
| --- | --- | :---: |
| **Agents understand the business** | A built-in MCP server exposes documents and app tools with the caller's token, tenant and permissions. Fields marked `pii` are masked. | ● |
| **Agents create the capability** | A capability is metadata: a DocType is one YAML file, a rule is one hook class or a Drools rule set, a script is one Wasm function. Each task is narrow enough for an agent to finish. | ● |
| **Continuous testing** | Integration tests run against a real PostgreSQL. Agent-written code runs in the Tier 2 WebAssembly sandbox with a memory cap and a deadline. A plugin test kit with contract and budget assertions is on the roadmap. | ◐ |
| **A person approves** | Releases go through one path. The `release-bot` role, meant for agent tokens, can propose a release and cannot approve it. Only a tenant admin approves. | ● |
| **Ship without breaking** | Canary by pod with automatic rollback, per-tenant pins, and tenant overlays that survive upgrades. Signed artifacts and side-by-side app versions are on the roadmap. | ◐ |
| **Everything is accountable** | Submit, cancel and amend on documents, and an append-only ledger. A tamper-evident audit hash chain is on the roadmap. | ◐ |

<sub>● running in the demo &nbsp;·&nbsp; ◐ partly running &nbsp;·&nbsp; ○ roadmap &nbsp;·&nbsp; details in <a href="#project-status">Project Status</a></sub>

## Demo video

The whole platform in one video, on real screens and terminals from the running demo.

<a href="https://media.zerohostcms.com/astra-cms/astra-cms-tour-en.mp4" title="Watch: Astra CMS in one video">
  <img src="docs/tour-poster.jpg" width="820" alt="Watch: Astra CMS in one video">
</a>

Chapters, commands to run each part yourself, and the limits: **[docs/tour.md](docs/tour.md)**.

## Quick start

Requirements: JDK 25 and Docker. The local Kubernetes demo also needs `kubectl` and `k3d`. The Maven wrapper is included.

```bash
git clone https://github.com/ZeroHostCMS/astra-cms.git && cd astra-cms

# Run the tests (Dev Services start PostgreSQL, Redis and Seata in Docker)
./mvnw test

# Option A: local dev with live reload (PostgreSQL, Redis and Keycloak via Docker Compose)
make infra-up && make dev

# Option B: local Kubernetes (k3d: two kernel pods, PostgreSQL, Redis, Keycloak, Seata, Rust CDC worker)
make k3d-up          # API on http://localhost:8080/api
make demo-seed       # two tenants of demo data, through the REST API
open http://localhost:8080/desk/
```

Connect an agent:

```bash
scripts/mcp-claude.sh tuan saigon-express   # register Astra's MCP server with Claude Code
```

Every demo command and the list of mechanisms it exercises, with the code that implements each one: [docs/what-runs-today.md](docs/what-runs-today.md).

## Project Status

Astra CMS is **pre-release**. The first version, [v0.1.0](https://github.com/ZeroHostCMS/astra-cms/releases/tag/v0.1.0), is an early source release, and the public API may change.

**Runs today:** multi-tenancy with PostgreSQL row-level security (the kernel refuses to start as a superuser), a zero-DDL JSONB DocType store with a generated REST API and Desk UI, the submit/cancel/amend lifecycle, an append-only ledger, per-tenant overlays, a WebAssembly sandbox, an MCP server, isolated-JVM plugins with canary rollout and automatic rollback, price rules as data, a Rust CDC worker, Seata AT/TCC transactions, Keycloak sign-in with SAML SSO and SCIM, and a k3d deployment with two kernel pods.

**Not yet:** the content app itself is a thin slice (one `Article` DocType); most of the running demo is the platform and the courier app built on it. The pages under [docs/blueprint](docs/blueprint/README.md) describe the **target architecture and intended public API**, and their code samples may not compile yet. Performance figures there are design targets; what has been measured is in the [DocType JSONB benchmark](docs/benchmark-doctype-jsonb-the-right-way.md) and the [plugin tiers benchmark](docs/benchmark.md).

**Clean-room notice.** Astra is inspired by the architecture of Frappe Framework (MIT) and ERPNext (GPL-3.0). It shares **no code, schema, or assets** with either. Concepts such as "DocType" are used as common vocabulary; every implementation is original, in Java, under MIT.

## Architecture

<a href="docs/architecture/astra-architecture.en.html" title="Astra CMS architecture">
  <img src="docs/architecture/astra-architecture.en.png" width="820" alt="Astra CMS architecture: Desk, mobile and AI-agent clients call one Quarkus server (REST API, MCP server, identity and SCIM over a kernel, business apps, the DocType engine, a Wasm plugin host and Seata transactions), backed by PostgreSQL, a Rust CDC worker, Keycloak, Seata server and Redis">
</a>

The diagram shows what runs today. Three ideas carry the design:

- **The application is metadata.** A DocType declares fields, validation, permissions, form, API and workflow as data. The REST API, the Desk UI and the MCP tools are generated from it, so a person and an agent see the same system.
- **The less code is trusted, the tighter it is confined.** Plugins run in three tiers: compiled into the core, an isolated JVM class loader, or a WebAssembly sandbox. Agent-written code belongs in the sandbox.
- **One release path.** Rules, plugins and scripts all go through propose, approve, canary and rollback, so control does not depend on who or what wrote the change.

The target design, section by section: [docs/blueprint](docs/blueprint/README.md). The reasoning behind each choice: [docs/explain.en.md](docs/explain.en.md).

## Start here

| You are | What Astra CMS gives you | Start with |
| --- | --- | --- |
| **Building with AI agents** | Tasks small enough for an agent to finish, a pass/fail loop against a real database, and an MCP surface that carries the user's permissions. | [AGENTS.md](AGENTS.md) · [Agents in the tour](docs/tour.md#agents) · [Plugin tiers](docs/plugin-tiers.md) |
| **A developer looking for a CMS** | One YAML file gives you a REST API, form, list, permissions and indexes. No migration when you add a field. Hooks are plain Java classes. | [Quick start](#quick-start) · [DocTypes and hooks](docs/tour.md#build) |
| **A tech lead** | Multi-tenancy by row-level security, Keycloak with per-tenant roles, an append-only ledger, distributed transactions, Kubernetes. Each current limit is written down. | [What runs today](docs/what-runs-today.md) · [Tenants, identity and ledger](docs/tour.md#protect) |
| **A researcher** | Design choices you can check: zero-DDL JSONB storage with expression indexes, fail-closed RLS, read-after-write by LSN, time-bounded Wasm. | [Design reasoning](docs/explain.en.md) · [Design references](docs/vision.md#design-references) · [Benchmark](docs/benchmark-doctype-jsonb-the-right-way.md) |

## Documentation

| | |
| --- | --- |
| [Documentation index](docs/README.md) | Everything in `docs/`, grouped by purpose |
| [Vision](docs/vision.md) | Software After Software, why Astra exists, design references |
| [What runs today](docs/what-runs-today.md) | Commands, mechanisms and where each one lives in the code |
| [Tour](docs/tour.md) | The one demo video, with commands and limits for each chapter |
| [Point of sale](docs/pos.md) | For a shop owner: set up a café, sell, close a shift, and the limits |
| [Plugin tiers guide](docs/plugin-tiers.md) | Where to start on the plugin tiers, the release path and price rules |
| [Languages, time zones and currencies](docs/internationalisation.md) | Per-tenant language, business dates, currencies and the two-currency ledger |
| [Blueprint](docs/blueprint/README.md) | Target design: DocType engine, plugins, compatibility, tenancy, compliance, AI |
| [Roadmap](docs/roadmap.md) | Phases and what comes next |
| [Documentation site](https://docfolk.sagozen.digital/astra-cms/en/overview) | The same material as a browsable site |

## Roadmap

**Next:** a plugin test kit that agents iterate against, signed artifacts and SBOM for releases, row-level permission conditions, the audit hash chain, field encryption, streaming CDC, and agents that run inside the platform with budgets and approval gates. After that, the content, media and publishing apps that make up the full CMS, then the rest of Astra ERP on the same platform. Its first part runs today, a [point of sale for cafés and small food shops](docs/pos.md): a till that sells without a connection, recipes and a stock ledger, shifts posted to the general ledger, and electronic invoices that have only been tried against an imitation of the provider. Purchasing, invoices to business customers, payments to suppliers and period closing are not built.

The full phase list is in [docs/roadmap.md](docs/roadmap.md).

## Contributing

Contributions are welcome from people and from agents working for people. The most useful ones right now are real use cases that stress continuous change, challenges to the design, and fixes to the running code.

- Read [CONTRIBUTING.md](CONTRIBUTING.md) for setup, tests and pull request rules.
- Coding agents should start from [AGENTS.md](AGENTS.md).
- Do not copy code, schema, fixtures or UI assets from ERPNext or any GPL project.
- All participants follow the [Code of Conduct](CODE_OF_CONDUCT.md).

## Security

Do not report vulnerabilities in public issues. Follow [SECURITY.md](SECURITY.md).

## License

Released under the [MIT License](LICENSE).

## Acknowledgements

Astra CMS builds on ideas from [Frappe Framework](https://frappeframework.com/) and many other projects listed in [Design references](docs/vision.md#design-references), and on [Quarkus](https://quarkus.io/), [PostgreSQL](https://www.postgresql.org/), [Chicory](https://github.com/dylibso/chicory), [Apache Seata](https://seata.apache.org/), [Keycloak](https://www.keycloak.org/) and the [Model Context Protocol](https://modelcontextprotocol.io/).
