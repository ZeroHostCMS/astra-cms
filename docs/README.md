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
| [Demo videos](demo-videos.md) | The full video series, recorded from the running demo |
| [Deep-dive articles](articles/README.md) | One article per video, with code, a real-world example and diagrams |
| [Video scripts](demo-video-series.en.md) | Scene-by-scene scripts for the series |
| [DocType JSONB benchmark](benchmark-doctype-jsonb-the-right-way.md) | Measured limits of the storage model (Vietnamese) |
| [Plugin tiers benchmark](benchmark.md) | Cost per tier, layered pricing, hot swap, rollout under traffic (Vietnamese) |

## Build on it

| Page | What it covers |
| --- | --- |
| [AGENTS.md](../AGENTS.md) | Build, test and repository rules for coding agents |
| [CONTRIBUTING.md](../CONTRIBUTING.md) | Setup, tests and pull request rules |
| [Plugin tiers guide](plugin-tiers.md) | Code map, life of a release, how to add a slot or write a plugin, known limits |
| [IAM and mobile integration](iam-mobile-integration.md) | Keycloak sign-in from a Flutter app |
| [Price rules as data](pricing-rules.md) | Drools rules that analysts edit, and the allowlist validator (Vietnamese) |
| [Build time and run time](build-time-run-time.md) | How the three plugin tiers span build time and run time (Vietnamese) |
| [Overlays and Wasm](overlay-wasm.md) | Per-tenant customisation without forking (Vietnamese) |
| [Code snippets](demo-code-snippets.md) | The code shown in the videos (Vietnamese) |
| [Use case 01](use-case-01.md) | The courier company the demo is modelled on (Vietnamese) |

## Target design

The [blueprint](blueprint/README.md) describes where the platform is going: the DocType engine, the plugin system, the compatibility contract, multi-tenancy, compliance, performance targets and the AI surface. Code samples there may not compile yet.

## Policies

[Security policy](../SECURITY.md) · [Code of Conduct](../CODE_OF_CONDUCT.md) · [License (MIT)](../LICENSE)
