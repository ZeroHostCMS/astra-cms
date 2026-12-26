# Contributing to Astra CMS

Thank you for your interest in Astra CMS. The project is pre-release, so the most useful contributions are real use cases that stress continuous change, challenges to the design, and fixes to the code that runs today.

Astra CMS is built for a loop of agent-proposed, tested, human-approved change, and this repository works the same way. Contributions written with AI agents are welcome. A person is responsible for every pull request.

## Ways to contribute

- **Report a bug** in the running code with the [bug report form](https://github.com/ZeroHostCMS/astra-cms/issues/new?template=bug_report.yml).
- **Propose a feature or a use case** with the [feature request form](https://github.com/ZeroHostCMS/astra-cms/issues/new?template=feature_request.yml). Real content, back-office and ERP scenarios are especially useful.
- **Challenge the design.** The [blueprint](docs/blueprint/README.md) is a target, not a decision already made. Open an issue that names the page and the claim you disagree with. Prior art and benchmarks on Seata with Quarkus, Chicory sandboxing, JSONB projections at scale, ledger partitioning and MCP server patterns are welcome.
- **Improve the documentation.** English and Vietnamese pages are kept in step; see [Documentation](#documentation).

## Clean-room rule

Astra is inspired by Frappe Framework and ERPNext but shares no code with them. **Do not copy code, schema, fixtures or UI assets from ERPNext (GPL-3.0) or any other GPL project.** Frappe concepts may be referenced; implementations must be original. This applies equally to code an AI model produces for you: if you cannot say where it came from, do not submit it.

## Development setup

Requirements: JDK 25 and Docker. The Kubernetes demo also needs `kubectl` and `k3d`. The benchmarks and demo scripts need Bash 5, `jq` and `k6`. The Maven wrapper is included.

```bash
./mvnw test                          # every module (PostgreSQL, Redis and Seata via Dev Services)
make infra-up && make dev            # local dev with live reload
make k3d-up && make demo-seed        # the two-pod cluster the demos and the cluster benchmark run on
```

Every demo command is listed in [docs/what-runs-today.md](docs/what-runs-today.md). The rules every change must keep are in [AGENTS.md](AGENTS.md), which is written for coding agents and is just as useful for people.

## Where things are

| Module | What it owns |
| --- | --- |
| `astra-spi` | The only API business apps and plugins may use: documents, hooks, tenancy, ledger, releases, plugin and pricing contracts |
| `astra-kernel` | Tenancy, security, pod identity, jobs, price rules as data (`rules`) |
| `astra-doctype` | DocType registry, JSONB store, generated REST, lifecycle, ledger |
| `astra-plugin-host` | Tier 1 host (`jvm`), Tier 2 sandbox (`WasmSandbox`), release and rollout control plane (`rollout`) |
| `astra-ai`, `astra-iam`, `astra-tx-seata` | MCP server, identity and SCIM, distributed transactions |
| `astra-apps/*` | Business apps on `astra-spi` only; `express` is the reference app for the plugin tiers; `erp-core`, `erp-stock` and `pos` make up the point of sale, whose till is plain JavaScript in `pos` |
| `astra-apps/express-integrations` | Sample Tier 1 plugins and the invoice plugin of the point of sale, built with everything else as plain jars. The server does not contain them: `scripts/build-plugins.sh` collects the jars that the demo uploads |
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
| The POS till (`astra-apps/pos/src/main/resources/META-INF/resources/pos`) | `make test-js` (Node 22.7 or newer, no Docker needed). A change to the POS price rules changes Java, JavaScript and the shared cases together, so also run `./mvnw -pl astra-apps/pos -am test` |
| The POS till with its screen, a real server and a real Keycloak | `scripts/till-browser-test.sh`. Needs Docker and `playwright-core`, which is no dependency of the build; the head of the script says how to get it. It uses containers and ports of its own |
| The screens of the POS till alone | `scripts/till-screen-test.sh`, or with a word to run only the flows that have it in their name. Needs `playwright-core` like the script above, but no Docker and no server. Run it for every change to a screen: `make test-js` never opens a page |
| Sample plugins or `astra-spi` | `./mvnw -pl astra-apps/express-integrations -am -amd test` (no Docker needed); for one plugin `./mvnw -pl astra-apps/express-integrations/fastship-1.1.0 -am test` |
| Scripts that change a k3d cluster (`k3d-up.sh`, `demo-reset.sh`, `keycloak-sync-realm.sh` and others that use `scripts/lib/k3d-context.sh`) | `scripts/k3d-context-test.sh`. A few seconds, with stand-ins for `k3d`, `kubectl` and Docker: no cluster is touched. It checks that a second stack and the usual one are never mistaken for each other |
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
3. Make sure `./mvnw test` passes (and the sample plugin build, if you changed `astra-spi`). Do not weaken or skip a test to make it pass.
4. Write commit messages in the [Conventional Commits](https://www.conventionalcommits.org/) format, for example `fix(doctype): reject Links across tenants`.
5. Business apps talk to the platform only through `astra-spi`; do not depend on kernel internals from `astra-apps/*`.
6. A message that a caller can see is a code with a sentence in both `messages.properties` and `messages_vi.properties` of its module, never a sentence in Java. `MessageCatalogCompletenessTest` checks it; [docs/internationalisation.md](docs/internationalisation.md) explains it.
7. Describe status honestly. If a document says something runs, it must run from this repository; target design belongs under `docs/blueprint`.

By contributing you agree that your work is released under the [MIT License](LICENSE).

## AI-assisted contributions

- You may use any coding agent. Point it at [AGENTS.md](AGENTS.md) first.
- Read and understand the change before you open the pull request. You answer review comments, not the agent.
- Say in the pull request description which parts an agent wrote, so reviewers know where to look harder.
- Run the tests yourself. A change that an agent reports as passing still has to pass on your machine.
- Never paste secrets, tokens or customer data into a prompt or a pull request.

## Documentation

- The root [README](README.md) stays short. Long-form material lives in [`docs/`](docs/README.md).
- A page that exists in both languages uses `name.md` for English and `name.vi.md` for Vietnamese. Change both in the same pull request, or say in the description which one still needs translating.
- Follow the [brand guide](docs/brand.md) for names and descriptions.

## Security

Do not report vulnerabilities in public issues. See [SECURITY.md](SECURITY.md).

## Code of conduct

This project follows the [Contributor Covenant](CODE_OF_CONDUCT.md).
