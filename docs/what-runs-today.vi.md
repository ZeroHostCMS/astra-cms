# Những gì đang chạy

Yêu cầu: JDK 25, Docker Desktop, `kubectl` và `k3d` (k3s trong Docker). Đã kèm sẵn Maven wrapper.

```bash
# Tests: starts a throwaway PostgreSQL via Dev Services and proves tenant isolation end to end
./mvnw -pl astra-server -am test

# Option A: local dev with live reload (PostgreSQL + Redis + Keycloak on :8180 via Docker Compose)
make infra-up && make dev

# Option B: local Kubernetes (k3d: 2 kernel pods, PostgreSQL, Redis, Keycloak, Seata, Rust CDC worker, Traefik ingress)
make k3d-up          # API on http://localhost:8080/api, login page under /auth (ASTRA_PUBLIC_URL to change)
make demo            # two tenants, hooks, naming series, row-level security, validation
make demo-iam        # sign-in, tenant roles, permissions, member provisioning, self-join
make k3d-down

# Astra Express: the courier demo from docs/use-case-01.md (full feature set on Option B; scripts need Bash 5)
make demo-seed       # two tenants of orders, waybills, tickets, ledger and overlays, through the REST API
open http://localhost:8080/desk/                  # metadata-driven Desk UI (+ /desk/compare.html)
make demo-express    # 15 scenes; SCENES="4 5" PAUSE=0 to pick and skip pauses
make demo-hrm && make demo-stms && make demo-sso   # HR and payroll, vehicle routing, SAML SSO + SCIM
make demo-tiers      # plugin tiers 0/1/2, canary by pod, rollback, rules as data; PAUSE=0 runs straight through
scripts/mcp-claude.sh tuan saigon-express          # register Astra's MCP server with Claude Code

# Benchmark plugin tiers (docs/benchmark.md)
scripts/bench/plugin-tiers/run-jvm.sh              # trong JVM: chi phí từng tier, các tầng giá, hot-swap, rò bộ nhớ (không cần Docker)
scripts/bench/plugin-tiers/run-cluster.sh          # trên k3d: đơn/giây qua định giá xếp tầng, rollout dưới tải
```

Những gì demo kiểm chứng, tất cả từ code thật trong repository này:

| Cơ chế | Vị trí |
| --- | --- |
| Tenant được xác định từ `X-Astra-Tenant` hoặc subdomain, gắn vào `ScopedValue`, không bao giờ truyền qua tham số | `astra-kernel` `TenantResolverFilter`, `astra-spi` `TenantContext` |
| Row-level security trên mọi câu lệnh qua một setting cục bộ theo transaction; kernel từ chối khởi động nếu chạy bằng superuser hoặc role `BYPASSRLS` | `astra-doctype` `DocumentStore`, `RowLevelSecurityGuard`, Flyway `V1__astra_doc.sql` |
| DocType nạp từ YAML của app, được validate, phục vụ tại `/api/doc/{doctype}` và `/api/doctype` | Registry và resource của `astra-doctype` |
| Naming series an toàn trên cụm, theo từng tenant (`ART-00001`): không hở số, hoặc cấp số theo khối với `gapless: false` | `SeriesService` |
| App Tier 0 đóng góp một DocType và một lifecycle hook chỉ qua `astra-spi` | `astra-apps/cms` |
| Virtual thread cho mỗi request (`@RunOnVirtualThread`), Quarkus 3.39 trên JDK 25 | `DocResource`, `astra-server` |
| Đăng nhập qua Keycloak 26 với giao diện đăng nhập Astra (vi/en); server xác minh bearer token; vai trò theo tenant lấy từ nhóm Keycloak `/tenants/<tenant>/<role>`; admin tenant cấp tài khoản thành viên, người dùng công khai tự tham gia | `astra-iam`, `deploy/keycloak`, [docs/iam-mobile-integration.md](iam-mobile-integration.md) |
| Quyền DocType theo vai trò trong tenant (`read`, `create`, `write`, `if-owner`), áp dụng trong API sinh tự động | `DocPermissions`, `article.doctype.yaml` |
| `read: own`: vai trò chỉ đọc được tài liệu của chính người dùng; danh sách lọc theo chủ sở hữu trong SQL, tài liệu của người khác trả về 404 ở REST và không tìm thấy ở MCP, còn bản sao, sổ cái, sổ kho và tool của app cần quyền đọc đầy đủ | `PermissionRule`, `DocPermissions`, `DocumentStore.page` |
| Vòng đời submittable (nháp → đã duyệt → đã hủy → sửa đổi) với hook ghi chứng từ khác trong cùng transaction | `DocumentStore.submit/cancel/amend`, `DocumentService`, `astra-apps/express` |
| Tạo và duyệt trong một transaction (`POST /api/doc/{doctype}?submit=true`), và gửi lại yêu cầu tạo an toàn với `Idempotency-Key`: yêu cầu gửi lại nhận đúng tài liệu mà yêu cầu đầu đã tạo ([chi tiết](blueprint/doctype-engine.vi.md#3-vòng-đời-chứng-từ-phiên-bản-và-amend)) | `DocResource`, `DocumentStore.create`, `IdempotencyStore`, `V11__idempotency.sql` |
| Trường `projected: true` thành index biểu thức online (`CREATE INDEX CONCURRENTLY`) trên accessor leakproof `astra_field`, nên filter danh sách dùng được index dưới row-level security; `projected: materialised` thêm cột có kiểu cho lọc khoảng (`field__gt`, `__lt`) | `ProjectionIndexer`, `MaterialisedProjections`, `GET /api/doctype/{name}/projections` |
| Bảng con: trường `Table` chứa tối đa 500 dòng của một DocType khai `kind: child`, được kiểm tra như trường của chính tài liệu; lỗi ghi rõ dòng (`lines[2].qty`), mỗi dòng giữ `row_id` qua các lần sửa, Desk sửa dạng lưới, và ô `pii` được che với agent | `ChildRows`, `DocumentValidator`, `Document.rows` |
| Trường Link được kiểm tra trong phạm vi tenant; trường read-only thuộc về hook; series theo ngày (`ORD-.YYYYMMDD.-.#######`) | `DocumentStore`, `DocumentValidator`, `SeriesService` |
| Desk UI sinh từ metadata DocType, có API inspector và màn hình so sánh hai tenant | `astra-server` `META-INF/resources/desk` |
| Sổ cái append-only (trigger từ chối `UPDATE`, `DELETE` và `TRUNCATE`), phân vùng theo tháng, bút toán kép cân, bút toán đảo; ngày hạch toán phải từ mười năm trước đến một năm sau ngày hôm nay của tenant; maker/checker (phân tách nhiệm vụ) khi submit | `V3__ledger.sql`, `V12__ledger_months.sql`, `LedgerStore`, SPI `GeneralLedger`, `DocPermissions` |
| Sổ kho: số lượng và giá trị theo mặt hàng và kho, trong bảng append-only phân vùng theo tháng, ghi cùng transaction với chứng từ làm thay đổi tồn kho. Giá vốn bình quân di động; tồn kho được phép âm, khi đó tính theo đơn giá gần nhất đã biết, và lần nhập kế tiếp ghi phần chênh lệch thành bút toán đánh giá lại. Mỗi chứng từ chỉ ghi một lần và được đảo theo đúng giá trị ban đầu, và hàng còn lại có giá vốn vô lý sau khi đảo được đánh giá lại theo đơn giá gần nhất đã biết; mọi thay đổi giá trị đều trả về cho bên gọi để ghi sổ cái. Có thể tính lại số dư từ sổ kho. Ai được đọc mọi tài liệu `Warehouse` thì đọc được sổ kho qua `GET /api/stock/balances` và `/api/stock/entries`; thu ngân thì không. Giới hạn: giá vốn được tính theo thứ tự ghi sổ, nên một lần nhập xuất ghi lùi ngày vẫn giữ ngày của nó nhưng không làm đổi giá vốn của những gì đã ghi trước. `StockEntry` và `StockCount` ghi vào sổ kho này | `V10__stock_ledger.sql`, `StockLedgerStore`, `StockValue`, SPI `StockLedger`, `StockResource` |
| Overlay DocType theo tenant, áp dụng lúc chạy, không cần restart | `Overlays`, `DocTypeOverlays`, `tenants/*/overlays` |
| Ngôn ngữ, múi giờ và tiền tệ theo tenant: lỗi có mã ổn định, bằng tiếng Anh và tiếng Việt theo `Accept-Language`, nhãn DocType và nội dung được dịch, ngày nghiệp vụ theo múi giờ của tenant, số tiền có mã ISO 4217, tỷ giá, và sổ cái giữ cả số tiền giao dịch lẫn số tiền gốc ([hướng dẫn](internationalisation.vi.md)) | `Catalog`, `LocaleResolverFilter`, `TenantSettingsService`, `BusinessClock`, `ExchangeRateService`, `LedgerStore`, `V9__ledger_currency.sql` |
| ERP core: dữ liệu gốc dùng chung cho các app nghiệp vụ: `Company` (mỗi tenant một công ty), `Store`, `Warehouse`, `UoM`, `ItemGroup`, `Item` kèm các đơn vị khác và hệ số quy đổi, `TaxCategory`, `Customer` và `Account`, giá bán đã gồm VAT, có quyền cho thu ngân, quản lý cửa hàng và kế toán. Mặt hàng đã phát sinh trong sổ kho thì giữ nguyên đơn vị tồn kho, và mặt hàng còn số dư thì vẫn phải theo dõi tồn kho. Chưa có mua hàng hay bán hàng tại quầy, và chưa có chứng từ nào dùng đến phương pháp tính thuế | `astra-apps/erp-core`, `ItemHook`, `StoreHook`, `CompanyHook` |
| Công thức: một `Recipe` đã duyệt cho biết một món đang bán, hoặc một mẻ gồm nhiều món, được làm từ những gì, theo từng cỡ hoặc cho mọi cỡ chưa có công thức riêng; `l` và `L` là cùng một cỡ. Nguyên liệu là mặt hàng có theo dõi tồn kho, nhập theo bất kỳ đơn vị nào mặt hàng đó đã khai báo; hao hụt là tỷ lệ phần trăm cộng thêm vào định lượng: 200 ml với hao hụt 5% sẽ trừ kho 210 ml. Duyệt công thức mới sẽ thay công thức đang áp dụng của món và cỡ đó trong cùng transaction; hủy công thức đang áp dụng thì không còn công thức nào thay thế. `Consumption` đổi các dòng bán hàng, kể cả nguyên liệu thêm, bớt hoặc đặt theo tỷ lệ so với công thức ("không đường", "nửa đường"), thành số lượng cần trừ kho; phần không trừ được, ví dụ nguyên liệu đã bị bỏ đơn vị quy đổi, sẽ được báo lại chứ không chặn việc bán hàng. Quản trị viên và quản lý cửa hàng soạn công thức, kế toán được xem, thu ngân và `release-bot` không xem được. Chưa có gì gọi `Consumption`: hiện chưa có chứng từ bán hàng | `astra-apps/erp-stock`, `RecipeHook`, `RecipeExpander`, SPI `Consumption` |
| Chứng từ kho: `StockEntry` (phiếu nhập kho, xuất kho hoặc chuyển kho, nhập số lượng theo bất kỳ đơn vị nào của mặt hàng) và `StockCount` (phiếu kiểm kho; một mặt hàng có thể đếm theo nhiều đơn vị; khi duyệt, phần chênh lệch được tính theo tồn kho tại đúng lúc đó và phiếu mang ngày hôm đó, nên phiếu kiểm kho cuối tháng phải được duyệt ngay trong ngày cuối tháng). Duyệt phiếu sẽ ghi sổ kho và một bút toán sổ cái trong cùng một transaction, hủy phiếu sẽ đảo cả hai. Giá trị nhập kho đúng bằng số lượng nhân đơn giá, làm tròn theo đơn vị tiền tệ. `InventoryAccounts`, mỗi tenant một bản, khai báo các tài khoản hạch toán, và có thể đặt tài khoản hàng tồn kho riêng cho từng kho; kho đang còn hàng thì không đổi được tài khoản, và một tài khoản chỉ được chọn làm tài khoản hàng tồn kho khi số dư của nó bằng 0. Hãy đổi tài khoản hàng tồn kho vào lúc vắng: việc đổi phải chờ các chứng từ đang ghi sổ, và có thể chờ lâu nếu chứng từ được ghi sổ liên tục. Người lập phiếu nhập hoặc xuất kho có thể chọn một `StockReason` ("Nợ nhà cung cấp", "Bữa ăn nhân viên") chứ không chọn tài khoản: kế toán đã gắn sẵn tài khoản cho từng lý do, còn nếu để trống thì dùng tài khoản mặc định trong `InventoryAccounts`. Phiếu đã ghi vào một tài khoản mà nay là tài khoản hàng tồn kho thì không hủy được. `make demo-seed` điền sẵn tài khoản và lý do cho những tenant demo Việt Nam, nhưng đó chỉ là đề xuất: kế toán phải xác nhận lại. Quản trị viên và quản lý cửa hàng lập và duyệt phiếu, kế toán xem phiếu, thiết lập tài khoản và lý do, thu ngân và `release-bot` của agent không xem được gì. Giới hạn: tài khoản hàng tồn kho chỉ khớp với sổ kho khi không ai ghi vào đó bằng cách khác; giá nhập kho được lấy đúng như đã nhập và thuế GTGT đầu vào chưa được tách riêng, nên doanh nghiệp theo phương pháp khấu trừ cần nhập giá chưa VAT và tự hạch toán phần thuế đó | `astra-apps/erp-stock`, `StockEntryHook`, `StockCountHook`, `InventoryAccountsHook`, `StockReasonHook`, `StockDocumentsTest` |
| Sandbox Tier 2: WebAssembly của tenant (viết bằng Rust) chạy trên Chicory, giới hạn bộ nhớ và thời gian | `astra-plugin-host`, `astra-apps/express/wasm` |
| MCP server (Streamable HTTP) dùng token, tenant và quyền của người gọi; che trường `pii`; tool do app đóng góp | `astra-ai`, SPI `McpTool` |
| Worker CDC bằng Rust giải mã `pgoutput` vào bảng replica; Sync-Aware LSN (`X-Tx-LSN`, `X-Required-LSN` → `202 Sync Pending`) | `astra-cdc-rust`, `SyncAwareLsnFilter`, `ReplicaResource` |
| Global transaction Apache Seata 2.6: nhánh AT trên schema của module, nhánh TCC trên Redis, kernel commit cuối | `astra-tx-seata`, `OrderCreditHook`, `PickupCapacity` |
| HRM (nhân sự và tiền lương) theo khái niệm Frappe HRMS: chấm công quyết định ngày công, Payroll Entry tính phiếu lương song song trên virtual thread, thưởng KPI là Wasm của tenant, submit ghi một bút toán dồn tích qua `GeneralLedger` trong cùng transaction | `astra-apps/hrm`, `PayrollEntryHook`, `SalaryCalculator` |
| STMS: định tuyến xe bằng Timefold Solver (tải trọng và khung giờ là ràng buộc cứng), giải lại khi có sự cố, tool MCP và copilot điều phối (mô hình ngôn ngữ là bản giả lập cho demo; solver và tool chạy thật) | `astra-apps/stms`, `RoutePlanner`, `Replanner`, `DispatchCopilot` |
| SAML 2.0 SSO qua Keycloak brokering (assertion có chữ ký, nhóm của IdP thành role của tenant) và SCIM 2.0 Users/Groups theo tenant tại `/scim/v2`, tenant lấy từ token | `deploy/keycloak/realm`, `astra-iam` `ScimResource`, `ScimDirectory` |
| Plugin Tier 1 JVM riêng (mỗi phiên bản một class loader chỉ thấy JDK và SPI, bulkhead, capability `PartnerHttp`) và một đường phát hành chung cho Tier 1, Tier 2 và luật: admin duyệt, canary theo pod, tự rollback, ghim theo tenant và theo khách; giá là luật Drools do BA sửa (kiểm theo danh sách cho phép), plugin giá Wasm riêng của khách kế thừa giá đó | `astra-plugin-host` `jvm`, `rollout`; `astra-kernel` `rules`; `astra-apps/express-integrations`; `LayeredPricing` |

Chưa có trong lát cắt mỏng: điều kiện quyền theo dòng, chữ ký và SBOM cho release, audit hash-chain, mã hoá trường, Apache Doris, AI agent ngoài các tool MCP và Desk đầy đủ (dashboard, báo cáo). [Lộ trình](roadmap.vi.md) sắp thứ tự cho các phần này. [Tour](tour.md) giới thiệu bản demo trong một video (tiếng Anh).
