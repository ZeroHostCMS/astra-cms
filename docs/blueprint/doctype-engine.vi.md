# DocType engine

> **Thiết kế mục tiêu.** Trang này mô tả hướng đi của Astra CMS. Code mẫu ở đây có thể chưa compile được. Những gì đã chạy nằm ở [Những gì đang chạy](../what-runs-today.vi.md); các trang thiết kế khác nằm trong [mục lục blueprint](../../README.vi.md).

DocType engine là phần lõi của Astra. Một **DocType** là một bản ghi metadata mô tả đầy đủ một loại bản ghi nghiệp vụ. Mọi thứ người dùng hay agent chạm vào đều là DocType: bài viết blog, khách hàng, hoá đơn bán hàng, bút toán sổ kho, định nghĩa workflow, thậm chí chính DocType.

## 1. DocType khai báo gì

```yaml
# apps/astra-erp/accounts/doctypes/sales-invoice.doctype.yaml
name: Sales Invoice
module: accounts
kind: transaction                 # master | transaction | child | setup | ledger | virtual
storage: jsonb                    # jsonb (default) | ledger (append-only relational) | virtual (adapter)
submittable: true                 # draft(0) -> submitted(1) -> cancelled(2); amend creates INV-0001-1
naming: { series: "ACC-SINV-.YYYY.-.#####" }
track-changes: true               # version history on every save
track-views: false

compliance:                       # doc-level; inherited by fields unless overridden
  classification: confidential    # public | internal | confidential | restricted
  legal-basis: contract           # GDPR Art. 6: consent | contract | legal-obligation | legitimate-interest | ...
  retention: { period: 10y, from: fiscal-year-end, reason: "tax law", then: archive }
  residency: tenant-region        # data stays in the tenant's pinned region
  controller: tenant              # tenant is controller; operator is processor

fields:
  - { name: customer,        type: Link,     options: Customer, required: true, in-list: true }
  - { name: posting_date,    type: Date,     required: true, default: today }
  - { name: currency,        type: Link,     options: Currency, fetch-from: customer.default_currency }
  - { name: items,           type: Table,    options: Sales Invoice Item }
  - { name: taxes,           type: Table,    options: Sales Taxes and Charges }
  - { name: grand_total,     type: Currency, read-only: true, in-list: true, projected: true }
  - { name: outstanding,     type: Currency, read-only: true, projected: true, allow-on-submit: true }
  - { name: status,          type: Select,   options: [Draft, Unpaid, Paid, Overdue, Cancelled], projected: true }
  - { name: customer_tax_id, type: Data,     pii: true, encrypt: field, mask: "***last4", dsar: export }
  - { name: remarks,         type: Text,     pii: possible, dsar: redact }

indexes:
  - { fields: [customer, posting_date] }       # built on projected columns, created online

permissions:
  - { role: Accounts User,    read: true, write: true, create: true, submit: true, cancel: false, amend: true }
  - { role: Accounts Manager, read: true, write: true, create: true, submit: true, cancel: true,  amend: true, perm-level: 1 }
  - { role: Sales User,       read: true, if: "owner == user OR customer IN user.customers" }   # row-level

lifecycle:                       # server-side hooks, implemented in the app (Tier 0/1) or as Wasm scripts (Tier 2)
  validate:   accounts.sales_invoice.validate
  on_submit:  accounts.sales_invoice.post_gl_and_stock     # @AstraGlobalTransactional
  on_cancel:  accounts.sales_invoice.reverse_gl_and_stock

workflow: Sales Invoice Approval  # optional state machine with roles and transitions

api:
  rest: true                      # /api/doc/Sales Invoice   (list, get, create, update, submit, cancel, amend)
  graphql: true
  mcp: { tools: [search, get, create, submit], scope: role }
  version: "2026-03-01"           # date-versioned contract, served side by side with older ones
```

Đã chạy hôm nay, ngoài ví dụ trên: kiểu trường `CurrencyCode`, các thuộc tính `translatable` (mỗi ngôn ngữ một văn bản), `currency` và `currency-field` (số tiền thuộc tiền tệ nào), và khối `translations` chứa nhãn theo ngôn ngữ. Xem [Ngôn ngữ, múi giờ và tiền tệ](../internationalisation.vi.md).

Bảng con cũng đã chạy. DocType của các dòng khai `kind: child` và chỉ gồm các trường; tài liệu trỏ tới nó bằng một trường `Table`:

```yaml
name: OrderLine
kind: child
fields:
  - { name: item,   type: Link,     options: Item, required: true }
  - { name: qty,    type: Float,    required: true }
  - { name: price,  type: Currency, currency-field: currency }   # trường của dòng, nếu không có thì của tài liệu
  - { name: amount, type: Currency, currency-field: currency, read-only: true }
```

Mỗi lần ghi thay toàn bộ danh sách; gửi `version` đã đọc trong `If-Match` thì lần ghi bị từ chối nếu có người vừa lưu trước đó. Kernel cấp cho mỗi dòng một `row_id`; dòng gửi lại kèm mã này giữ nguyên các ô chỉ đọc. DocType con không có tài liệu, quyền hay cách đặt tên riêng, và không chứa trường `Table`, `Attach`, `projected` hay `translatable`. Hook đọc các dòng bằng `Document.rows("lines")`.

Giá trị của trường `Check`, `Int` và `Float` hôm nay được kiểm tra ở mọi lần ghi, kể cả trong các dòng, trong trường do overlay thêm, và giá trị do hook hay tác vụ nền đặt:

| Kiểu | Chấp nhận | Từ chối, ví dụ |
| --- | --- | --- |
| `Check` | `true` hoặc `false` | `"yes"`, `"true"`, `1` |
| `Int` | Số nguyên JSON vừa 64 bit. `3.0` và `1e3` được chấp nhận và lưu thành `3` và `1000`. | `3.5`, `"3"` |
| `Float` | Số JSON, hoặc số thập phân viết dạng văn bản như `"0.12345678901234567890"`, tối đa 14 chữ số trước dấu thập phân và 100 chữ số sau | `"abc"`, `"1,5"`, `"NaN"`, `1e14` |

Trường để trống (`null` hoặc văn bản trắng) được chấp nhận, trừ khi trường là `required`. `Float` được lưu đúng như đã gửi; hãy gửi dạng văn bản khi số có nhiều chữ số hơn mức số JSON giữ được (khoảng 15). Giá trị mặc định mà chính trường đó từ chối sẽ làm server không khởi động nếu nằm trong DocType của app, và bị trả về 422 nếu nằm trong overlay. Nếu overlay đã lưu một giá trị mặc định như vậy từ trước khi có kiểm tra thì chỉ giá trị mặc định đó bị bỏ qua, kèm cảnh báo trong log: trường do overlay thêm khi đó không có giá trị mặc định, còn trường bị overlay sửa giữ giá trị mặc định của app. Phần còn lại của overlay vẫn có hiệu lực. Giá trị sai đã lưu từ trước khi có kiểm tra vẫn đọc được, và tài liệu vẫn sửa, duyệt, hủy và sửa đổi được; chỉ giá trị mới hoặc bị thay đổi mới phải đúng. Bộ lọc danh sách có giá trị sai kiểu trả về 422, nhưng với `Check` cũng nhận `yes`, `no`, `1` hoặc `0`. Bộ lọc cũng tìm được các cách viết này nếu chúng đã được lưu từ trước khi có kiểm tra: `gift=yes` tìm cả `true` lẫn giá trị cũ `"yes"`, `gift=true` chỉ tìm `true`, còn `boxes=3` tìm cả giá trị cũ `3.0`. Các giá trị sai cũ khác, chẳng hạn `"maybe"` trong trường `Check`, không tìm được bằng bộ lọc. Văn bản có ký tự U+0000 bị từ chối ở mọi trường, kể cả bên trong giá trị `JSON`, vì PostgreSQL không lưu được.

Quy tắc quyền hôm nay cũng giới hạn được việc đọc trong các tài liệu của chính người dùng. `read` là `true`, `false`, `own` hoặc `tools`; server không khởi động nếu gặp giá trị khác:

```yaml
permissions:
  - { role: cashier, read: own, create: true, write: true }   # chỉ tài liệu do người này tạo
  - { role: manager, read: true }                             # mọi tài liệu
```

Các quy tắc cộng dồn, nên người có cả hai vai trò đọc được tất cả. Nếu chỉ có `own`, danh sách và tìm kiếm qua MCP chỉ gồm tài liệu của người đó; đọc, sửa, duyệt, hủy hoặc sửa đổi tài liệu của người khác đều trả về 404, giống hệt một tên không tồn tại. Những gì không lọc được theo chủ sở hữu cần `read: true`: bản sao, sổ cái, và các DocType mà tool MCP của app khai trong `reads()`. Với `read: tools`, vai trò không tự đọc được tài liệu nào qua REST hay MCP, nhưng tool MCP của app khai DocType đó trong `reads()` được dùng mọi tài liệu để tính toán cho vai trò này; tool chịu trách nhiệm về những gì nó trả lời. Trong `GET /api/iam/me`, `read` là false với `tools`, và là true với `own`, còn `readScope` cho biết `all`, `own` hoặc `none`. Hook và tác vụ nền không bị giới hạn. Bốn phép kiểm tra vẫn cho biết một tài liệu mà người dùng không đọc được có tồn tại: tạo tài liệu với tên đã có, tạo tài liệu với `Idempotency-Key` đã dùng, `Link` tới một tên (được nhận khi tên đó tồn tại), và sửa đổi một tài liệu mà người khác đã sửa đổi.

## 2. Chiến lược lưu trữ: zero-DDL mặc định, ledger ở nơi cần thiết

Frappe tạo một bảng cho mỗi DocType và chạy DDL khi bạn thêm Custom Field. Astra không bao giờ chạy DDL cho một thay đổi form trong production, nhưng vẫn cung cấp lưu trữ cấp kế toán ở những chỗ ERP cần.

| `storage` | Dùng cho | Cách hoạt động | DDL trong production |
| --- | --- | --- | --- |
| `jsonb` (mặc định) | Master, chứng từ giao dịch, cấu hình, nội dung | Metadata lõi (`id`, `tenant_id`, `doctype`, `docstatus`, `owner`, timestamp, `version`) nằm ở các cột quan hệ có index; field nằm trong `JSONB`. Field đánh dấu `projected: true` được tạo **expression index** partial trên `astra_ext.astra_field(data, 'field')`, một accessor LEAKPROOF (dưới row-level security, PostgreSQL không bao giờ dùng index trên `data->>'field'`), kết thúc bằng `modified_at DESC`, tạo `CONCURRENTLY`; truy vấn sinh ra dùng đúng biểu thức đó nên planner chọn được index. Để lọc khoảng (`field__gt`, `__lt`, ...), field có thể đặt `projected: materialised`: một cột kiểu thật (Currency thành bigint phần vạn) thêm dưới dạng thay đổi chỉ metadata, giữ đồng bộ bằng trigger, backfill theo lô ở nền, rồi index `CONCURRENTLY`. DocType giao dịch khối lượng lớn có thể bật `partition: month`. **Không** dùng stored generated column trên bảng đã có dữ liệu vì PostgreSQL phải rewrite cả bảng để thêm chúng. | Không bao giờ cho field. Expression index online, additive và đảo ngược được (`DROP INDEX CONCURRENTLY`); materialised projection online nhưng cần thời gian backfill |
| `ledger` | Bút toán sổ cái, bút toán sổ kho, bút toán lương, audit trail | Bảng quan hệ append-only, phân vùng, cột cố định. Dòng không bao giờ bị update; sửa sai bằng bút toán đảo. Chỉ app sở hữu được ghi, và chỉ bên trong `@AstraGlobalTransactional`. Phân vùng theo kỳ để khóa sổ và lưu trữ. | Schema do app sở hữu, tiến hóa bằng expand/contract |
| `virtual` | Hệ thống bên ngoài | Một `DocTypeAdapter` ánh xạ DocType lên ERP, CRM hoặc database legacy. Cùng API, quyền và tool. | n/a |

**Hiệu năng đã đo.** Cách lưu trữ này được đo trên 5 triệu đơn hàng, với row-level security bật như môi trường production, và so sánh với một bảng quan hệ chứa cùng dữ liệu. Sau các thay đổi kernel rút ra từ phép đo, truy vấn đọc trên JSONB chậm hơn bảng quan hệ dưới 0,1 ms mỗi truy vấn và dưới 8 % thông lượng. Trên một máy chủ, toàn bộ hệ thống gồm kernel, xác thực và cơ sở dữ liệu xử lý 400 đơn hàng mỗi giây, khoảng gấp đôi giờ cao điểm của 2 triệu đơn mỗi ngày. Đổi lại, JSONB cần thêm khoảng 70 % dung lượng, và báo cáo tổng hợp nên chạy trên bản sao đọc. Partition theo tháng làm giảm thông lượng giao dịch, nên chỉ đáng bật khi cần quản lý vòng đời dữ liệu. Phương pháp, số liệu đầy đủ và bộ công cụ để đo lại trên hạ tầng của bạn nằm trong [Benchmark DocType JSONB](../benchmark-doctype-jsonb-the-right-way.md).

**Ngân sách projection.** Linh hoạt không được phép trả giá bằng hiệu năng. Mỗi DocType có quota projection và index (mặc định 8 projection, 12 index), mỗi tenant có quota projection qua overlay, và materialised projection trên DocType vượt ngưỡng số dòng cần qua bước phê duyệt. Yêu cầu vượt quota bị từ chối ngay ở bước kiểm tra metadata, trước khi chạm tới database production.

**DocType "nóng".** `UPDATE` trong PostgreSQL ghi lại toàn bộ dòng, nên một DocType có vài field thay đổi nhiều lần mỗi ngày (tồn kho, công nợ, bộ đếm, trạng thái đổi liên tục) sẽ bị phình và làm vacuum quá tải nếu mọi field đều nằm trong JSONB. Quy tắc cho các DocType này: giữ tài liệu nhỏ, dưới khoảng 2 KB, để update không phải ghi lại TOAST; không index field thay đổi nhanh nếu có thể, để update vẫn là heap-only (HOT), và đặt `fillfactor` dưới 100; đặt bộ đếm và số dư ở storage `ledger` hoặc Redis; tách field trạng thái nóng thành một DocType phụ hẹp khi mức thay đổi quá cao. Cột `projected: materialised` hiện tại là bản sao có kiểu, đồng bộ từ JSONB để phục vụ lọc khoảng, nên không làm update rẻ hơn. Với những DocType thay đổi nhiều nhất, `ledger` hoặc một bảng quan hệ phù hợp hơn `jsonb`.

## 3. Vòng đời chứng từ, phiên bản và amend

* **DocType submittable** mang `docstatus`: nháp, đã ghi sổ, đã hủy. Chứng từ đã ghi sổ là bất biến, trừ các field đánh dấu `allow-on-submit`. Hủy sẽ đảo các bút toán; **amend** tạo một bản sửa mới (`INV-0001-1`) liên kết với bản gốc. Đó là lý do hoá đơn được xử lý như một chứng từ tài chính chứ không phải một mục nội dung.
* **Track changes** lưu diff cho mỗi lần save; **phiên bản** truy vấn được.
* **Link** được kiểm tra khi ghi và bảo vệ toàn vẹn tham chiếu trên cả JSONB lẫn ledger storage; `fetch-from` sao chép giá trị denormalised tại thời điểm ghi, đúng như chứng từ ERP cần.
* **Child table** là các sub-document có thứ tự, lưu inline (JSONB) hoặc dạng projection (ledger) theo chiến lược của bản ghi cha.
* **Naming series** an toàn trên cụm: mặc định không hở số (dòng đếm bị khoá tới khi chứng từ commit, như chứng từ tài chính cần), hoặc `gapless: false` cho chứng từ khối lượng lớn, mỗi instance lấy số từ một khối đã dự trữ, nhanh hơn khoảng 20 lần khi nhiều người ghi đồng thời.

**Tạo và duyệt trong một yêu cầu, gửi lại an toàn.** Phần này đã chạy hôm nay:

```bash
curl -X POST "$BASE/api/doc/Attendance?submit=true" -H "Idempotency-Key: 0194f1c2-7a30-7c11-9d55-3f0e8a6b2c44" ...
```

`?submit=true` tạo và duyệt trong một transaction, với đúng các hook và phép kiểm tra quyền của hai yêu cầu riêng. Nếu một bước lỗi, không có gì được lưu. DocType có `transaction: global` từ chối tham số này với mã `doc.submit.global-transaction`; hãy duyệt chúng bằng yêu cầu thứ hai.

`Idempotency-Key` dùng được có hoặc không có `submit=true`, chỉ khi tạo, với mọi DocType. Client chọn một khóa mới cho mỗi tài liệu và gửi lại đúng yêu cầu đó với đúng khóa đó cho tới khi nhận được câu trả lời:

| Trả lời | Ý nghĩa |
| --- | --- |
| 201 | Yêu cầu này đã tạo tài liệu. |
| 200 kèm `Idempotent-Replay: true` | Một yêu cầu trước đã tạo tài liệu. Body là tài liệu ở trạng thái hiện tại, kể cả khi nó đã bị hủy sau đó. Không hook nào chạy. |
| 409 `doc.idempotency.conflict` | Khóa đã dùng cho một yêu cầu khác: khác body, khác `submit` hoặc khác `Content-Language`. Thứ tự trường và cách viết số (`5`, `5.0`) không tính. |
| 404 `doc.not-found`, nêu tên khóa | Khóa đã dùng cho một tài liệu mà người dùng này không được đọc. |
| 403 `permission.read` | Người không được đọc DocType thì không gửi khóa được, dù khóa đã dùng hay chưa. |
| 503 `doc.idempotency.busy` kèm `Retry-After` | Một yêu cầu trước với khóa này vẫn đang chạy. Hãy gửi lại đúng yêu cầu đó. |
| 503 với mã khác, kèm `Retry-After` | Một hook gặp dữ liệu đang thay đổi đúng lúc đó (`RetryLaterException`). Chưa có gì được lưu. Hãy gửi lại đúng yêu cầu đó. |
| 422 `doc.idempotency.key-invalid`, `doc.idempotency.key-repeated` | Khóa gồm 1 đến 200 ký tự ASCII nhìn thấy được, không có khoảng trắng hay dấu phẩy, và mỗi yêu cầu chỉ có một khóa. |

Yêu cầu gửi lại trong lúc yêu cầu đầu còn chạy sẽ chờ yêu cầu đó, tối đa khoảng mười giây. Yêu cầu bị lỗi không giữ khóa. Khóa thuộc về một tenant và một DocType, và bị xóa sau 90 ngày; sau đó cùng yêu cầu ấy tạo tài liệu mới, trừ khi DocType đặt tên theo một trường mà giá trị đã có.

Hook không được chạy cùng lúc với một hook khác trên cùng tài liệu thì gọi `DocumentService.lock(doctype, name, SHARED | EXCLUSIVE)`; khóa này giữ tới khi transaction kết thúc. Ở nơi mà nhiều transaction giữ khóa `SHARED` nối tiếp nhau có thể bắt một khóa `EXCLUSIVE` chờ mãi, mọi bên gọi `takeTurn` trước; lượt được cấp theo đúng thứ tự yêu cầu.

## 4. Tùy biến dạng overlay, sống qua nâng cấp

Tenant tùy biến DocType của một app mà không cần fork, và tùy biến đó **sống qua mọi lần nâng cấp app**:

```yaml
# tenants/acme-vn/overlays/sales-invoice.overlay.yaml
doctype: Sales Invoice
app-version: ">=1.2"                       # overlay applies across upgrades within this range
add-fields:
  - { name: e_invoice_code, type: Data, label: "Mã hoá đơn điện tử", insert-after: posting_date, projected: true }
set-properties:
  - { field: remarks, required: true }
  - { field: posting_date, read-only-on-submit: true }
add-permissions:
  - { role: Tax Officer, read: true }
scripts:
  validate: com.acme.e-invoice-check        # Tier 2 Wasm server script, sandboxed
client:
  form: acme-vn/sales-invoice.form.js       # sandboxed client script for Desk
```

Overlay là dữ liệu, có phiên bản, được ghim theo tenant và áp dụng lúc nạp metadata. Một bản nâng cấp app gỡ bỏ field mà overlay đang phụ thuộc sẽ bị **conformance check** phát hiện trước khi rollout.

## 5. Mọi thứ sinh ra từ metadata

| Bề mặt được sinh ra | Từ |
| --- | --- |
| REST `/api/doc/<DocType>` (list, get, create, update, submit, cancel, amend, bulk) | DocType + quyền, phiên bản theo ngày |
| GraphQL type, query, mutation | DocType + link |
| MCP tool (`doc.search`, `doc.get`, `doc.create`, `doc.submit`, tool của app) | `api.mcp` của DocType + phạm vi role |
| Desk UI: form, list, kanban, calendar, tree, report builder, dashboard, workspace | Field của DocType, `in-list`, link, child table |
| Print format và PDF | DocType + template |
| Notification, email, webhook | Event của DocType |
| Search và vector index | Field đánh dấu searchable; embedding pgvector |
| OpenAPI, JSON Schema, client type cho TypeScript và Java | DocType |

## 6. Báo cáo và script

* **Report Builder** (bộ lọc đã lưu, group-by, biểu đồ) chạy trên projection.
* **Query report** là SQL có tham số trên projection và ledger, được review và quản lý phiên bản như code.
* **Script report** và **server script** chạy dưới dạng Wasm Tier 2 có ngân sách, hoặc Java Tier 1 cho app tin cậy. Đây là ý tưởng Server Script của Frappe, nhưng với sandbox thật thay vì một interpreter bị giới hạn.
