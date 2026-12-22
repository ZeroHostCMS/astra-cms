<div align="center">

<img src="docs/brand/astra-cms-banner.svg" width="820" alt="Astra CMS, CMS agent-native: phần mềm tiến hóa nhờ AI agent, kiểm thử liên tục và thay đổi do con người phê duyệt">

<p><a href="README.md">English</a> · <b>Tiếng Việt</b></p>

[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)
[![Status](https://img.shields.io/badge/Status-Demo%20ch%E1%BA%A1y%20%C4%91%C6%B0%E1%BB%A3c%20%C2%B7%20ch%C6%B0a%20ph%C3%A1t%20h%C3%A0nh-yellow.svg)](#trạng-thái-dự-án)
[![Java 25](https://img.shields.io/badge/Java-25-2c2f3a.svg)](https://openjdk.org/projects/jdk/25/)
[![Quarkus 3.39](https://img.shields.io/badge/Quarkus-3.39-4695EB.svg)](https://quarkus.io/)
[![MCP server](https://img.shields.io/badge/MCP-server%20c%C3%B3%20s%E1%BA%B5n-e09a1a.svg)](docs/articles/15-mcp.vi.md)
[![PRs welcome](https://img.shields.io/badge/PRs-welcome-brightgreen.svg)](CONTRIBUTING.md)

[Bắt đầu nhanh](#bắt-đầu-nhanh) · [Video demo](#video-demo) · [Tài liệu](#tài-liệu) · [Lộ trình](#lộ-trình) · [Đóng góp](#đóng-góp)

</div>

---

## Astra CMS là gì?

Astra CMS là một CMS mã nguồn mở được xây để **AI agent có thể thay đổi nó một cách an toàn**. Agent đọc nghiệp vụ qua Model Context Protocol (MCP) với đúng quyền của người mà nó làm việc thay. Agent đề xuất thay đổi dưới dạng một đơn vị nhỏ, kiểm thử được: một kiểu nội dung trong một file YAML, một quy tắc nghiệp vụ, hoặc một plugin WebAssembly. Test và sandbox cho kết quả pass hoặc fail. Con người phê duyệt bản phát hành. Phiên bản mới lên một pod trước và tự rollback nếu chạy sai.

Chúng tôi gọi mục tiêu này là **Software After Software**: rút ngắn hành trình từ một ý tưởng đến một tính năng sẵn sàng cho production từ vài tháng xuống vài ngày, trong khi con người vẫn nắm quyền với các quyết định quan trọng.

```mermaid
flowchart LR
    A["Agent đọc nghiệp vụ<br/>qua MCP"] --> B["Agent đề xuất thay đổi<br/>kiểu nội dung · luật · plugin Wasm"]
    B --> C["Test và sandbox<br/>pass hoặc fail"]
    C --> D{"Con người<br/>phê duyệt"}
    D -- duyệt --> E["Canary trên một pod"]
    D -- từ chối --> B
    E -- ổn định --> F["Chạy thật cho tenant"]
    E -- lỗi --> G["Tự rollback"]
```

Bên dưới CMS là **Astra**, một nền tảng metadata-driven, plugin-first trên Java 25 và Quarkus, lấy cảm hứng từ Frappe và viết lại từ đầu. Cùng nền tảng đó chạy các app khác trong repository này (vận hành chuyển phát, nhân sự và tính lương, điều phối xe).

## Một thay đổi được phát hành ra sao

Mỗi bước của vòng lặp ứng với một phần của nền tảng. Cột trạng thái cho biết phần đó đã chạy đến đâu trong repository này.

| Bước | Điều gì làm được việc đó | Hôm nay |
| --- | --- | :---: |
| **Agent hiểu nghiệp vụ** | MCP server có sẵn đưa ra chứng từ và tool của app theo token, tenant và quyền của người gọi. Trường đánh dấu `pii` được che. | ● |
| **Agent tạo năng lực mới** | Một tính năng là metadata: DocType là một file YAML, một quy tắc là một class hook hoặc một bộ luật Drools, một script là một hàm Wasm. Mỗi việc đủ hẹp để agent làm trọn. | ● |
| **Kiểm thử liên tục** | Test tích hợp chạy với PostgreSQL thật. Code do agent viết chạy trong sandbox WebAssembly Tier 2 có giới hạn bộ nhớ và thời gian. Bộ test kit cho plugin với assertion hợp đồng và ngân sách nằm trong lộ trình. | ◐ |
| **Con người phê duyệt** | Mọi bản phát hành đi chung một đường. Role `release-bot`, dành cho token của agent, được đề xuất bản phát hành nhưng không được duyệt. Chỉ admin của tenant mới duyệt. | ● |
| **Phát hành không phá vỡ** | Canary theo pod kèm tự rollback, ghim phiên bản theo tenant, và overlay của tenant sống sót qua các lần nâng cấp. Chữ ký artifact và các phiên bản app chạy song song nằm trong lộ trình. | ◐ |
| **Mọi thứ đều truy được** | Submit, cancel và amend trên chứng từ, cùng sổ cái append-only. Audit hash-chain chống giả mạo nằm trong lộ trình. | ◐ |

<sub>● chạy trong demo &nbsp;·&nbsp; ◐ chạy một phần &nbsp;·&nbsp; ○ lộ trình &nbsp;·&nbsp; chi tiết ở <a href="#trạng-thái-dự-án">Trạng thái dự án</a></sub>

## Video demo

Quay từ bản demo đang chạy: màn hình và output terminal thật, không phải mock-up.

<a target="_blank" rel="noopener noreferrer" href="https://media.zerohostcms.com/astra-cms/astra-intro.mp4" title="Xem video: Astra trong 5 phút">
  <img src="docs/astra-intro-poster.jpg" width="820" alt="Xem video: Astra trong 5 phút (phụ đề tiếng Việt)">
</a>

<table>
<tr>
<td width="33%"><a href="https://media.zerohostcms.com/astra-cms/astra-video-15-mcp-vi.mp4"><img src="docs/video-thumbs/video-15.jpg" alt="Xem video 15 · MCP: AI agent dùng Astra với quyền của người dùng"></a></td>
<td width="33%"><a href="https://media.zerohostcms.com/astra-cms/astra-video-22d-live-vi.mp4"><img src="docs/video-thumbs/video-22d-live.jpg" alt="Xem video 22d · Giá riêng từng khách, đổi trong ngày"></a></td>
<td width="33%"><a href="https://media.zerohostcms.com/astra-cms/astra-video-2-doctype-vi.mp4"><img src="docs/video-thumbs/video-02.jpg" alt="Xem video 2 · DocType: từ một file YAML thành API, UI và index"></a></td>
</tr>
<tr>
<td valign="top"><b>Agent dùng app.</b> Claude gọi tool qua MCP: PII được che và agent chỉ làm được những gì người dùng của nó làm được. <a href="docs/articles/15-mcp.vi.md">Bài viết</a></td>
<td valign="top"><b>Agent thay đổi app.</b> Claude Code viết một plugin giá bằng Wasm và không tự duyệt được (403). Phiên bản lỗi tự rollback. <a href="docs/articles/22-plugin-tiers.vi.md">Bài viết</a></td>
<td valign="top"><b>Một file YAML.</b> Một DocType sinh ra form, REST API, validation và index, không cần <code>ALTER TABLE</code>. <a href="docs/articles/02-doctype.vi.md">Bài viết</a></td>
</tr>
</table>

Toàn bộ loạt video kèm bài viết chuyên sâu: **[docs/demo-videos.vi.md](docs/demo-videos.vi.md)**.

## Bắt đầu nhanh

Yêu cầu: JDK 25 và Docker. Bản demo Kubernetes trên máy cần thêm `kubectl` và `k3d`. Đã kèm sẵn Maven wrapper.

```bash
git clone https://github.com/ZeroHostCMS/astra-cms.git && cd astra-cms

# Chạy test (Dev Services tự khởi động PostgreSQL, Redis và Seata trong Docker)
./mvnw test

# Cách A: dev trên máy với live reload (PostgreSQL, Redis và Keycloak qua Docker Compose)
make infra-up && make dev

# Cách B: Kubernetes trên máy (k3d: hai kernel pod, PostgreSQL, Redis, Keycloak, Seata, worker CDC Rust)
make k3d-up          # API ở http://localhost:8080/api
make demo-seed       # dữ liệu demo cho hai tenant, nạp qua REST API
open http://localhost:8080/desk/
```

Kết nối một agent:

```bash
scripts/mcp-claude.sh tuan saigon-express   # đăng ký MCP server của Astra với Claude Code
```

Mọi lệnh demo và danh sách cơ chế mà demo kiểm chứng, kèm vị trí code hiện thực từng cơ chế: [docs/what-runs-today.vi.md](docs/what-runs-today.vi.md).

## Trạng thái dự án

Astra CMS **chưa phát hành chính thức**. Chưa có bản release đánh số và public API còn có thể thay đổi.

**Đã chạy được:** đa tenant bằng row-level security của PostgreSQL (kernel từ chối khởi động nếu kết nối bằng superuser), kho DocType JSONB zero-DDL kèm REST API và Desk UI sinh tự động, vòng đời submit/cancel/amend, sổ cái append-only, overlay theo tenant, sandbox WebAssembly, MCP server, plugin JVM riêng với canary rollout và tự rollback, luật giá là dữ liệu, worker CDC bằng Rust, giao dịch Seata AT/TCC, đăng nhập Keycloak với SAML SSO và SCIM, và bản triển khai k3d hai kernel pod.

**Chưa có:** bản thân app nội dung mới là một lát cắt mỏng (một DocType `Article`); phần lớn bản demo đang chạy là nền tảng và app chuyển phát xây trên đó. Các trang trong [docs/blueprint](docs/blueprint/README.vi.md) mô tả **kiến trúc mục tiêu và public API dự kiến**, code mẫu ở đó có thể chưa compile được. Số liệu hiệu năng ở đó là mục tiêu thiết kế; phần đã đo nằm trong [Benchmark DocType JSONB](docs/benchmark-doctype-jsonb-the-right-way.md) và [benchmark các tầng plugin](docs/benchmark.md).

**Thông báo clean-room.** Astra lấy cảm hứng từ kiến trúc của Frappe Framework (MIT) và ERPNext (GPL-3.0). Astra **không dùng chung code, schema hay asset** nào với hai dự án này. Các khái niệm như "DocType" chỉ được dùng như từ vựng chung; mọi phần hiện thực đều là bản gốc, viết bằng Java, theo giấy phép MIT.

## Kiến trúc

<a href="docs/architecture/astra-architecture.vi.html" title="Kiến trúc Astra CMS">
  <img src="docs/architecture/astra-architecture.vi.png" width="820" alt="Kiến trúc Astra CMS: Desk, app di động và AI agent gọi vào một server Quarkus (REST API, MCP server, định danh và SCIM trên kernel, các app nghiệp vụ, DocType engine, plugin host Wasm và giao dịch Seata), dữ liệu nằm ở PostgreSQL, cùng worker CDC Rust, Keycloak, Seata server và Redis">
</a>

Sơ đồ trên là phần đang chạy. Thiết kế dựa trên ba ý:

- **Ứng dụng là metadata.** Một DocType khai báo trường, validation, quyền, form, API và workflow dưới dạng dữ liệu. REST API, Desk UI và các MCP tool đều sinh ra từ đó, nên con người và agent nhìn thấy cùng một hệ thống.
- **Code càng ít được tin thì càng bị giới hạn chặt.** Plugin chạy ở ba tầng: biên dịch vào lõi, class loader JVM riêng, hoặc sandbox WebAssembly. Code do agent viết thuộc về sandbox.
- **Một đường phát hành duy nhất.** Luật, plugin và script đều đi qua đề xuất, phê duyệt, canary và rollback, nên việc kiểm soát không phụ thuộc vào ai hay cái gì đã viết thay đổi đó.

Thiết kế mục tiêu theo từng phần: [docs/blueprint](docs/blueprint/README.vi.md). Lý do đằng sau từng lựa chọn: [docs/explain.md](docs/explain.md).

## Đọc theo vai trò

| Bạn là | Astra CMS cho bạn gì | Bắt đầu từ |
| --- | --- | --- |
| **Người lập trình cùng AI agent** | Mỗi việc đủ nhỏ để agent làm trọn, vòng lặp pass/fail với database thật, và bề mặt MCP mang đúng quyền của người dùng. | [AGENTS.md](AGENTS.md) · [Bài về MCP](docs/articles/15-mcp.vi.md) · [Các tầng plugin](docs/articles/22-plugin-tiers.vi.md) |
| **Developer đang tìm CMS mới** | Một file YAML là có REST API, form, list, quyền và index. Không viết migration khi thêm trường. Hook nghiệp vụ là class Java bình thường. | [Bắt đầu nhanh](#bắt-đầu-nhanh) · [Bài về DocType](docs/articles/02-doctype.vi.md) · [Viết một app](docs/articles/09-developer.vi.md) |
| **Tech lead doanh nghiệp** | Đa tenant bằng row-level security, Keycloak với role theo tenant, sổ cái append-only, giao dịch phân tán, chạy trên Kubernetes. Mỗi giới hạn hiện tại đều được ghi ra. | [Những gì đang chạy](docs/what-runs-today.vi.md) · [Đa tenant](docs/articles/07-tenants.vi.md) · [Bảo mật fail-closed](docs/articles/08-failclosed.vi.md) |
| **Nhà nghiên cứu** | Các lựa chọn thiết kế có thể kiểm chứng: lưu trữ JSONB zero-DDL kèm index biểu thức, RLS fail-closed, đọc-sau-ghi bằng LSN, Wasm giới hạn theo thời gian. | [Lập luận thiết kế](docs/explain.md) · [Tham chiếu thiết kế](docs/vision.vi.md#tham-chiếu-thiết-kế) · [Benchmark](docs/benchmark-doctype-jsonb-the-right-way.md) |

## Tài liệu

| | |
| --- | --- |
| [Mục lục tài liệu](docs/README.vi.md) | Mọi thứ trong `docs/`, xếp theo mục đích |
| [Tầm nhìn](docs/vision.vi.md) | Software After Software, vì sao có Astra, tham chiếu thiết kế |
| [Những gì đang chạy](docs/what-runs-today.vi.md) | Lệnh, cơ chế và vị trí của từng cơ chế trong code |
| [Bài viết chuyên sâu](docs/articles/README.vi.md) | Mỗi video demo một bài, có code và hình minh hoạ |
| [Hướng dẫn các tầng plugin](docs/plugin-tiers.md) | Điểm bắt đầu khi làm việc với các tầng plugin, đường phát hành và luật giá |
| [Blueprint](docs/blueprint/README.vi.md) | Thiết kế mục tiêu: DocType engine, plugin, tương thích, tenancy, tuân thủ, AI |
| [Lộ trình](docs/roadmap.vi.md) | Các phase và việc tiếp theo |
| [Trang tài liệu](https://docfolk.sagozen.digital/astra-cms/en/overview) | Cùng nội dung dưới dạng một trang web dễ duyệt |

## Lộ trình

**Tiếp theo:** bộ test kit cho plugin để agent lặp theo, chữ ký và SBOM cho release, điều kiện quyền theo dòng, audit hash-chain, mã hoá trường, CDC streaming, và agent chạy ngay trong nền tảng với ngân sách và cổng phê duyệt. Sau đó là các app content, media và publishing tạo nên CMS đầy đủ, rồi Astra ERP trên cùng nền tảng.

Danh sách phase đầy đủ nằm ở [docs/roadmap.vi.md](docs/roadmap.vi.md).

## Đóng góp

Chúng tôi hoan nghênh đóng góp từ con người và từ agent làm việc thay cho con người. Hữu ích nhất lúc này là các use case thực tế chịu áp lực thay đổi liên tục, phản biện về thiết kế, và các bản sửa cho phần code đang chạy.

- Đọc [CONTRIBUTING.md](CONTRIBUTING.md) về cài đặt môi trường, test và quy tắc pull request.
- Coding agent nên bắt đầu từ [AGENTS.md](AGENTS.md).
- Không sao chép code, schema, fixture hay UI asset từ ERPNext hoặc bất kỳ dự án GPL nào.
- Mọi người tham gia tuân theo [Quy tắc ứng xử](CODE_OF_CONDUCT.md).

## Bảo mật

Không báo lỗ hổng bảo mật qua issue công khai. Làm theo [SECURITY.md](SECURITY.md).

## Giấy phép

Phát hành theo [MIT License](LICENSE).

## Ghi nhận

Astra CMS xây trên ý tưởng của [Frappe Framework](https://frappeframework.com/) và nhiều dự án khác được liệt kê ở [Tham chiếu thiết kế](docs/vision.vi.md#tham-chiếu-thiết-kế), cùng với [Quarkus](https://quarkus.io/), [PostgreSQL](https://www.postgresql.org/), [Chicory](https://github.com/dylibso/chicory), [Apache Seata](https://seata.apache.org/), [Keycloak](https://www.keycloak.org/) và [Model Context Protocol](https://modelcontextprotocol.io/).
