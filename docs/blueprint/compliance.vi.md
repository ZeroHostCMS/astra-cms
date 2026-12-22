# Tuân thủ tích hợp sẵn trong metadata

> **Thiết kế mục tiêu.** Trang này mô tả hướng đi của Astra CMS. Code mẫu ở đây có thể chưa compile được. Những gì đã chạy nằm ở [Những gì đang chạy](../what-runs-today.vi.md); các trang thiết kế khác nằm trong [mục lục blueprint](../../README.vi.md).

SOC 2 Type II và ISO 27001 chứng nhận *nhà vận hành* (tổ chức chạy dịch vụ) qua một kỳ quan sát. GDPR và các luật tương đương ở từng khu vực ràng buộc *bên kiểm soát và bên xử lý*. Không có codebase mã nguồn mở nào "được chứng nhận SOC 2". Dù vậy, một nền tảng vẫn có thể khiến các kết quả đó rẻ hơn: có sẵn control, tự sinh bằng chứng, và giữ mô hình dữ liệu tuân thủ ngay từ cấu trúc. Một Astra Cloud được host sẽ tự theo đuổi các chứng nhận; nhà vận hành tự host thừa hưởng control và đường ống bằng chứng.

## 1. Các khung trong phạm vi và cách Astra ánh xạ

| Khung | Phạm vi | Astra cung cấp |
| --- | --- | --- |
| **SOC 2 Type II** (AICPA Trust Services Criteria) | Security, Availability, Processing Integrity, Confidentiality, Privacy | Hiện thực control và xuất bằng chứng liên tục cho các tiêu chí nhóm CC: truy cập logic (CC6), quản lý thay đổi (CC8), giám sát (CC7), tính sẵn sàng (A1), toàn vẹn xử lý (PI1), quyền riêng tư (P-series). Ma trận control trong `docs/compliance/soc2.md`. |
| **ISO/IEC 27001:2022** + 27017 / 27018 / 27701 | ISMS, control cho cloud, PII trên cloud, quản lý quyền riêng tư | Ánh xạ control Annex A, kiểm kê tài sản từ metadata DocType, workflow rà soát truy cập, sổ đăng ký nhà cung cấp (bên xử lý phụ), hook quản lý thông tin quyền riêng tư. |
| **GDPR / UK GDPR** | Dữ liệu cá nhân EU/UK | Phân loại dữ liệu, cơ sở pháp lý, sinh RoPA, tự động hoá DSAR, thời hạn lưu (retention) và xoá, quy trình xử lý vi phạm (72 giờ), mẫu DPIA, hồ sơ bên xử lý / bên xử lý phụ, profile lưu trữ EU. |
| **Vietnam PDPL** (Luật 91/2025/QH15, Nghị định 356/2025, hiệu lực từ 1 Jan 2026; thay thế Nghị định 13/2023) | Dữ liệu cá nhân của chủ thể dữ liệu Việt Nam | Phân loại dữ liệu cơ bản / nhạy cảm, hồ sơ đồng ý, hồ sơ đánh giá tác động, hồ sơ chuyển dữ liệu xuyên biên giới, thời hạn phản hồi yêu cầu, profile lưu trữ VN. |
| **CCPA/CPRA**, **LGPD**, **PDPA (SG)**, **APPI**, **PIPL** | Luật quyền riêng tư khu vực | Cùng một privacy engine với profile theo khu vực pháp lý: danh mục quyền, yêu cầu thông báo, quy tắc nội địa hoá (PIPL, VN) được cưỡng chế bởi `ResidencyPolicy`. |
| **SOX ITGC** (cho khách hàng ERP) | Quản lý thay đổi, truy cập, phân tách nhiệm vụ (SoD), audit trail | Rollout có ký, có phê duyệt, có audit; quy tắc SoD trên hành động DocType; ledger bất biến; khoá kỳ; rà soát truy cập. |
| **PCI DSS 4.0.1** | Dữ liệu thẻ | Thiết kế để dữ liệu chủ thẻ **nằm ngoài phạm vi**: token hoá qua nhà cung cấp thanh toán, không lưu PAN, chính sách mạng và secret cho app thanh toán. |
| **HIPAA** (profile tuỳ chọn) | Dữ liệu y tế Mỹ | Mã hoá cấp field, log truy cập, control sẵn sàng cho BAA đối với app khai báo PHI. |
| **EU AI Act** (theo giai đoạn 2025-2027; các mốc high-risk đang được lùi theo Digital Omnibus) + **ISO/IEC 42001**, **NIST AI RMF** | Hệ thống AI và quản trị AI | Log hành động agent, cổng phê duyệt của con người (human-in-the-loop), quản lý phiên bản model và prompt, thông báo minh bạch, che PII trước khi gọi model bên ngoài, tenant opt-out, kiểm kê AI. |
| **EU DORA** (tổ chức tài chính, từ Jan 2025), **NIS2** | Khả năng phục hồi vận hành, rủi ro bên thứ ba ICT | Hook kiểm thử khả năng phục hồi, workflow báo cáo sự cố, bằng chứng RTO/RPO, sổ đăng ký bên xử lý phụ. |
| **EU Cyber Resilience Act** (báo cáo từ Sept 2026, áp dụng đầy đủ từ Dec 2027) | Sản phẩm có yếu tố số | SBOM cho mỗi bản phát hành, quy trình xử lý lỗ hổng, công bố có phối hợp, chính sách cập nhật bảo mật; dự án Astra hoạt động với vai trò open-source steward. |
| **WCAG 2.2 AA**, **EU Accessibility Act** (June 2025), **Section 508** | Khả năng tiếp cận | Desk UI xây theo WCAG 2.2 AA; audit tự động và thủ công trong CI. |
| **OWASP ASVS**, **NIST SSDF**, **SLSA**, **OpenSSF Scorecard**, **CIS Kubernetes Benchmark** | Kỹ thuật an toàn và chuỗi cung ứng | Nền ASVS Level 2 (Level 3 cho auth, thanh toán, ledger); SDLC theo SSDF; build SLSA Level 3; Scorecard trong CI; Helm mặc định đã cứng hoá. |

## 2. Metadata tuân thủ trên DocType

Tuân thủ được khai báo ở đúng nơi dữ liệu được khai báo. Mỗi field có thể mang:

| Thuộc tính | Giá trị | Chi phối |
| --- | --- | --- |
| `classification` | public, internal, confidential, restricted | Quyền mặc định, che dữ liệu, quy tắc export, che log |
| `pii` / `sensitive` | true, possible, special-category (health, biometric, ...) | RoPA, phạm vi DSAR, mã hoá mặc định, che dữ liệu cho AI |
| `legal-basis` | consent, contract, legal-obligation, vital-interest, public-task, legitimate-interest | RoPA, kiểm tra đồng ý khi ghi, ngoại lệ khi xoá |
| `retention` | period, anchor, reason, then: delete / anonymise / archive | Job retention, legal hold, bằng chứng xoá |
| `residency` | tenant-region, eu-only, vn-only, any | Cưỡng chế `ResidencyPolicy` trên storage, cache, backup, lời gọi LLM |
| `encrypt` | none, field, deterministic (searchable) | Mã hoá cấp field bằng khoá của tenant |
| `mask` / `dsar` | mask pattern; export / redact / exclude | Hiển thị trên Desk, export, gói DSAR |

Từ metadata này, nền tảng **tự sinh**: Record of Processing Activities, bản đồ dữ liệu theo tenant, gói DSAR, lịch thời hạn lưu (retention), khung DPIA / hồ sơ đánh giá tác động theo PDPL, và bản kiểm kê dữ liệu mà ISO 27001 yêu cầu.

## 3. Hiện thực control trong kernel

* **Danh tính và truy cập (SOC 2 CC6, ISO A.5/A.8).** OIDC và SAML SSO, bắt buộc MFA, SCIM cấp và thu hồi tài khoản, RBAC cộng quy tắc thuộc tính, mặc định ít quyền nhất, **rà soát truy cập** định kỳ sinh thành workflow, tài khoản break-glass có lý do bắt buộc và tự hết hạn, chính sách phiên.
* **Phân tách nhiệm vụ (SOX, SOC 2 PI1).** Quy tắc SoD là policy cấp DocType: người tạo Payment Entry không được submit nó; chuỗi phê duyệt là các trạng thái workflow; vi phạm bị chặn và ghi log.
* **Audit trail chống sửa (CC7, A.8.15, GDPR Art. 30/32).** Mọi thay đổi DocType, thay đổi quyền, rollout, hành động agent, hành động admin và export đều được ghi vào một DocType `ledger` append-only có chuỗi hash, xuất được ra WORM storage và SIEM (`AuditSink`: OpenTelemetry logs, syslog, OCSF). Thời hạn lưu (retention) và legal hold cũng áp dụng cho dữ liệu audit.
* **Mã hoá và khoá (CC6.1, A.8.24).** TLS 1.3 ở mọi nơi, mã hoá at rest, mã hoá cấp field cho `encrypt: field`, khoá từ `KeyProvider` (AWS KMS, GCP KMS, Azure Key Vault, HashiCorp Vault, HSM), **BYOK theo tenant**, xoay khoá, và crypto-shredding để xoá ở nơi bản ghi buộc phải giữ bất biến.
* **Vận hành quyền riêng tư (GDPR Ch. III, PDPL).** Cổng và API DSAR: truy cập, export (JSON/CSV), chỉnh sửa, xoá, hạn chế xử lý, di chuyển dữ liệu, phản đối, với thời hạn được theo dõi theo từng khu vực pháp lý. Xoá trên ledger được hiện thực bằng cách ẩn danh hoá (pseudonymise) tham chiếu chủ thể dữ liệu và huỷ khoá, đồng thời giữ bản ghi tài chính theo cơ sở pháp lý nghĩa vụ pháp lý. Sự đồng ý là một DocType với mục đích có phiên bản. Workflow xử lý vi phạm có đồng hồ 72 giờ, mẫu thông báo và thu thập bằng chứng.
* **Nơi lưu trữ (residency) và chủ quyền dữ liệu.** Tenant ghim một region; `ResidencyPolicy` cưỡng chế trên lưu trữ chính, cache, backup, search, object storage, **và nhà cung cấp LLM**. Profile triển khai: `eu`, `us`, `vn`, `sg`, `custom`. Không nhân bản PII xuyên region trừ khi hồ sơ chuyển dữ liệu của tenant cho phép.
* **Quản lý thay đổi (CC8, SOX).** Artifact có ký, kèm SBOM, ghi nhận xuất xứ; phê duyệt bốn mắt cho rollout production; tách biệt môi trường; mọi rollout đều có audit; canary và rollback là control bù trừ; DORA metrics làm bằng chứng.
* **Tính sẵn sàng và khả năng phục hồi (A1, DORA).** HA ở mọi tầng, backup mã hoá với point-in-time recovery, **kiểm thử restore là job định kỳ có bằng chứng**, công bố mục tiêu RPO/RTO, hook kiểm thử chaos và failover, workflow trạng thái và sự cố.
* **Lỗ hổng và chuỗi cung ứng (CC7.1, CRA).** SCA, SAST, DAST và quét container trong CI; SLA phản hồi CVE; `SECURITY.md` với quy trình công bố có phối hợp; SBOM (CycloneDX) cho mỗi bản phát hành; xuất xứ SLSA Level 3; theo dõi OpenSSF Scorecard và Best Practices badge; pentest bên thứ ba hàng năm cho triển khai tham chiếu.
* **Cô lập tenant (CC6.1, 27018).** Row-level security với `tenant_id`, khoá theo tenant, bulkhead chống tenant ồn ào, và profile tuỳ chọn **database-per-tenant** hoặc **cluster-per-tenant** cho khách hàng thuộc ngành bị quản lý chặt.
* **Log và giám sát (CC7.2).** Log có cấu trúc, đã che PII; cảnh báo khi có bất thường xác thực, thay đổi đặc quyền, export hàng loạt, vượt ngân sách agent; thời hạn lưu log theo chính sách.
* **Quản trị AI (EU AI Act, ISO 42001).** Mọi hành động agent được log kèm model, phiên bản prompt, hash input và output; **cổng phê duyệt của con người** cho hành động tác động lớn (ghi sổ ledger, đổi quyền, thao tác hàng loạt), cấu hình theo tenant; che PII trước khi gọi model bên ngoài; model ghim region hoặc model local để đáp ứng residency; kiểm kê hệ thống AI và thông báo minh bạch được sinh từ metadata của `AgentContributor` và `ModelProvider`.
* **Khả năng tiếp cận.** Các component của Desk được xây và kiểm thử theo WCAG 2.2 AA; kiểm tra axe tự động và lịch audit thủ công được ghi lại trong tài liệu.

## 4. Tự động hoá bằng chứng

Phần lớn công việc tuân thủ là thu thập bằng chứng. Astra xuất bằng chứng liên tục:

* `astra compliance evidence --framework soc2 --period 2026-Q3` xuất hồ sơ rà soát truy cập, hồ sơ thay đổi kèm phê duyệt, kết quả kiểm thử backup và restore, SLA xử lý lỗ hổng, log sự cố, và bằng chứng toàn vẹn của audit trail.
* Connector đẩy cùng bằng chứng đó sang các nền tảng tự động hoá tuân thủ (Vanta, Drata, Secureframe và tương tự) qua `AuditSink`.
* Catalogue control được duy trì ở dạng máy đọc được (OSCAL) trong `docs/compliance/`, nên cách hiện thực, người phụ trách và nguồn bằng chứng của một control chỉ cần một lần tra cứu.

## 5. Ma trận trách nhiệm chia sẻ

| Lĩnh vực | Nền tảng Astra | Nhà vận hành / tenant |
| --- | --- | --- |
| Control hiện thực trong phần mềm (truy cập, audit, mã hoá, retention, residency, SoD) | Cung cấp và kiểm thử | Cấu hình, rà soát |
| Sinh bằng chứng | Tự động hoá và xuất | Lưu giữ, trình cho auditor |
| Chính sách, đánh giá rủi ro, đào tạo, quản lý nhà cung cấp | Mẫu và sổ đăng ký | Sở hữu |
| Chứng nhận (báo cáo SOC 2, chứng chỉ ISO) | Astra Cloud tự theo đuổi cho chính mình | Người tự host theo đuổi cho phạm vi của mình |
| Vai trò pháp lý (bên kiểm soát, bên xử lý, DPO) | Hỗ trợ cả hai vai trò | Quyết định và ghi nhận |
