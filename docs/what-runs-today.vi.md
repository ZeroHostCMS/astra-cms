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
| Sổ kho: số lượng và giá trị theo mặt hàng và kho, trong bảng append-only phân vùng theo tháng, ghi cùng transaction với chứng từ làm thay đổi tồn kho. Giá vốn bình quân di động; tồn kho được phép âm, khi đó tính theo đơn giá gần nhất đã biết, và lần nhập kế tiếp ghi phần chênh lệch thành bút toán đánh giá lại. Mỗi chứng từ chỉ ghi một lần và được đảo theo đúng giá trị ban đầu, và hàng còn lại có giá vốn vô lý sau khi đảo được đánh giá lại theo đơn giá gần nhất đã biết; mọi thay đổi giá trị đều trả về cho bên gọi để ghi sổ cái. Có thể tính lại số dư từ sổ kho. Ai được đọc mọi tài liệu `Warehouse` thì đọc được sổ kho qua `GET /api/stock/balances` và `/api/stock/entries`; thu ngân thì không. Giới hạn: giá vốn được tính theo thứ tự ghi sổ, nên một lần nhập xuất ghi lùi ngày vẫn giữ ngày của nó nhưng không làm đổi giá vốn của những gì đã ghi trước. Hiện chưa có chứng từ nào ghi vào sổ kho | `V10__stock_ledger.sql`, `StockLedgerStore`, `StockValue`, SPI `StockLedger`, `StockResource` |
| Overlay DocType theo tenant, áp dụng lúc chạy, không cần restart | `Overlays`, `DocTypeOverlays`, `tenants/*/overlays` |
| Ngôn ngữ, múi giờ và tiền tệ theo tenant: lỗi có mã ổn định, bằng tiếng Anh và tiếng Việt theo `Accept-Language`, nhãn DocType và nội dung được dịch, ngày nghiệp vụ theo múi giờ của tenant, số tiền có mã ISO 4217, tỷ giá, và sổ cái giữ cả số tiền giao dịch lẫn số tiền gốc ([hướng dẫn](internationalisation.vi.md)) | `Catalog`, `LocaleResolverFilter`, `TenantSettingsService`, `BusinessClock`, `ExchangeRateService`, `LedgerStore`, `V9__ledger_currency.sql` |
| ERP core: dữ liệu gốc dùng chung cho các app nghiệp vụ: `Company` (mỗi tenant một công ty), `Store`, `Warehouse`, `UoM`, `ItemGroup`, `Item` kèm các đơn vị khác và hệ số quy đổi, `TaxCategory`, `Customer` và `Account`, giá bán đã gồm VAT, có quyền cho thu ngân, quản lý cửa hàng và kế toán. Mặt hàng đã phát sinh trong sổ kho thì giữ nguyên đơn vị tồn kho, và mặt hàng còn số dư thì vẫn phải theo dõi tồn kho. Chưa có chứng từ mua hàng hay bán hàng: hiện chưa có gì làm thay đổi tồn kho, và chỉ bảng giá dùng đến phương pháp tính thuế | `astra-apps/erp-core`, `ItemHook`, `StoreHook`, `CompanyHook` |
| Công thức: một `Recipe` đã duyệt cho biết một món đang bán, hoặc một mẻ gồm nhiều món, được làm từ những gì, theo từng cỡ hoặc cho mọi cỡ chưa có công thức riêng; `l` và `L` là cùng một cỡ. Nguyên liệu là mặt hàng có theo dõi tồn kho, nhập theo bất kỳ đơn vị nào mặt hàng đó đã khai báo; hao hụt là tỷ lệ phần trăm cộng thêm vào định lượng: 200 ml với hao hụt 5% sẽ trừ kho 210 ml. Duyệt công thức mới sẽ thay công thức đang áp dụng của món và cỡ đó trong cùng transaction; hủy công thức đang áp dụng thì không còn công thức nào thay thế. `Consumption` đổi các dòng bán hàng, kể cả nguyên liệu thêm, bớt hoặc đặt theo tỷ lệ so với công thức ("không đường", "nửa đường"), thành số lượng cần trừ kho; phần không trừ được, ví dụ nguyên liệu đã bị bỏ đơn vị quy đổi, sẽ được báo lại chứ không chặn việc bán hàng. Quản trị viên và quản lý cửa hàng soạn công thức, kế toán được xem, thu ngân và `release-bot` không xem được. Chưa có gì gọi `Consumption`: hiện chưa có chứng từ bán hàng | `astra-apps/erp-stock`, `RecipeHook`, `RecipeExpander`, SPI `Consumption` |
| Giá bán hàng (POS): `ModifierGroup` chứa cỡ, topping và mức đường; mỗi lựa chọn có chênh lệch giá và ảnh hưởng đến nguyên liệu. `PosPromotion` giảm theo phần trăm hoặc số tiền, tặng món (mua N tặng M) hoặc đặt giá combo, giới hạn theo mặt hàng, nhóm, cửa hàng, ngày, thứ trong tuần và giờ, kể cả qua nửa đêm. Mức ưu tiên cao nhất được xét trước, sau đó đến khuyến mãi giảm nhiều hơn cho khách; mỗi dòng có tối đa một khuyến mãi. Quản trị viên và quản lý cửa hàng duyệt khuyến mãi, kể cả bản nháp của chính mình; `release-bot` chỉ được đề xuất bản nháp. Khi thu ngân gọi `POST /api/doc/PosPriceBook` với nội dung rỗng, máy chủ lập bảng giá mà máy bán hàng cần khi mất mạng: thực đơn, tùy chọn, khuyến mãi đang chạy và đã lên lịch, khoảng 38 KB cho 300 mặt hàng. Nội dung do máy chủ ghi, không ai sửa được; nếu thực đơn không đổi, câu trả lời là 409 kèm phiên bản đã lưu. Máy chủ có thể tính lại giỏ hàng bằng đúng phiên bản đó. Số tiền là số nguyên theo đơn vị tiền nhỏ nhất; VAT làm tròn theo từng dòng (từ nửa đơn vị trở lên thì làm tròn lên), và khoản giảm cho nhiều dòng được chia hết, không lệch một đồng. Mỗi bảng giá ghi số hiệu bộ quy tắc tính giá của nó; bảng giá có số hiệu lạ sẽ bị từ chối chứ không được tính theo quy tắc khác. 144 ca tính giá dùng chung mô tả cách tính cho các chương trình khác. Giới hạn: tên trong bảng giá theo ngôn ngữ mặc định của tenant, hóa đơn có tối đa 200 dòng, mỗi dòng tối đa 10.000 món, và các khuyến mãi cùng mức ưu tiên không được thử hết mọi cách kết hợp: với các khuyến mãi chồng nhau đặt ra để thử, từ 1,9% (hai khuyến mãi) đến 6,8% (bốn khuyến mãi) trong 20.000 giỏ hàng ngẫu nhiên có giá tốt hơn, trung bình khoảng 9.000 đồng và nhiều nhất 60.000 đồng. Muốn tự quyết định, hãy đặt mức ưu tiên khác nhau. Phần này chưa có màn hình bán hàng và chứng từ bán hàng | `astra-apps/pos`, `ModifierGroupHook`, `PosPromotionHook`, `PosPriceBookHook`, `MenuPriceBook`, `pos-pricing-cases.json` |
| Sandbox Tier 2: WebAssembly của tenant (viết bằng Rust) chạy trên Chicory, giới hạn bộ nhớ và thời gian | `astra-plugin-host`, `astra-apps/express/wasm` |
| MCP server (Streamable HTTP) dùng token, tenant và quyền của người gọi; che trường `pii`; tool do app đóng góp | `astra-ai`, SPI `McpTool` |
| Worker CDC bằng Rust giải mã `pgoutput` vào bảng replica; Sync-Aware LSN (`X-Tx-LSN`, `X-Required-LSN` → `202 Sync Pending`) | `astra-cdc-rust`, `SyncAwareLsnFilter`, `ReplicaResource` |
| Global transaction Apache Seata 2.6: nhánh AT trên schema của module, nhánh TCC trên Redis, kernel commit cuối | `astra-tx-seata`, `OrderCreditHook`, `PickupCapacity` |
| HRM (nhân sự và tiền lương) theo khái niệm Frappe HRMS: chấm công quyết định ngày công, Payroll Entry tính phiếu lương song song trên virtual thread, thưởng KPI là Wasm của tenant, submit ghi một bút toán dồn tích qua `GeneralLedger` trong cùng transaction | `astra-apps/hrm`, `PayrollEntryHook`, `SalaryCalculator` |
| STMS: định tuyến xe bằng Timefold Solver (tải trọng và khung giờ là ràng buộc cứng), giải lại khi có sự cố, tool MCP và copilot điều phối (mô hình ngôn ngữ là bản giả lập cho demo; solver và tool chạy thật) | `astra-apps/stms`, `RoutePlanner`, `Replanner`, `DispatchCopilot` |
| SAML 2.0 SSO qua Keycloak brokering (assertion có chữ ký, nhóm của IdP thành role của tenant) và SCIM 2.0 Users/Groups theo tenant tại `/scim/v2`, tenant lấy từ token | `deploy/keycloak/realm`, `astra-iam` `ScimResource`, `ScimDirectory` |
| Plugin Tier 1 JVM riêng (mỗi phiên bản một class loader chỉ thấy JDK và SPI, bulkhead, capability `PartnerHttp`) và một đường phát hành chung cho Tier 1, Tier 2 và luật: admin duyệt, canary theo pod, tự rollback, ghim theo tenant và theo khách; giá là luật Drools do BA sửa (kiểm theo danh sách cho phép), plugin giá Wasm riêng của khách kế thừa giá đó | `astra-plugin-host` `jvm`, `rollout`; `astra-kernel` `rules`; `astra-apps/express-integrations`; `LayeredPricing` |

Chưa có trong lát cắt mỏng: điều kiện quyền theo dòng, chữ ký và SBOM cho release, audit hash-chain, mã hoá trường, Apache Doris, AI agent ngoài các tool MCP và Desk đầy đủ (dashboard, báo cáo). [Lộ trình](roadmap.vi.md) sắp thứ tự cho các phần này. [Tour](tour.md) giới thiệu bản demo trong một video (tiếng Anh).
