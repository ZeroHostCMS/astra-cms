# Demo videos

Recorded from the running demo: real Desk screens and terminal output. Videos 8 to 17 and 19 to 21 each end with a "To be accurate" note on what is not built yet. Script: [docs/demo-video-series.en.md](demo-video-series.en.md). Each video has a deep-dive article for developers and technical leaders, with code, a real-world example and diagrams: [all articles](articles/README.md).

<table>
<tr><th colspan="2" align="left">Teaser: One platform, every business process <sub>(1:30)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-0-teaser-en.mp4"><img src="video-thumbs/video-00-en.jpg" width="320" alt="Watch the teaser: One platform, every business process"></a></td>
<td>Cut from real scenes of the demo: a DocType becomes the Desk, Submit creates a waybill and a journal entry, per-tenant overlays, the Wasm sandbox, MCP masking PII, Rust CDC and a Seata rollback.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-0-teaser-en.mp4">▶ Watch</a></td>
</tr>
</table>

<details>
<summary><b>20 more videos</b>: the platform mechanisms, then the HRM, STMS and SSO apps</summary>

<table>
<tr><th colspan="2" align="left">Video 1 · What is Astra &amp; running it locally <sub>(2:32)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-1-quickstart-en.mp4"><img src="video-thumbs/video-01-en.jpg" width="320" alt="Watch video 1 · What is Astra &amp; running it locally"></a></td>
<td>Kernel + DocType engine + plugin host, then the whole k3d cluster with <code>make k3d-up</code>, data seeded through the REST API, and a Desk login.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-1-quickstart-en.mp4">▶ Watch</a> · <a href="articles/01-quickstart.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 2 · DocType: from one YAML file to API, UI and indexes <sub>(2:38)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-2-doctype-en.mp4"><img src="video-thumbs/video-02-en.jpg" width="320" alt="Watch video 2 · DocType: from one YAML file to API, UI and indexes"></a></td>
<td>One YAML file generates the form, REST API, validation and an online expression index; every DocType shares one JSONB table, no ALTER TABLE.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-2-doctype-en.mp4">▶ Watch</a> · <a href="articles/02-doctype.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 3 · Business rules: hooks &amp; validation <sub>(2:53)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-3-hooks-en.mp4"><img src="video-thumbs/video-03-en.jpg" width="320" alt="Watch video 3 · Business rules: hooks &amp; validation"></a></td>
<td>A 73,000 ₫ shipping fee computed by a hook, all validation errors returned at once, Links checked inside the tenant; the Desk and the API hit the same rules.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-3-hooks-en.mp4">▶ Watch</a> · <a href="articles/03-hooks.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 4 · Document lifecycle: Submit, Cancel, Amend <sub>(3:10)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-4-lifecycle-en.mp4"><img src="video-thumbs/video-04-en.jpg" width="320" alt="Watch video 4 · Document lifecycle: Submit, Cancel, Amend"></a></td>
<td>Submit creates the waybill and the journal entry in one transaction; submitted documents are immutable; cancel posts a reversing entry; amend creates a new revision.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-4-lifecycle-en.mp4">▶ Watch</a> · <a href="articles/04-lifecycle.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 5 · Operations: the parcel state machine <sub>(3:00)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-5-ops-en.mp4"><img src="video-thumbs/video-05-en.jpg" width="320" alt="Watch video 5 · Operations: the parcel state machine"></a></td>
<td>Filtering on a projected field, the scan timeline, no skipped states, an error then a success on the same form, and no cancelling a delivered order.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-5-ops-en.mp4">▶ Watch</a> · <a href="articles/05-ops.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 6 · Customer care sees operations <sub>(2:30)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-6-care-en.mp4"><img src="video-thumbs/video-06-en.jpg" width="320" alt="Watch video 6 · Customer care sees operations"></a></td>
<td>Tickets jump to High with a +24h SLA based on keywords; the CARE replica card reads a copy kept by the CDC worker.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-6-care-en.mp4">▶ Watch</a> · <a href="articles/06-care.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 7 · Multi-tenancy <sub>(2:28)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-7-tenants-en.mp4"><img src="video-thumbs/video-07-en.jpg" width="320" alt="Watch video 7 · Multi-tenancy"></a></td>
<td>Two companies on one server: same URL, different data; Links never cross tenants, 403/400 when the tenant is unclear, RLS returns 0 rows.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-7-tenants-en.mp4">▶ Watch</a> · <a href="articles/07-tenants.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 8 · Fail-closed security <sub>(2:02)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-8-failclosed-en.mp4"><img src="video-thumbs/video-08-en.jpg" width="320" alt="Watch video 8 · Fail-closed security"></a></td>
<td>Connect as a superuser and the kernel refuses to start, before Flyway runs any migration; the application role is NOSUPERUSER NOBYPASSRLS.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-8-failclosed-en.mp4">▶ Watch</a> · <a href="articles/08-failclosed.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 9 · For developers: writing an Astra app <sub>(2:22)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-9-developer-en.mp4"><img src="video-thumbs/video-09-en.jpg" width="320" alt="Watch video 9 · For developers: writing an Astra app"></a></td>
<td>An app is plain Java + YAML on astra-spi; dev-mode live reload adds a new column in 0.73 s; 44 integration tests against real PostgreSQL, Seata and Redis.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-9-developer-en.mp4">▶ Watch</a> · <a href="articles/09-developer.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 10 · Running on Kubernetes <sub>(2:06)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-10-k8s-en.mp4"><img src="video-thumbs/video-10-en.jpg" width="320" alt="Watch video 10 · Running on Kubernetes"></a></td>
<td>Two kernel pods write in parallel with no duplicate and no gap in the numbering; a rolling restart under load, and what is still missing (no drain yet).<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-10-k8s-en.mp4">▶ Watch</a> · <a href="articles/10-k8s.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 11 · Keycloak: one identity, roles per tenant, permissions per DocType <sub>(2:18)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-11-keycloak-en.mp4"><img src="video-thumbs/video-11-en.jpg" width="320" alt="Watch video 11 · Keycloak: one identity, roles per tenant, permissions per DocType"></a></td>
<td>PKCE login with the Astra theme, roles as Keycloak groups, permissions declared on the DocType; the maker of a payment voucher cannot approve it (403).<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-11-keycloak-en.mp4">▶ Watch</a> · <a href="articles/11-keycloak.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 12 · Append-only ledger <sub>(2:32)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-12-ledger-en.mp4"><img src="video-thumbs/video-12-en.jpg" width="320" alt="Watch video 12 · Append-only ledger"></a></td>
<td>Double-entry postings ride the document's transaction, cancel reverses, a trigger blocks UPDATE even for the table owner, monthly partitions.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-12-ledger-en.mp4">▶ Watch</a> · <a href="articles/12-ledger.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 13 · Tenant overlays <sub>(2:24)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-13-overlay-en.mp4"><img src="video-thumbs/video-13-en.jpg" width="320" alt="Watch video 13 · Tenant overlays"></a></td>
<td>Hanoi adds VAT fields and an island zone with one YAML file, live immediately; the Express app does not change a line.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-13-overlay-en.mp4">▶ Watch</a> · <a href="articles/13-overlay.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 14 · Tier 2 Wasm: each tenant's own shipping formula <sub>(2:20)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-14-wasm-en.mp4"><img src="video-thumbs/video-14-en.jpg" width="320" alt="Watch video 14 · Tier 2 Wasm: each tenant's own shipping formula"></a></td>
<td>A Tết promotion written in Rust (421 bytes) switches the fee from 73,000 to 51,000; an infinite loop is stopped at 50 ms.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-14-wasm-en.mp4">▶ Watch</a> · <a href="articles/14-wasm.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 15 · MCP: AI agents use Astra with the user's permissions <sub>(2:24)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-15-mcp-en.mp4"><img src="video-thumbs/video-15-en.jpg" width="320" alt="Watch video 15 · MCP: AI agents use Astra with the user's permissions"></a></td>
<td>Real Claude calls tools over MCP: PII is masked, the customer care agent cannot create orders, and the accountant's COD question is answered from the ledger.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-15-mcp-en.mp4">▶ Watch</a> · <a href="articles/15-mcp.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 16 · Rust CDC + Sync-Aware LSN <sub>(2:36)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-16-cdc-en.mp4"><img src="video-thumbs/video-16-en.jpg" width="320" alt="Watch video 16 · Rust CDC + Sync-Aware LSN"></a></td>
<td>A Rust worker reads the WAL, writes return X-Tx-LSN, and a read from a replica that has not caught up gets 202 Sync Pending instead of stale data.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-16-cdc-en.mp4">▶ Watch</a> · <a href="articles/16-cdc.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 17 · Seata: one submit, three resources <sub>(2:26)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-17-seata-en.mp4"><img src="video-thumbs/video-17-en.jpg" width="320" alt="Watch video 17 · Seata: one submit, three resources"></a></td>
<td>The AT branch charges the BMS credit limit, the TCC branch holds a slot in Redis, the kernel commits last; one branch refusing rolls everything back.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-17-seata-en.mp4">▶ Watch</a> · <a href="articles/17-seata.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 19 · HRM: attendance and payroll <sub>(2:40)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-19-hrm-en.mp4"><img src="video-thumbs/video-19-en.jpg" width="320" alt="Watch video 19 · HRM: attendance and payroll"></a></td>
<td>Following Frappe HRMS concepts: attendance sets working days, Payroll Entry computes salary slips in parallel, a courier bonus in Wasm, one accrual journal entry for the period, cancel reverses; the AI agent only sees masked names.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-19-hrm-en.mp4">▶ Watch</a> · <a href="articles/19-hrm.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 20 · STMS: vehicle dispatch with Timefold + AI copilot <sub>(2:58)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-20-stms-en.mp4"><img src="video-thumbs/video-20-en.jpg" width="320" alt="Watch video 20 · STMS: vehicle dispatch with Timefold + AI copilot"></a></td>
<td>Timefold plans routes by capacity and time window and re-plans on a breakdown, an urgent order or a traffic jam; the copilot takes Vietnamese commands and calls real tools. The copilot's LLM is simulated from the demo script, labelled on every frame.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-20-stms-en.mp4">▶ Watch</a> · <a href="articles/20-stms.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 21 · SAML SSO and SCIM <sub>(2:32)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-21-sso-en.mp4"><img src="video-thumbs/video-21-en.jpg" width="320" alt="Watch video 21 · SAML SSO and SCIM"></a></td>
<td>Login through a signed SAML IdP, IdP groups become tenant roles; SCIM 2.0 creates, regroups, deactivates and deletes users per tenant, and another tenant's token is blocked.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-21-sso-en.mp4">▶ Watch</a> · <a href="articles/21-sso.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 22 · Software that evolves: plugin tiers 0 · 1 · 2 <sub>(4:33, Vietnamese narration)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22-tiers-vi.mp4"><img src="video-thumbs/video-22.jpg" width="320" alt="Watch video 22 · Software that evolves (Vietnamese)"></a></td>
<td>The three layers on a 2-pod cluster: the core compiled in, with prices as Drools rules analysts edit and approve like code; carrier and per-country e-invoice plugins swapped while running, with a per-pod canary and automatic rollback; Tier 2 Wasm written by Claude Code over MCP, proposed by an AI token that cannot approve it.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22-tiers-vi.mp4">▶ Watch (Vietnamese)</a> · clips <a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22a-tier0-vi.mp4">Tier 0</a>, <a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22b-tier1-vi.mp4">Tier 1</a>, <a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22c-tier2-vi.mp4">Tier 2</a> · <a href="articles/22-plugin-tiers.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 22 · Layered pricing <sub>(2:45, Vietnamese narration)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22-pricing-vi.mp4"><img src="video-thumbs/video-22-pricing.jpg" width="320" alt="Watch video 22 · Layered pricing (Vietnamese)"></a></td>
<td>Shared Drools rules, then the segment's PricingRule, then the customer's own Wasm plugin that only declares the difference; one Shop ABC order line by line, and a rule change the customer inherits without touching the plugin.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22-pricing-vi.mp4">▶ Watch (Vietnamese)</a> · <a href="articles/22-plugin-tiers.md">Read the article</a></td>
</tr>
<tr><th colspan="2" align="left">Video 22d · Per-customer prices, changed the same day: recorded live <sub>(4:34)</sub></th></tr>
<tr>
<td width="330"><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22d-live-en.mp4"><img src="video-thumbs/video-22d-live-en.jpg" width="320" alt="Watch video 22d · Per-customer prices, changed the same day"></a></td>
<td>Recorded on the 2-pod k3d cluster: a BA edits Drools price rules on the Desk (a <code>System.exit</code> is refused on save), an admin approves and the rules go to one pod, then both; Claude Code turns Shop ABC's contract annex into a Wasm pricing plugin with a backtest and cannot approve it (403); a deliberately faulty version is refused by the host and rolled back automatically, with no failed order.<br><a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-video-22d-live-en.mp4">▶ Watch</a> · <a href="articles/22-plugin-tiers.md">Read the article</a></td>
</tr>
</table>

</details>
