# Hệ thống plugin ("app")

> **Thiết kế mục tiêu.** Trang này mô tả hướng đi của Astra CMS. Code mẫu ở đây có thể chưa compile được. Những gì đã chạy nằm ở [Những gì đang chạy](../what-runs-today.vi.md); các trang thiết kế khác nằm trong [mục lục blueprint](../../README.vi.md).

Một **app** là một plugin mang theo DocType, hook vòng đời, phần cài đặt extension point, fixture, patch và asset Desk. Astra CMS và các module Astra ERP đều là app; module riêng của tenant cũng vậy.

> **Phần chạy được hôm nay** là lát cắt mỏng của mục này: ba tier, năm slot trong app Express (`carrier.booking`,
> `einvoice.issue`, `pricing.base`, `pricing.customer`, `ops.anomaly`), đường phát hành `AppRelease` / `AppPin` với
> canary theo pod và tự rollback, và các field manifest liệt kê trong
> [docs/plugin-tiers.md](../plugin-tiers.md#write-a-tier-1-plugin). Người đóng góp bắt đầu từ tài liệu đó: bản đồ
> code, vòng đời một release, cách thêm slot hay viết plugin, test, và giới hạn đã biết. Số đo nằm trong
> [docs/benchmark.md](../benchmark.md). Phần còn lại của trang này là thiết kế mục tiêu.

## 1. Extension point có kiểu

Interface Java có kiểu trong `astra-spi` kèm JSON Schema projection, được kiểm tra lúc nạp, dispatch không dùng reflection.

| Extension point | App đóng góp gì | Tier | MCP tool |
| --- | --- | --- | --- |
| `DocTypeContributor` | Định nghĩa DocType, fixture, patch | 0, 1 | n/a |
| `DocLifecycleHook` | `validate`, `before_save`, `after_insert`, `on_update`, `on_submit`, `on_cancel`, `on_trash`, enricher | 0, 1, 2 | Không |
| `WorkflowContributor` | State machine với role và transition | 0, 1 | Không |
| `ReportContributor` / `PrintFormatContributor` | Báo cáo, template in | 0, 1, 2 (script report) | Tùy chọn |
| `DeskContributor` | Workspace, dashboard, tùy biến form/list, client script | 0, 1 | Không |
| `RouteContributor` / `GraphQlContributor` | Endpoint tùy chỉnh (`/api/method/<app>.<fn>`), schema stitching | 0, 1, 2 | Tùy chọn |
| `EventConsumer` / `JobContributor` | Event handler, job định kỳ và job hàng đợi có leader election | 0, 1, 2 / 0, 1 | Có (trigger) |
| `TccParticipant` / `@AstraTccAction` | Nhánh Try-Confirm-Cancel trong một global transaction của Seata | 0, 1 | Không |
| `LedgerContributor` + migration | Bảng ledger append-only với migration expand/contract | 0 | Không |
| `DocTypeAdapter` | Virtual DocType trên hệ thống bên ngoài | 0, 1 | Không |
| `AuthProvider` / `PolicyContributor` | Identity provider, RBAC và policy dựa trên thuộc tính | 0, 1 | Không |
| `StorageAdapter` / `SearchAdapter` | Backend cho object storage, search và vector | 0, 1 | Không |
| `ToolContributor` / `AgentContributor` | Tool giới hạn theo capability (quyền năng lực) và agent có ngân sách | 0, 1, 2 / 0, 1 | **Có** |
| `ModelProvider` / `PromptContributor` | LLM provider đứng sau gateway; prompt và eval có phiên bản | 0, 1 | Không |
| `AuditSink` / `KeyProvider` / `ResidencyPolicy` | Exporter cho SIEM, key provider KMS/HSM (BYOK), quy tắc về vùng và chủ quyền dữ liệu | 0, 1 | Không |
| `ConsentProvider` / `DsarHandler` / `RetentionPolicy` | Nguồn consent, xử lý yêu cầu của chủ thể dữ liệu cho dữ liệu riêng của app, ghi đè chính sách lưu giữ | 0, 1 | Không |
| `CliCommand` | `astra <app> <command>` | 0 | Không |
| `ExtensionPointContributor` | Extension point mới, để app trở thành nền tảng cho các app khác | 0 | n/a |

## 2. Ba tầng cô lập

| | **Tier 0: Shared (build-time)** | **Tier 1: Isolated JVM (runtime)** | **Tier 2: Wasm sandbox (runtime)** |
| --- | --- | --- | --- |
| **Nạp** | Compile vào image bằng `astra build`; Quarkus `@BuildStep` + Jandex | `PluginClassLoader` riêng cho mỗi phiên bản app | Module Chicory, dùng pool; ABI tương thích Extism |
| **Chi phí dispatch** | Gọi trực tiếp | `MethodHandle` bind lúc nạp, gọi trên virtual thread có deadline | Hôm nay là interpreter Chicory (module parse một lần theo SHA-256, instance mới mỗi lần gọi); compile Wasm sang bytecode là bước tăng tốc dự kiến |
| **Thay đổi cần** | Rebuild image + rolling deploy | Hot-swap | Hot-swap |
| **Capability** | Tất cả, kể cả ledger và extension point mới | DocType, hook, workflow, report, route, event, job, TCC, tool, agent | Server script, script report, enricher, validator, tool, hàm thuần trên các host call được cấp |
| **Bán kính ảnh hưởng khi lỗi** | Pod | Bulkhead: timeout, giới hạn đồng thời, circuit breaker | Sandbox cứng: memory page, deadline, interrupt, không truy cập host khi chưa được cấp |
| **Ngôn ngữ** | Java / Kotlin | Java / Kotlin | Rust, Go, C/C++, C#, Zig, AssemblyScript, JavaScript, Python (Extism PDK) |
| **GraalVM native** | Có | Không | Có, chạy interpreter |
| **Mặc định cho** | App lõi (accounts, stock), mọi thứ chạy trên mỗi request | Module của tenant, tích hợp | Script của tenant, marketplace, **code do AI sinh** |

## 3. Manifest của app

```yaml
# astra-app.yaml
id: com.acme.vn-localisation
version: 2.3.1
spi: ">=1.2 <2"
tier: isolated-jvm
entrypoint: com.acme.vnloc.VnLocalisationApp
provenance: { author: team-finance, generator: claude-code, signed-by: acme-release-key }
depends: [ { id: io.astra.erp.accounts, version: ">=1.0" } ]
doctypes: [ doctypes/*.doctype.yaml ]
overlays: [ overlays/*.overlay.yaml ]            # customisations of other apps' DocTypes
fixtures: [ fixtures/vn-chart-of-accounts.json ]
patches:  [ patches/v2_3_0_backfill_tax_codes ]   # data patches, idempotent, versioned
capabilities:
  network: [ "https://api.einvoice.gov.vn" ]
  secrets: [ "acme/einvoice-cert" ]
  doctypes: [ Sales Invoice, Purchase Invoice, Company ]
  ledgers: [ GL Entry ]                           # read only unless tier 0
  llm: { provider: gateway, monthly-budget-usd: 100 }
tenancy: { scope: per-tenant, config-schema: config.schema.json }
runtime: { timeout: 50ms, max-concurrency: 256, circuit-breaker: { failure-rate: 0.5, window: 30s } }
compat: { keep-previous: 2, schema-upcasters: [ "v1->v2: com.acme.vnloc.upcast.V1ToV2" ] }
rollout: { strategy: canary, steps: [ 10%, 50%, 100% ], health: { error-budget: 1%, p99-ms: 20 }, auto-rollback: true }
```

## 4. Rollout trên cụm

**Hôm nay:** một tài liệu `AppRelease` mang artifact (base64, ghim bằng SHA-256); admin submit thì release chạy canary trên một pod; các pod đồng bộ bằng cách đọc lại PostgreSQL mỗi hai giây; một pod giữ advisory lock của PostgreSQL nâng canary từng pod hoặc rollback khi vượt ngân sách lỗi. Xem [docs/plugin-tiers.md](../plugin-tiers.md#3-life-of-a-release).

**Mục tiêu:** publish (artifact + manifest + chữ ký Sigstore + SBOM lên S3/MinIO hoặc OCI) → xác minh (chữ ký, khoảng SPI, policy về provenance) → announce (Redis Pub/Sub) → canary theo tỷ lệ pod với health gate → nạp song song, warm-up, trỏ lại dispatch một cách nguyên tử, drain, kiểm tra rò rỉ → tự động rollback toàn cụm khi health check thất bại → pod HPA khởi động sau kéo trạng thái hiện tại lúc boot.

## 5. Bảo mật

Capability thay vì permission (Wasm chỉ link các host function đã được cấp; isolated JVM được kiểm tra tại ranh giới kernel với danh tính plugin nằm trong `ScopedValue`). Artifact được ký, có SBOM, allow-list nhà phát hành, ghi lại `generator`. App không bao giờ chạm vào bảng của kernel; chỉ truy cập DocType khi đã khai báo; ledger chỉ app Tier 0 sở hữu mới ghi được; `tenant_id` kết hợp với row-level security của PostgreSQL. Mọi lần nạp, swap, rollback, cấp quyền, gọi tool và hành động của agent đều được audit.
