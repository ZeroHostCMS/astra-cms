# Compliance Built Into the Metadata

> **Target design.** This page describes where Astra CMS is going. Code samples here may not compile yet. What runs today is listed in [What runs today](../what-runs-today.md); the other design pages are in the [blueprint index](../../README.md).

SOC 2 Type II and ISO 27001 certify an *operator* (the organisation running the service) over an observation period. GDPR and its regional counterparts bind *controllers and processors*. No open-source codebase is "SOC 2 certified". A platform can still make those outcomes cheaper: ship the controls, generate the evidence, and keep the data model compliant by construction. A hosted Astra Cloud would pursue the certifications itself; self-hosting operators inherit the controls and the evidence pipeline.

## 1. Frameworks in scope and how Astra maps to them

| Framework | Scope | What Astra provides |
| --- | --- | --- |
| **SOC 2 Type II** (AICPA Trust Services Criteria) | Security, Availability, Processing Integrity, Confidentiality, Privacy | Control implementations and continuous evidence export for CC-series criteria: logical access (CC6), change management (CC8), monitoring (CC7), availability (A1), processing integrity (PI1), privacy (P-series). Control matrix in `docs/compliance/soc2.md`. |
| **ISO/IEC 27001:2022** + 27017 / 27018 / 27701 | ISMS, cloud controls, PII in cloud, privacy management | Annex A control mapping, asset inventory from DocType metadata, access review workflows, supplier (sub-processor) register, privacy information management hooks. |
| **GDPR / UK GDPR** | EU/UK personal data | Data classification, legal basis, RoPA generation, DSAR automation, retention and erasure, breach workflow (72h), DPIA templates, processor/sub-processor records, EU residency profile. |
| **Vietnam PDPL** (Law 91/2025/QH15, Decree 356/2025, effective 1 Jan 2026; replaces Decree 13/2023) | Personal data of Vietnamese data subjects | Basic vs sensitive data categories, consent records, impact assessment dossiers, cross-border transfer records, request-response timelines, VN residency profile. |
| **CCPA/CPRA**, **LGPD**, **PDPA (SG)**, **APPI**, **PIPL** | Regional privacy laws | Same privacy engine with jurisdiction profiles: rights catalogue, notice requirements, localisation rules (PIPL, VN) enforced by `ResidencyPolicy`. |
| **SOX ITGC** (for ERP customers) | Change management, access, segregation of duties, audit trail | Signed, approved, audited rollouts; SoD rules on DocType actions; immutable ledgers; period locks; access reviews. |
| **PCI DSS 4.0.1** | Card data | Designed to keep cardholder data **out of scope**: tokenisation via payment providers, no PAN storage, network and secrets policies for payment apps. |
| **HIPAA** (optional profile) | US health data | Field-level encryption, access logging, BAA-ready controls for apps that declare PHI. |
| **EU AI Act** (phased 2025-2027; high-risk dates being deferred by the Digital Omnibus) + **ISO/IEC 42001**, **NIST AI RMF** | AI systems and governance | Agent action logging, human-in-the-loop gates, model and prompt versioning, transparency notices, PII redaction before external model calls, tenant opt-out, AI inventory. |
| **EU DORA** (financial entities, since Jan 2025), **NIS2** | Operational resilience, ICT third-party risk | Resilience testing hooks, incident reporting workflow, RTO/RPO evidence, sub-processor register. |
| **EU Cyber Resilience Act** (reporting from Sept 2026, full application Dec 2027) | Products with digital elements | SBOM per release, vulnerability handling process, coordinated disclosure, security update policy; Astra project operates as an open-source steward. |
| **WCAG 2.2 AA**, **EU Accessibility Act** (June 2025), **Section 508** | Accessibility | Desk UI built to WCAG 2.2 AA; automated and manual audits in CI. |
| **OWASP ASVS**, **NIST SSDF**, **SLSA**, **OpenSSF Scorecard**, **CIS Kubernetes Benchmark** | Secure engineering and supply chain | ASVS Level 2 baseline (Level 3 for auth, payments, ledgers); SSDF-aligned SDLC; SLSA Level 3 builds; Scorecard in CI; hardened Helm defaults. |

## 2. Compliance metadata on DocTypes

Compliance is declared where the data is declared. Each field can carry:

| Attribute | Values | Drives |
| --- | --- | --- |
| `classification` | public, internal, confidential, restricted | Default permissions, masking, export rules, log redaction |
| `pii` / `sensitive` | true, possible, special-category (health, biometric, ...) | RoPA, DSAR scope, encryption defaults, AI redaction |
| `legal-basis` | consent, contract, legal-obligation, vital-interest, public-task, legitimate-interest | RoPA, consent checks on write, erasure exemptions |
| `retention` | period, anchor, reason, then: delete / anonymise / archive | Retention jobs, legal holds, deletion evidence |
| `residency` | tenant-region, eu-only, vn-only, any | `ResidencyPolicy` enforcement on storage, cache, backups, LLM calls |
| `encrypt` | none, field, deterministic (searchable) | Field-level encryption with tenant keys |
| `mask` / `dsar` | mask pattern; export / redact / exclude | Desk display, exports, DSAR packages |

From this metadata the platform **generates**: the Record of Processing Activities, a data map per tenant, DSAR packages, retention schedules, DPIA/PDPL impact-assessment skeletons, and the data inventory ISO 27001 asks for.

## 3. Control implementations in the kernel

* **Identity and access (SOC 2 CC6, ISO A.5/A.8).** OIDC and SAML SSO, MFA enforcement, SCIM provisioning and deprovisioning, RBAC plus attribute rules, least-privilege defaults, periodic **access reviews** generated as workflows, break-glass accounts with mandatory justification and auto-expiry, session policies.
* **Segregation of duties (SOX, SOC 2 PI1).** SoD rules are DocType-level policies: the user who creates a Payment Entry cannot submit it; approval chains are workflow states; violations are blocked and logged.
* **Tamper-evident audit trail (CC7, A.8.15, GDPR Art. 30/32).** Every DocType change, permission change, rollout, agent action, admin action and export is written to an append-only `ledger` DocType with a hash chain, exportable to WORM storage and SIEM (`AuditSink`: OpenTelemetry logs, syslog, OCSF). Retention and legal hold apply to audit data too.
* **Encryption and keys (CC6.1, A.8.24).** TLS 1.3 everywhere, encryption at rest, field-level encryption for `encrypt: field`, keys from `KeyProvider` (AWS KMS, GCP KMS, Azure Key Vault, HashiCorp Vault, HSM), **BYOK per tenant**, rotation, and crypto-shredding for erasure where records must otherwise stay immutable.
* **Privacy operations (GDPR Ch. III, PDPL).** DSAR portal and API: access, export (JSON/CSV), rectification, erasure, restriction, portability, objection, with deadlines tracked per jurisdiction. Erasure on ledgers is implemented by pseudonymising the subject reference and shredding the key while preserving the financial record under the legal-obligation basis. Consent is a DocType with versioned purposes. Breach workflow with 72-hour clock, notification templates, and evidence capture.
* **Data residency and sovereignty.** Tenants pin a region; `ResidencyPolicy` enforces it on primary storage, caches, backups, search, object storage, **and LLM providers**. Deployment profiles: `eu`, `us`, `vn`, `sg`, `custom`. No cross-region replication of PII unless the tenant's transfer record permits it.
* **Change management (CC8, SOX).** Signed, SBOM-attached, provenance-recorded artifacts; four-eyes approval for production rollouts; environment separation; every rollout audited; canary and rollback as compensating controls; DORA metrics as evidence.
* **Availability and resilience (A1, DORA).** HA on every tier, encrypted backups with point-in-time recovery, **restore tests as scheduled jobs with evidence**, published RPO/RTO targets, chaos and failover testing hooks, status and incident workflow.
* **Vulnerability and supply chain (CC7.1, CRA).** SCA, SAST, DAST and container scanning in CI; CVE response SLAs; `SECURITY.md` with coordinated disclosure; SBOM (CycloneDX) per release; SLSA Level 3 provenance; OpenSSF Scorecard and Best Practices badge tracked; annual third-party penetration test for the reference deployment.
* **Tenant isolation (CC6.1, 27018).** Row-level security with `tenant_id`, per-tenant keys, bulkheads against noisy neighbours, and optional **database-per-tenant** or **cluster-per-tenant** profiles for regulated customers.
* **Logging and monitoring (CC7.2).** Structured, PII-redacted logs; alerting on auth anomalies, privilege changes, mass exports, agent budget breaches; retention aligned to policy.
* **AI governance (EU AI Act, ISO 42001).** Every agent action logged with model, prompt version, inputs hash and outputs; **human approval gates** for high-impact actions (posting ledgers, changing permissions, bulk operations) configurable per tenant; PII redaction before external model calls; region-pinned or local models for residency; AI system inventory and transparency notices generated from `AgentContributor` and `ModelProvider` metadata.
* **Accessibility.** Desk components built and tested to WCAG 2.2 AA; automated axe checks and manual audit cadence documented.

## 4. Evidence automation

Compliance work is mostly evidence collection. Astra exports it continuously:

* `astra compliance evidence --framework soc2 --period 2026-Q3` produces access-review records, change records with approvals, backup and restore test results, vulnerability SLAs, incident logs, and audit-trail integrity proofs.
* Connectors push the same evidence to compliance automation platforms (Vanta, Drata, Secureframe and similar) through `AuditSink`.
* Control catalogues are maintained in machine-readable form (OSCAL) under `docs/compliance/`, so a control's implementation, owner and evidence source are one lookup.

## 5. Shared-responsibility matrix

| Area | Astra platform | Operator / tenant |
| --- | --- | --- |
| Controls implemented in software (access, audit, encryption, retention, residency, SoD) | Provides and tests | Configures, reviews |
| Evidence generation | Automates and exports | Retains, presents to auditors |
| Policies, risk assessment, training, vendor management | Templates and registers | Owns |
| Certification (SOC 2 report, ISO certificate) | Astra Cloud pursues for itself | Self-hosters pursue for their own scope |
| Legal roles (controller, processor, DPO) | Supports both roles | Decides and documents |
