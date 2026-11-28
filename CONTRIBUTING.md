# Contributing to Astra

Thank you for your interest in Astra. The project is early: the most useful contributions are design challenges and real use cases, as described in the [README](README.md#contributing), as well as fixes to the running thin slice.

## Clean-room rule

Astra is inspired by Frappe Framework and ERPNext but shares no code with them. **Do not copy code, schema, fixtures or UI assets from ERPNext (GPL-3.0) or any other GPL project.** Frappe concepts may be referenced; implementations must be original.

## Development setup

Requirements: JDK 25, Docker, and for the Kubernetes demo `kubectl` and `k3d`. The Maven wrapper is included. For the
benchmarks and demo scripts: Bash 5, `jq` and `k6`.

```bash
./mvnw test                          # every module (PostgreSQL, Redis and Seata via Dev Services)
make infra-up && make dev            # local dev with live reload
make k3d-up && make demo-seed        # the two-pod cluster the demos and the cluster benchmark run on
```

See [Run the thin slice today](README.md#run-the-thin-slice-today) for the full demo stack.

## Where things are

| Module | What it owns |
| --- | --- |
| `astra-spi` | The only API business apps and plugins may use: documents, hooks, tenancy, ledger, releases, plugin and pricing contracts |
| `astra-kernel` | Tenancy, security, pod identity, jobs, price rules as data (`rules`) |
| `astra-doctype` | DocType registry, JSONB store, generated REST, lifecycle, ledger |
| `astra-plugin-host` | Tier 1 host (`jvm`), Tier 2 sandbox (`WasmSandbox`), release and rollout control plane (`rollout`) |
| `astra-ai`, `astra-iam`, `astra-tx-seata` | MCP server, identity and SCIM, distributed transactions |
| `astra-apps/*` | Business apps on `astra-spi` only; `express` is the reference app for the plugin tiers |
| `astra-apps/express-integrations` | Sample Tier 1 plugin jars (separate Maven build, not in the reactor) |
| `astra-server` | The Quarkus application that assembles everything; integration tests live here |

Working on the plugin tiers, the release path or price rules: read [docs/plugin-tiers.md](docs/plugin-tiers.md) first.
It has the code map, the life of a release, how to add a slot or write a plugin, and the known limits.

## Tests

| Change touches | Run |
| --- | --- |
| Anything | `./mvnw test` before you open the pull request |
| Tier 1 host | `./mvnw -pl astra-plugin-host -am test` (no Docker needed) |
| Release, rollout, pins | `./mvnw -pl astra-server -am test -Dtest=ReleaseRolloutTest` |
| Price rules | `./mvnw -pl astra-kernel test` and `-Dtest=StandardTariffRulesTest` in `astra-server` |
| Sample plugins or `astra-spi` | `./mvnw -pl astra-spi install -DskipTests && ./mvnw -f astra-apps/express-integrations/pom.xml test` |
| Performance of the core | `scripts/bench/plugin-tiers/run-jvm.sh`, and on k3d `run-cluster.sh`; compare with [docs/benchmark.md](docs/benchmark.md) |

## Review checklist for core changes

For a pull request that touches `astra-plugin-host`, `astra-kernel/rules`, `astra-spi` or a slot caller:

- A failing plugin, rule set or partner never fails the user's request: the caller falls back and records why.
- No plugin code runs before an admin approves its release; saving only vets.
- Per-tenant state stays per tenant (bulkhead, breaker, health, caches keyed by tenant or by content hash).
- Stage changes of a release are conditional on the stage the code read (`ReleaseStore.patchIf`).
- Anything that widens what a rule set may contain gets a hostile case in `RuleValidatorTest`.
- New SPI types use JDK types and records only, and stay backward compatible for existing plugin jars.
- A behaviour change comes with a test that fails without it; a performance claim comes with a benchmark run.

## Pull requests

1. Open an issue first for anything larger than a small fix, so the design can be discussed.
2. Keep each pull request focused on one change, and add or update tests for the behaviour you touch.
3. Make sure `./mvnw test` passes (and the sample plugin build, if you changed `astra-spi`).
4. Write commit messages in the [Conventional Commits](https://www.conventionalcommits.org/) format, for example `fix(doctype): reject Links across tenants`.
5. Business apps talk to the platform only through `astra-spi`; do not depend on kernel internals from `astra-apps/*`.

By contributing you agree that your work is released under the [MIT License](LICENSE).

## Security

Do not report vulnerabilities in public issues. See [SECURITY.md](SECURITY.md).

## Code of conduct

This project follows the [Code of Conduct](CODE_OF_CONDUCT.md).
