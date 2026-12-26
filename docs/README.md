# Astra CMS documentation

<p><b>English</b> · <a href="README.vi.md">Tiếng Việt</a></p>

Start with the [project README](../README.md). This page lists everything in `docs/`, grouped by what you want to do. A browsable version is at [docfolk.sagozen.digital/astra-cms](https://docfolk.sagozen.digital/astra-cms/en/overview).

## Understand the project

| Page | What it covers |
| --- | --- |
| [Vision](vision.md) | Software After Software, why Astra exists, and the projects the design borrows from |
| [Design reasoning](explain.en.md) | The argument behind each architectural choice |
| [Roadmap](roadmap.md) | What is done, what is next, and the phase list |
| [Brand guide](brand.md) | Names, tagline, descriptions, logo and colours |

## Run it and see it

| Page | What it covers |
| --- | --- |
| [What runs today](what-runs-today.md) | Every demo command, and each mechanism with the code that implements it |
| [Tour](tour.md) | The whole platform in one video and one page, with commands and limits for each chapter |
| [Point of sale](pos.md) | For a shop owner and whoever installs it: from an empty shop to the first sale, a day at the till, the café demo, and the limits |
| [DocType JSONB benchmark](benchmark-doctype-jsonb-the-right-way.md) | Measured limits of the storage model (Vietnamese) |
| [Benchmark of the plugin tiers and the point of sale](benchmark.md) | Cost per tier, layered pricing, hot swap, rollout under traffic; sales per second into one warehouse, loading the price book, closing a shift (Vietnamese) |

## Build on it

| Page | What it covers |
| --- | --- |
| [AGENTS.md](../AGENTS.md) | Build, test and repository rules for coding agents |
| [CONTRIBUTING.md](../CONTRIBUTING.md) | Setup, tests and pull request rules |
| [Plugin tiers guide](plugin-tiers.md) | Code map, life of a release, how to add a slot or write a plugin, known limits |
| [Electronic invoices of receipts](retail-invoices.md) | Credentials of a shop, a trial against SePay's sandbox, receipts without an invoice, known gaps |
| [IAM and mobile integration](iam-mobile-integration.md) | Keycloak sign-in from a Flutter app |
| [Price rules as data](pricing-rules.md) | Drools rules that analysts edit, and the allowlist validator (Vietnamese) |
| [Build time and run time](build-time-run-time.md) | How the three plugin tiers span build time and run time (Vietnamese) |
| [Overlays and Wasm](overlay-wasm.md) | Per-tenant customisation without forking (Vietnamese) |
| [Languages, time zones and currencies](internationalisation.md) | Tenant settings, error codes, translations, business dates, exchange rates and the two-currency ledger |
| [Use case 01](use-case-01.md) | The courier company the demo is modelled on (Vietnamese) |

## Target design

The [blueprint](blueprint/README.md) describes where the platform is going: the DocType engine, the plugin system, the compatibility contract, multi-tenancy, compliance, performance targets and the AI surface. Code samples there may not compile yet.

## Policies

[Security policy](../SECURITY.md) · [Code of Conduct](../CODE_OF_CONDUCT.md) · [License (MIT)](../LICENSE)
