# Đa tenant (multi-tenancy)

> **Thiết kế mục tiêu.** Trang này mô tả hướng đi của Astra CMS. Code mẫu ở đây có thể chưa compile được. Những gì đã chạy nằm ở [Những gì đang chạy](../what-runs-today.vi.md); các trang thiết kế khác nằm trong [mục lục blueprint](../../README.vi.md).

Đa tenant là thuộc tính của kernel, không phải tính năng của app. Mọi dịch vụ kernel tự áp ranh giới tenant, nên app hay agent không thể vượt qua ranh giới đó.

## 1. Mô hình tenant

`Tenant` là một DocType kiểu `setup` do kernel sở hữu, nên onboarding, tạm ngưng và offboarding đều là vòng đời chứng từ bình thường, có audit.

```yaml
# Tenant document (kernel DocType)
name: acme-vn
status: active                      # provisioning | active | suspended | offboarding | archived
organisation: acme-group            # optional parent for group-wide sharing and reporting
isolation: shared-rls               # shared-rls | database-per-tenant | cluster-per-tenant
region: vn                          # enforced by ResidencyPolicy on storage, cache, backup, search, LLM
identity:
  resolution: [ subdomain, oidc-claim ]     # acme-vn.astra.example | token claim "tid"
  providers: [ { type: oidc, issuer: "https://login.acme.vn" }, { type: saml, metadata: "..." } ]
  scim: enabled
keys: { provider: aws-kms, byok: true, rotation: 90d }
apps:                                # globally installed, enabled here with pins and config
  - { id: io.astra.erp.accounts, pin: "1.x" }
  - { id: com.acme.vn-localisation, pin: "2.3.1", config: config/vn-loc.yaml }
overlays: [ overlays/*.overlay.yaml ]
api-version: "2026-03-01"
plan: enterprise                     # feature flags and quotas come from the plan, overridable per tenant
quotas: { users: 500, storage-gb: 2000, agent-tokens-per-month: 50_000_000, requests-per-sec: 2000 }
features: { ai-agents: true, marketplace: false }
```

## 2. Nhận diện tenant và ngữ cảnh

Request nhận diện tenant theo thứ tự: domain riêng hoặc subdomain, claim trong token OIDC, header tường minh cho tài khoản dịch vụ, tiền tố đường dẫn cho Desk. Kết quả được bind một lần cho mỗi request vào một `ScopedValue` và được kế thừa sang mọi virtual thread, subtask structured concurrency, hook, job và lời gọi agent. Các dịch vụ kernel đọc tenant từ scope đó; **không API nào nhận tenant làm tham số do bên gọi truyền vào**.

Một người dùng có thể thuộc nhiều tenant. Đổi tenant là một phiên mới với scope mới; quyền được đánh giá theo từng tenant.

## 3. Các profile cô lập

| Profile | Dữ liệu | Khoá | Compute | Dùng cho |
| --- | --- | --- | --- | --- |
| `shared-rls` (mặc định) | Một cụm PostgreSQL; cột `tenant_id` + row-level security trên mọi bảng, kể cả ledger và audit; partition theo hash tenant cho bảng lớn | Khoá dữ liệu riêng theo tenant dưới KMS của tenant | Pod dùng chung, bulkhead theo tenant và theo app | Phần lớn tenant; hàng nghìn tenant mỗi pod |
| `database-per-tenant` | Database riêng (trên cùng cụm hoặc cụm PostgreSQL riêng); cùng schema; vẫn bật RLS | BYOK | Pod dùng chung | Khách hàng thuộc ngành bị quản lý chặt, yêu cầu tách dữ liệu nghiêm ngặt, tenant lớn |
| `cluster-per-tenant` | PostgreSQL, Redis, storage riêng; pod Astra riêng | HYOK / HSM | Riêng | Triển khai chủ quyền dữ liệu hoặc air-gapped |

Tenant chuyển giữa các profile bằng `astra tenant migrate --to database-per-tenant`: snapshot, giai đoạn ghi kép, cutover, kiểm chứng; đọc không gián đoạn, ghi chỉ dừng dưới một giây lúc cutover.

## 4. Những gì được scope theo tenant

| Lĩnh vực | Hành vi theo tenant |
| --- | --- |
| Dữ liệu DocType và ledger | `tenant_id` + RLS; partition cho DocType có khối lượng lớn |
| Metadata | DocType gốc là toàn cục; overlay, ghim phiên bản và feature flag theo tenant; metadata hiệu lực được cache theo `(tenant, metadata-version)` |
| App | Cài toàn cục, bật theo tenant, ghim theo tenant, cấu hình theo tenant với kiểm tra JSON-Schema |
| Cache | Key L1/L2 gồm tenant và phiên bản metadata; invalidation nhận biết tenant |
| Event và job | Định tuyến kèm ngữ cảnh tenant; job định kỳ chạy theo tenant với fair scheduling và giới hạn đồng thời theo tenant |
| Giao dịch | Resource key của Seata và hash tag Redis gồm tenant |
| Search và vector | Index riêng theo tenant hoặc partition lọc theo tenant |
| Object storage | Prefix hoặc bucket riêng theo tenant, khoá riêng theo tenant |
| Danh tính | Nhà cung cấp danh tính, chính sách MFA, SCIM, chính sách phiên theo tenant |
| AI | Nhà cung cấp model, ghim region, ngân sách, chính sách che PII, cổng phê duyệt, opt-out theo tenant |
| Tuân thủ | RoPA, DSAR, lịch thời hạn lưu (retention), nơi lưu trữ (residency), xuất audit theo tenant |
| Quan sát | Mọi span, metric và log đều gắn tenant; dashboard và SLO theo tenant |

## 5. Organisation và chia sẻ

Một `Organisation` gom nhiều tenant (tập đoàn và các công ty con, chuỗi nhượng quyền, agency và khách hàng của agency). Trong một organisation, DocType có thể được khai báo `shareable` với policy tường minh (master chỉ đọc như Item hay mẫu hệ thống tài khoản, báo cáo hợp nhất giữa các công ty con). Chia sẻ luôn là opt-in, có log, và được biểu diễn bằng metadata; mặc định vẫn là cô lập chặt. ERP đa công ty trong một tenant do DocType `Company` đảm nhận và không liên quan đến tenancy.

## 6. Công bằng, quota và đo đếm (metering)

* **Bulkhead theo tenant và theo app**: giới hạn đồng thời virtual thread, rate limit request, giới hạn đồng thời job, và ngân sách token agent. Tenant ồn ào chỉ tự làm chậm chính mình, không ảnh hưởng hàng xóm.
* **Quota** lấy từ gói dịch vụ và có thể ghi đè theo tenant; vượt quota sinh event và, nếu được cấu hình, áp soft limit trước hard limit. Quota bao gồm compute và storage **và cả metadata**: số projection và index mỗi DocType và mỗi tenant, số overlay, số phiên bản app được giữ ấm.
* **Đo đếm (metering)** phát bản ghi sử dụng (request, dung lượng, job, token agent, seat) dưới dạng DocType `ledger` cho tích hợp tính phí. Astra không làm phần tính phí; nó cung cấp số liệu sử dụng cho hệ thống tính phí.

## 7. Vòng đời tenant

| Bước | Cơ chế |
| --- | --- |
| Provision | `astra tenant create` hoặc Admin API: tạo Tenant document, khoá, đặt region, bật app, chạy fixture và patch, kiểm chứng bằng conformance suite |
| Tùy biến | Overlay, ghim phiên bản, cấu hình, nhà cung cấp danh tính; tất cả có phiên bản và audit |
| Tạm ngưng | Request bị từ chối với trạng thái riêng của tenant; job tạm dừng; dữ liệu được giữ |
| Export | Xuất toàn bộ (DocType, file, audit, metadata, overlay) ở định dạng mở, phục vụ khả năng di chuyển và các yêu cầu cỡ DSAR |
| Offboard | Áp lịch thời hạn lưu (retention); xoá bằng mật mã thông qua huỷ khoá; ledger được giữ theo nghĩa vụ pháp lý với tham chiếu đã ẩn danh hoá (pseudonymised); ghi lại bằng chứng xoá |
| Migrate | Giữa các profile cô lập hoặc giữa các region bằng cơ chế cutover ghi kép đã mô tả ở trên |

## 8. Chế độ một tenant

`tenancy.mode: single` giữ nguyên mọi cơ chế nhưng cố định một tenant, nên một triển khai tự host cho một công ty không phải trả overhead tenancy và sau này có thể chuyển sang `multi` mà không cần migrate dữ liệu.
