# Tầm nhìn: Software After Software

> **Rút ngắn hành trình từ một ý tưởng đến một tính năng sẵn sàng cho production, từ vài tháng xuống vài ngày, thậm chí vài giờ, trong khi con người vẫn nắm quyền với các quyết định quan trọng.**

**Kiến trúc phục vụ tầm nhìn này ra sao.** Mỗi bước trong vòng từ nhu cầu đến tính năng ứng với một phần cụ thể của nền tảng:

| Bước | Điều gì trong Astra làm được việc đó |
| --- | --- |
| **Hiểu nhu cầu** | Mọi DocType, event và job đều là một MCP tool, giới hạn theo role và tenant, nên agent đọc đúng dữ liệu nghiệp vụ mà người dùng thấy, không hơn. |
| **Tạo năng lực mới** | Một tính năng là metadata: DocType mới là một file YAML, một quy tắc nghiệp vụ là một class hook, một script là một hàm Wasm. Mỗi việc đủ hẹp để agent làm trọn. |
| **Kiểm thử thay đổi** | Contract test, assertion capability và assertion ngân sách của `astra-plugin-testkit` cho vòng lặp pass/fail. Code do AI sinh mặc định chạy trong sandbox Wasm Tier 2 và ghi lại `provenance.generator`. |
| **Phát hành không phá vỡ** | Đổi schema không DDL, các phiên bản app chạy song song, ghim phiên bản theo tenant, canary rollout và tự rollback. Tùy biến của tenant nằm trong overlay, sống sót qua mọi lần nâng cấp. |
| **Con người nắm quyền** | Workflow phê duyệt, Submit/Cancel/Amend trên chứng từ, sổ cái append-only, audit đầy đủ, và policy môi trường quyết định code do agent viết được chạy ở tier nào. |

**Astra CMS đang xây dựng hướng tới Software After Software.** Những phần đã chạy được nằm ở [Trạng thái dự án](../README.vi.md#trạng-thái-dự-án); vòng lặp do agent dẫn dắt từ đầu đến cuối nằm trong [Lộ trình](roadmap.vi.md).

---

## Vì sao có Astra

ERPNext cho thấy một nền tảng mở có thể chạy nội dung, thương mại, kế toán, kho, sản xuất, nhân sự và dự án của cả một công ty, và team nhỏ có thể tùy biến mà không cần fork. Lý do nằm ở ý tưởng lõi của Frappe chứ không ở một module cụ thể nào: **ứng dụng là metadata**. Một DocType định nghĩa field, validation, quyền, form, list, API và workflow của một chứng từ dưới dạng dữ liệu, và mọi thứ còn lại (REST, UI, báo cáo, in ấn, thông báo) được sinh ra từ đó.

Astra lấy ý tưởng đó và xây lại cho bốn ràng buộc mà Frappe chưa từng được thiết kế để giải quyết:

1. **Thông lượng và độ trễ ở quy mô cụm.** Java 25 virtual thread, Generational ZGC, wiring lúc build của Quarkus, cô lập plugin trong tiến trình. Mật độ tenant cao trên mỗi pod thay vì mỗi site một tiến trình. Đây là mục tiêu, cần benchmark để chứng minh.
2. **Thay đổi mỗi ngày mà không phá vỡ hôm qua.** DocType zero-DDL (tùy biến form không bao giờ khóa bảng), các phiên bản app chạy song song, ghim phiên bản theo tenant, canary rollout kèm auto-rollback, SPI có phiên bản với chính sách deprecation thành văn, và tùy biến của tenant được lưu dưới dạng overlay, giữ nguyên qua mọi lần nâng cấp.
3. **Agent vừa là tác giả vừa là người dùng.** Agent xây app trên các extension point có kiểu, với sandbox và bộ test kit; agent sử dụng nền tảng qua bề mặt MCP tool sinh ra từ chính các DocType đó, dưới cùng cơ chế quyền và audit.
4. **Tuân thủ là thuộc tính của metadata.** Mỗi field của DocType mang phân loại dữ liệu, thời hạn lưu giữ, cơ sở pháp lý và nơi lưu trữ dữ liệu (residency). Hồ sơ hoạt động xử lý dữ liệu, yêu cầu của chủ thể dữ liệu, lịch lưu giữ, audit trail và rà soát quyền truy cập đều được sinh ra từ metadata đó, nên đơn vị vận hành có thể đạt mức sẵn sàng SOC 2 Type II, ISO 27001 và GDPR mà không phải làm lại mô hình dữ liệu về sau.

Một ứng dụng Astra gồm một kernel cộng với một tập plugin ("app") được khai báo, có các DocType ghép lại thành một hệ thống. `astra build` biến khai báo đó thành một image bất biến. Astra CMS là app đầu tiên. Astra ERP (kế toán, kho, bán hàng, mua hàng, sản xuất, nhân sự, dự án, CRM) là app thứ hai, xây trên cùng nền tảng theo cách ERPNext được xây trên Frappe, và giữa hai bên không có code dùng chung.

---

## Tham chiếu thiết kế

| Nền tảng | Họ làm gì | Astra mượn gì |
| --- | --- | --- |
| **Frappe / ERPNext** | DocType metadata điều khiển schema, form, API, quyền, workflow. App là đơn vị cài đặt được, có hook. Custom Field và Property Setter cho phép một site tùy biến DocType lõi mà không fork, và giữ nguyên qua nâng cấp. Chứng từ submittable (nháp → đã ghi sổ → hủy; amend tạo bản sửa đổi mới) mang lại tính bất biến cấp kế toán. Bench chạy nhiều site. | Mô hình DocType, mô hình app-là-plugin, tùy-biến-là-overlay, vòng đời submittable và kỷ luật "mọi thứ sinh từ metadata". Xây lại bằng Java với lưu trữ zero-DDL, rollout trên cụm và các tầng cô lập mà Frappe không có. |
| **Linux kernel** | Không bao giờ phá vỡ userspace. | `astra-spi` là userspace ABI. |
| **Kubernetes** | API alpha → beta → GA; API GA đã deprecate vẫn hoạt động 12 tháng hoặc 3 release; rolling update dưới PodDisruptionBudget. | Các mức trưởng thành của SPI, cùng cửa sổ deprecation, nâng cấp kernel kiểu rolling có drain các giao dịch toàn cục. |
| **Stripe** | Phiên bản API theo ngày, ghim theo từng tài khoản. | Phiên bản app và phiên bản public API ghim theo tenant. |
| **Erlang / OTP** | Code cũ và mới cùng tồn tại; lời gọi đang chạy hoàn tất trên code cũ. | Phiên bản plugin chạy song song, drain trước khi giải phóng. |
| **Shopify Functions** | Logic của merchant chạy dưới dạng Wasm với giới hạn lệnh xác định cho mỗi lần chạy. | Wasm sandbox Tier 2 với ngân sách tài nguyên và metric theo từng lần gọi. |
| **Cloudflare Workers** | Isolate trong tiến trình thay vì container. | Cô lập plugin trong tiến trình thay vì mỗi tùy biến một microservice. |
| **Envoy / Proxy-Wasm** | Control plane phân phối Wasm filter tới mọi proxy. | Control plane của plugin đưa cùng một phiên bản tới mọi pod, kể cả pod tham gia muộn. |
| **VS Code** | Extension chạy trong host riêng trên API ổn định, có kiểu. | Extension point có kiểu và cô lập, để nhiều app cùng chạy mà không làm hỏng nhau. |
| **Google SRE / Netflix** | Canary, error budget, rollback tự động. | Các bước rollout có health gate, auto-rollback, DORA metric theo từng plugin. |
| **Alibaba → Apache Seata** | Điều phối giao dịch phân tán (chế độ AT và TCC). | AT trên PostgreSQL, TCC trên Redis Cluster, smart bypass khi không cần giao dịch. |
| **Model Context Protocol (Linux Foundation / AAIF)** | Chuẩn mở để đưa tool cho AI agent. | DocType và extension point được chiếu (projection) thành MCP tool dưới cùng cơ chế quyền. |
