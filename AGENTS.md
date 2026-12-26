# AGENTS.md

Instructions for coding agents working in this repository. People should read [CONTRIBUTING.md](CONTRIBUTING.md) as well.

## What this repository is

Astra CMS: an agent-native CMS on **Astra**, a metadata-driven, plugin-first platform on Java 25 and Quarkus. It is pre-release. [docs/what-runs-today.md](docs/what-runs-today.md) lists what runs; anything under [docs/blueprint](docs/blueprint/README.md) is target design whose code samples may not compile.

## Build and test

Requirements: JDK 25 and Docker (the tests start PostgreSQL in a container). Use the Maven wrapper.

```bash
./mvnw test                           # every module; run this before you finish
./mvnw -pl astra-server -am test      # the integration suite only
./mvnw -q -DskipTests package         # compile and package everything (make build)
make infra-up && make dev             # Quarkus dev mode with live reload
make k3d-up && make demo-seed         # full demo stack on local Kubernetes
```

The scripts under `scripts/` need Bash 5, and the benchmarks also need `jq` and `k6`. Narrower test commands per area are in [CONTRIBUTING.md](CONTRIBUTING.md#tests); for the plugin tiers, the release path or price rules, read [docs/plugin-tiers.md](docs/plugin-tiers.md) first. Most tests live in `astra-server/src/test`; they are integration tests against a real PostgreSQL, so a passing run is meaningful and a failing one is not flaky by default. Read the failure before you retry.

## Repository map

| Path | What it holds |
| --- | --- |
| `astra-spi/` | The public contract: extension points, the DocType model, `TenantContext`. Apps depend on this and nothing else. |
| `astra-kernel/` | Tenant resolution, registry, price rules (`io.astra.kernel.rules`) |
| `astra-doctype/` | DocType engine: metadata registry, JSONB document store, lifecycle, permissions, overlays, row-level security guard |
| `astra-plugin-host/` | Tier 1 isolated-JVM host (`jvm`), Tier 2 WebAssembly host, release rollout (`rollout`) |
| `astra-ai/` | MCP server and the `McpTool` SPI implementation |
| `astra-iam/` | Keycloak integration, tenant roles, SCIM |
| `astra-tx-seata/` | Seata AT and TCC integration |
| `astra-cdc-rust/` | Rust worker that decodes the PostgreSQL WAL into replica tables |
| `astra-apps/` | First-party apps on the SPI: `cms`, `erp-core` (shared master data), `erp-stock` (recipes and stock documents), `express` (courier demo), `express-integrations` (Tier 1 plugins: carriers, and electronic invoices, also for the point of sale), `hrm`, `pos` (shifts, sales, promotions and invoices of a shop, and the browser till at `/pos/`), `stms` |
| `astra-server/` | The Quarkus server packaging, the Desk UI, and the test suite |
| `deploy/`, `scripts/` | Docker Compose, k3d, Keycloak realm, demo and seed scripts |
| `tenants/` | Per-tenant overlays |
| `docs/` | Documentation; see [docs/README.md](docs/README.md) |

Java packages are under `io.astra.*`. DocTypes are YAML files at `src/main/resources/META-INF/astra/doctypes/<name>.doctype.yaml` inside the app that owns them.

## Rules

1. **Apps use the SPI only.** Code in `astra-apps/*` must not import kernel, DocType engine or plugin host internals. If the SPI lacks something, change `astra-spi` deliberately and say so.
2. **Tenant isolation is not negotiable.** The tenant comes from `TenantContext` (a `ScopedValue`), never from a method parameter or a request field you read yourself. Do not bypass row-level security, and do not connect as a superuser or a `BYPASSRLS` role, in code or in tests.
3. **Untrusted code goes in Tier 2.** Code that a tenant or an AI writes at run time belongs in the WebAssembly sandbox. Tier 1 is isolation for trusted code, not a sandbox. See [SECURITY.md](SECURITY.md).
4. **Agents propose; people approve.** The `release-bot` role can propose a release and cannot approve one, and the MCP server has no approve tool. Do not add a path around that.
5. **Clean room.** Never copy code, schema, fixtures or UI assets from ERPNext or any GPL project, and do not reproduce them from memory.
6. **Do not weaken tests.** Fix the code, or explain why the test is wrong. Do not delete, skip or loosen an assertion to get a green run.
7. **Be honest about status.** A document may say something runs only if it runs from this repository. Target design goes under `docs/blueprint`.
8. **Never commit secrets**, `.env` files, keys or personal data.

## Conventions

- Commits follow [Conventional Commits](https://www.conventionalcommits.org/), for example `fix(doctype): reject Links across tenants`. One focused change per pull request, with tests.
- Explain behaviour and invariants in comments. Do not put plan, phase or ticket identifiers in code, test names or commit messages.
- A message that a caller can see has a code and a sentence in both `messages.properties` and `messages_vi.properties` of its module; never a sentence in Java. See [docs/internationalisation.md](docs/internationalisation.md).
- Documentation that exists in both languages uses `name.md` (English) and `name.vi.md` (Vietnamese); update both. Names and descriptions follow [docs/brand.md](docs/brand.md).

## Using a running Astra as an agent

`scripts/mcp-claude.sh <user> <tenant>` registers the MCP server of a running demo with Claude Code. Tools run with that user's token, tenant and permissions, and `pii` fields come back masked. See [docs/tour.md](docs/tour.md#agents).
