# Astra CMS brand guide

How to name and describe the project, so the README, the docs, the videos and anything written about Astra CMS say the same thing.

## Positioning

**Astra CMS is the agent-native CMS: software that evolves through AI agents, continuous testing, and human-approved changes.**

The one idea to keep in focus is the loop. An agent reads the business, proposes a change, tests prove it, a person approves it, and the platform ships it without breaking what already runs. Every other feature (DocTypes, plugin tiers, multi-tenancy, the ledger) is there to make that loop safe.

The ambition is to be the first CMS where agents take a change all the way to production under test and human approval. State it as an ambition ("built to be", "aims to be"). Do not write "the first CMS with AI" or "the only": other CMSs expose MCP servers and AI features, and a claim a reader can disprove in one search costs more trust than it earns.

## Names

| Name | Use it for | Notes |
| --- | --- | --- |
| **Astra CMS** | The product and this repository | Two words, both capitalised. Not "AstraCMS", "Astra Cms" or "astra cms" in prose. |
| **Astra** | The platform underneath: kernel, DocType engine, plugin host | Fine as a short form after "Astra CMS" has appeared once on the page. |
| `astra-cms` | The repository, URLs, package and image names | Code formatting, lower case. |
| **Software After Software** | The vision | Capitalised, no quotation marks after first use. |
| **Astra Express**, **Astra ERP** | Other apps on the platform | Astra Express is the courier demo. Astra ERP is on the roadmap. |
| **ZeroHostCMS** | The GitHub organisation and copyright holder | Not a product name. Do not use it in place of Astra CMS. |

Technical vocabulary keeps its spelling everywhere: DocType, Desk, Tier 0 / Tier 1 / Tier 2, overlay, MCP, Wasm.

## Descriptions

Use these as written. They are sized for the places that ask for them.

**Tagline (8 words)**

> The agent-native CMS. Software that evolves with its users.

**One line (GitHub description, about 150 characters)**

> Agent-native CMS for Software After Software: software that evolves through AI agents, continuous testing, and human-approved changes.

**Short (about 50 words)**

> Astra CMS is an open-source CMS built so that AI agents can change it safely. Agents read the business through MCP with the user's permissions, propose changes as small testable units, and cannot approve their own work. A person approves; the platform ships by canary and rolls back on failure.

**Medium (about 100 words, for application forms and directory listings)**

> Astra CMS is an open-source, agent-native CMS on a metadata-driven platform written in Java 25 and Quarkus. Content types, rules and plugins are small, testable units, so an AI agent can finish one. A built-in MCP server gives agents the same data and permissions as the person they work for, with personal data masked. Agent-written code runs in a WebAssembly sandbox. Every change goes through one release path: anyone may propose, only an admin approves, the new version reaches one pod first and rolls itself back when it fails. The goal is software that keeps evolving with its users while people stay in control.

**What to say about status**

> Pre-release. A working demo runs from the repository; there is no versioned release yet.

## Voice

- **Show what runs.** Prefer a command, a video or a file path over an adjective. Mark anything that does not run yet as roadmap or target design.
- **Plain words.** Say "rolls back on its own", not "self-healing". Avoid "revolutionary", "seamless", "next-generation", "AI-powered".
- **Agents and people, in that order of trust.** Agents propose; people approve. Never describe the system as autonomous or as replacing developers.
- **Name the limits.** Each video ends with what is not built yet. Keep doing that in writing.
- **Two languages.** English and Vietnamese pages are kept in step. Technical terms stay in English in Vietnamese text.

## Logo and colours

| Asset | File |
| --- | --- |
| Mark (star in a dashed orbit) | [`brand/astra-mark.svg`](brand/astra-mark.svg) |
| README banner | [`brand/astra-cms-banner.svg`](brand/astra-cms-banner.svg) |

<img src="brand/astra-mark.svg" width="72" alt="Astra mark">

| Colour | Hex | Use |
| --- | --- | --- |
| Ink | `#2c2f3a` | The mark, headings, text on paper |
| Amber | `#e09a1a` | The inner star, one accent per view |
| Paper | `#f6f1e8` | Background behind the mark |
| Slate | `#5b6072` | Secondary text |

Keep the mark on the paper colour or on white. On a dark background, place it on a paper-coloured tile; do not recolour it. Leave clear space around the mark equal to a quarter of its width, and do not stretch, rotate or add effects to it.

## GitHub repository settings

These are set in the repository settings, not in a file. Keep them in line with this guide.

- **Description:** the one-line description above.
- **Website:** the documentation site.
- **Topics:** `cms`, `headless-cms`, `ai-agents`, `mcp`, `mcp-server`, `agent-native`, `java`, `quarkus`, `postgresql`, `webassembly`, `multi-tenancy`, `plugin-architecture`, `low-code`.
- **Social preview:** a 1280×640 export of the README banner.
