# Blueprint: the target design

<p><b>English</b> · <a href="README.vi.md">Tiếng Việt</a></p>

> **Target design.** These pages describe where Astra CMS is going and the public API it intends to offer. Code samples may not compile yet, and performance figures are design targets. What runs today is listed in [What runs today](../what-runs-today.md) and in the README's [Project Status](../../README.md#project-status).

| Page | What it covers |
| --- | --- |
| [Architecture](architecture.md) | The target system in one diagram: kernel pods, plugin host, control plane, transactions, storage |
| [The DocType engine](doctype-engine.md) | What a DocType declares, zero-DDL storage, the document lifecycle, overlays, generated APIs |
| [The plugin system](plugin-system.md) | Typed extension points, three isolation tiers, the app manifest, rollout, security |
| [The compatibility contract](compatibility-contract.md) | How the platform changes every day without breaking yesterday |
| [Multi-tenancy](multi-tenancy.md) | Tenant model, isolation profiles, quotas, lifecycle |
| [Compliance](compliance.md) | Compliance metadata on DocTypes, kernel controls, evidence automation |
| [Toward an ERP](erp.md) | Astra ERP as the second product on the platform |
| [Performance](performance.md) | Principles and design targets |
| [AI-native](ai-native.md) | The machinery for agents that build apps and agents that use them |
| [Developer experience](developer-experience.md) | The target API in five examples, the planned module structure, the target workflow |

Related: [Vision](../vision.md) · [Design reasoning](../explain.en.md) · [Roadmap](../roadmap.md)
