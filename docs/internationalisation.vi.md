# Ngôn ngữ, múi giờ và tiền tệ

<p><a href="internationalisation.md">English</a> · <b>Tiếng Việt</b></p>

Một bản triển khai phục vụ nhiều tenant nói ngôn ngữ khác nhau, ở múi giờ khác nhau và ghi sổ bằng tiền tệ khác nhau. Trang này mô tả phần đang chạy và các giới hạn của nó. Giao diện của chính Desk chưa được dịch.

## Thiết lập của tenant

Mỗi tenant có tối đa một chứng từ `TenantSettings`, do admin của tenant ghi. Khi chưa có, các giá trị mặc định dưới đây được dùng.

| Trường | Ý nghĩa | Mặc định |
| --- | --- | --- |
| `default_locale` | Ngôn ngữ trả lời khi người gọi không yêu cầu, và ngôn ngữ của các giá trị trong `data` | `en` |
| `locales` | Các ngôn ngữ tenant cung cấp, ví dụ `["vi", "en"]` | Các ngôn ngữ của nền tảng: `en` và `vi` |
| `time_zone` | Múi giờ IANA quyết định ngày nghiệp vụ của tenant | `astra.tenancy.default-time-zone` (`UTC`) |
| `base_currency` | Mã ISO 4217 của tiền tệ dùng để ghi sổ cái | `astra.tenancy.default-currency` (`VND`) |

```bash
curl -X POST "$BASE/api/doc/TenantSettings" -H "Authorization: Bearer $TOKEN" -H "X-Astra-Tenant: hanoi-express" \
  -H "Content-Type: application/json" \
  -d '{"default_locale":"vi","time_zone":"Asia/Ho_Chi_Minh","base_currency":"VND"}'
```

Hai thiết lập bị khóa khi đã có dữ liệu phụ thuộc vào chúng. `base_currency` không đổi được sau bút toán đầu tiên trong sổ cái hoặc sổ kho (`tenant.currency.in-use`), và `default_locale` không đổi được sau khi có chứng từ được dịch (`tenant.locale.in-use`).

## Ngôn ngữ

### Cách chọn ngôn ngữ

1. `Accept-Language`, so với các ngôn ngữ tenant cung cấp (`vi-VN` khớp `vi`).
2. `default_locale` của tenant.
3. Tiếng Anh, với yêu cầu không có tenant.

Header sai cú pháp được bỏ qua. Câu trả lời cho biết ngôn ngữ của nó qua `Content-Language`, và kèm `Vary: Accept-Language, X-Astra-Timezone`.

### Lỗi

Câu thông báo dành cho người đọc và đổi theo ngôn ngữ. `code` và `params` dành cho chương trình và không bao giờ đổi.

```json
{ "error": "không có tỷ giá …", "code": "money.rate.missing", "params": { "from": "USD", "to": "VND", "date": "2026-12-23" } }
```

Chứng từ bị từ chối (HTTP 422) giữ dạng cũ và có thêm `details`:

```json
{
  "error": "validation",
  "code": "validation.failed",
  "errors": ["field 'title' is required"],
  "details": [{ "code": "doctype.field.required", "field": "title", "message": "field 'title' is required" }]
}
```

Hãy so theo `code`, đừng so theo câu. Hai câu trả lời đến từ framework, trước khi code của Astra chạy, nên không có mã: 401 khi thiếu token hợp lệ, và 404 với URL không tồn tại.

### Thông báo trong code

Mỗi câu nằm trong `META-INF/astra/i18n/messages.properties` (tiếng Anh, bản gốc) và `messages_vi.properties` của module sở hữu nó. `Catalog` đọc tất cả khi khởi động; hai module dùng trùng mã thì server không khởi động.

```java
throw DocValidationException.of("money.rate.missing", "from", "USD", "to", "VND", "date", date);
```

Tham số có tên: `{field}`, `{n,number}`, `{day,date}`. `MessageCatalogCompletenessTest` báo lỗi khi một mã thiếu bản dịch hoặc khi tham số giữa hai ngôn ngữ khác nhau. Để thêm một ngôn ngữ cho nền tảng, thêm `messages_<locale>.properties` vào mọi module và thêm ngôn ngữ đó vào `Catalog.SYSTEM_LOCALES`.

### Nhãn của DocType

DocType mang theo bản dịch của chính nó. Giá trị lưu trữ giữ nguyên: Select lưu `Published` ở mọi ngôn ngữ, chỉ nhãn thay đổi.

```yaml
translations:
  vi:
    label: Bài viết
    fields:  { title: Tiêu đề }
    options: { status: { Published: Đã xuất bản } }
```

`GET /api/doctype` trả lời theo ngôn ngữ của người gọi. Overlay của tenant ghi đè được các câu này bằng khối `translations` riêng. Bản dịch cho trường hoặc lựa chọn không tồn tại bị từ chối.

### Nội dung

Trường đánh dấu `translatable: true` giữ một văn bản cho mỗi ngôn ngữ.

| Muốn | Gửi |
| --- | --- |
| Ghi một ngôn ngữ | `Content-Language: vi` và body như thường |
| Ghi nhiều ngôn ngữ một lúc | `"translations": { "vi": { "title": "…" } }` trong body |
| Bỏ một bản dịch | Văn bản rỗng ở ngôn ngữ đó |
| Đọc theo ngôn ngữ | `Accept-Language: vi`; trường chưa dịch trả về ngôn ngữ mặc định |
| Đọc mọi ngôn ngữ | `?locale=all` trên một chứng từ |

`data.<field>` luôn lưu ngôn ngữ mặc định, nên index, bộ lọc, hook và bản sao chỉ thấy văn bản đó. **Lọc trên trường dịch được là tìm trong ngôn ngữ mặc định.**

## Thời gian

- Thời điểm được lưu theo UTC. `time_zone` của tenant quyết định mọi ngày nghiệp vụ: ngày hạch toán, số chứng từ theo ngày, ngày tính cước và ngày tỷ giá.
- `Datetime` gửi lên không có offset được hiểu theo múi giờ của tenant. Bộ lọc `Datetime` không có offset cũng vậy.
- `X-Astra-Timezone: Europe/Paris` chỉ đổi cách hiển thị ngày giờ trong câu trả lời đó. Header này không bao giờ đổi ngày nghiệp vụ. Múi giờ không tồn tại bị từ chối với 400 `request.timezone.invalid`.
- Code của app hỏi `BusinessClock` trong SPI để lấy `today()` và `now()`, không gọi `LocalDate.now()`.
- Phân vùng tháng của sổ cái và sổ kho được tạo theo tháng UTC.

## Tiền

### Số tiền

Mỗi trường `Currency` biết mã ISO 4217 của nó: từ một trường khác (`currency-field: currency`, trường kiểu `CurrencyCode`), từ mã cố định `currency: USD`, hoặc từ tiền tệ gốc của tenant.

```yaml
- { name: currency,   type: CurrencyCode }
- { name: cod_amount, type: Currency, currency-field: currency }
```

Số tiền không được có nhiều chữ số thập phân hơn tiền tệ của nó: VND từ chối `1000.5`, USD nhận hai chữ số và KWD nhận ba. Mã không có số chữ số thập phân xác định (`XXX`, `XAU`) bị từ chối. Trong Java, `Money` ghép số tiền với tiền tệ và từ chối cộng hai loại tiền khác nhau.

Bộ lọc khoảng so sánh con số, không so sánh giá trị: `cod_amount__gt=100` tìm thấy cả 101 USD lẫn 101 VND. Thêm `currency=USD` vào bộ lọc khi tenant dùng nhiều loại tiền.

### Tỷ giá

Chứng từ `ExchangeRate` cho biết một đơn vị `from_currency` đổi được bao nhiêu `to_currency` kể từ `effective_date`. Tỷ giá mới nhất có hiệu lực vào ngày của chứng từ được áp dụng. Khi chỉ khai chiều ngược lại, hệ thống dùng nghịch đảo của nó. Khi không có chiều nào, thao tác dừng với `money.rate.missing`; không nơi nào tự giả định tỷ giá.

### Sổ cái

Sổ được ghi bằng tiền tệ gốc: `debit`, `credit`, bảng cân đối thử và `GeneralLedger.balance(account, party)` luôn theo tiền tệ này. Bút toán bằng tiền tệ khác còn giữ `currency`, `txn_debit`, `txn_credit` và `exchange_rate`; bốn trường này để trống ở bút toán bằng tiền tệ gốc.

Sổ kho cũng ghi bằng tiền tệ gốc. Giá trị được làm tròn theo số chữ số thập phân của tiền tệ đó ngay khi ghi sổ kho, nên sổ cái mang đúng cùng số tiền; phần lẻ do làm tròn ở lại với hàng còn trong kho.

- Một chứng từ dùng một loại tiền và cân ở cả hai loại. Phần lệch do làm tròn từng bút toán được cộng vào bút toán lớn nhất của bên nhỏ hơn.
- Đảo một chứng từ dùng lại tỷ giá của chính nó, nên cả hai số tiền về không.

### Astra Express và HRM

- Bảng cước chuẩn và mức trần COD viết bằng đồng. Vì vậy tenant có tiền tệ gốc khác cần có tỷ giá với VND trước khi tính cước cho đơn.
- Mỗi đơn hàng có một loại tiền cho cả COD và cước. Luật giá và plugin tính giá làm việc bằng tiền tệ gốc; cước được quy đổi sang tiền tệ của đơn ở bước cuối.
- Hóa đơn điện tử mà nhà cung cấp của quốc gia đó không phát hành được bằng tiền tệ của đơn sẽ dừng ở `Refused`, và được thử lại khi một bản phát hành khác của nhà cung cấp được bật.
- Với đơn bằng đồng của tenant có tiền tệ gốc khác, cước đi qua tiền tệ gốc, nên có thể lệch so với bảng cước từ vài đồng đến vài trăm đồng.
- Một kỳ lương trả cho nhân viên có mức lương được gán bằng tiền tệ của kỳ đó. Hãy chạy mỗi loại tiền một kỳ lương.
- Số tiền trong câu trả lời của tool MCP có tiền tệ trong tên, ví dụ `_vnd` hoặc `_usd`.

## Giới hạn

- Lọc bằng nhau trên `Datetime` so theo văn bản đã lưu; cùng một thời điểm ghi bằng offset khác sẽ không khớp.
- Số dư ngoại tệ chưa tất toán không được đánh giá lại, và không có bút toán lãi lỗ khi tỷ giá thay đổi.
- Tỷ giá được nhập tay hoặc qua API. Không có phần nào tự lấy tỷ giá.
- Bộ lọc và index chỉ thấy ngôn ngữ mặc định của trường dịch được.
- Giao diện Desk bằng tiếng Anh, và Desk lưu chứng từ theo ngôn ngữ mà nó đã đọc.
- `Waybill` không có trường tiền tệ vì không chứa số tiền; số tiền nằm trên đơn hàng.
- Hãng vận chuyển đối tác nhận COD bằng đồng, nên đơn bằng tiền tệ khác được quy đổi khi đặt vận chuyển, và phải chờ nếu chưa có tỷ giá.

## Nâng cấp hệ thống đang chạy

**Hãy sao lưu cơ sở dữ liệu trước.** Phần này dành cho việc nâng cấp từ phiên bản 0.1.0, đã chạy các migration đến `V8`; bản build sau đó từ nhánh main đã có sẵn một số thay đổi này. Ngày 26 tháng 12 năm 2026, một bản cài 0.1.0 với dữ liệu demo (khoảng 4.700 chứng từ) đã được nâng cấp trên Docker Compose. Mọi chứng từ, overlay, người dùng và bút toán đều còn nguyên, và các release đã duyệt trước đó vẫn chạy. Chưa ai nâng cấp dữ liệu thật, nên hãy thử trên bản sao của bạn. Chưa thử: cơ sở dữ liệu lớn, Kubernetes, nhiều pod trong lúc nâng cấp, phiên bản Keycloak khác, worker CDC, Seata, số tiền theo loại tiền thứ hai, và các tab Desk cũ vẫn đang mở.

Các bước cần làm. Lần chạy đó đã làm các bước 2 đến 6 theo thứ tự này, với dạng demo của bước 4; dạng dành cho nơi cài đặt thật được thử riêng:

1. Tìm [giá trị mặc định sai](#gia-tri-mac-dinh-sai) trong các app riêng của bạn.
2. Dừng máy chủ cũ.
3. Sao lưu cơ sở dữ liệu, ví dụ bằng `pg_dump -Fc`.
4. Thêm client của máy bán hàng, `astra-pos`, vào Keycloak bằng `scripts/keycloak-sync-realm.sh`, [không có `--demo`](pos.vi.md#dành-cho-người-cài-đặt). Với các stack chạy trên máy, `make k3d-up` và `make infra-up` tự làm việc này, kể cả thêm người dùng demo. Nếu trước đây bạn đã chạy script trên realm có người dùng thật, hãy [xóa người dùng demo](#người-dùng-demo-do-script-realm-để-lại).
5. Khởi động máy chủ mới. Máy chủ tự chạy migration cho cơ sở dữ liệu.
6. Với các stack của repository này, chạy `scripts/db-setup.sh compose` hoặc `scripts/db-setup.sh k3d`.

Những gì thay đổi:

- **Sổ cái.** `V9__ledger_currency.sql` đổi các cột số tiền của sổ cái sang bốn chữ số thập phân và thêm các cột tiền giao dịch. Migration ghi lại cả bảng dưới khóa độc quyền, nên việc hạch toán phải chờ trong lúc nó chạy. Không bút toán nào đổi giá trị. Trên một máy laptop (PostgreSQL 16 trong Docker), một triệu bút toán, 185 MB kể cả index, mất 4,8 giây; hãy đo trên bản sao sổ cái của bạn.
- **Các tháng của sổ cái.** `V12__ledger_months.sql` chuyển các bút toán trong phân vùng mặc định của sổ cái về đúng tháng của chúng rồi xóa phân vùng đó. Không bút toán nào thay đổi. Nếu một bút toán đã chuyển khác đi ở bất kỳ cột nào, hoặc số bút toán, tổng nợ và tổng có của một tenant không còn như trước, migration được rollback và kernel không khởi động. Migration cũng dừng như vậy, và nêu rõ ngày hoặc bảng, khi một bút toán có ngày không thể tạo tháng hoặc khi một bảng khác đã mang tên của tháng cần tạo. Mỗi tháng được tạo cần vài khóa cùng lúc: 600 tháng trong phân vùng mặc định chạy được với thiết lập mặc định của PostgreSQL, còn 1.500 thì không; nếu có nhiều đến vậy, hãy tăng `max_locks_per_transaction` và khởi động lại PostgreSQL. Migration giữ khóa độc quyền trên toàn bộ sổ cái cho đến khi commit, nên việc hạch toán và báo cáo của mọi tenant phải chờ. Trước đó nó chờ các transaction đang mở đã dùng sổ cái, và lúc ấy mọi người khác đã phải chờ sau nó: đừng chạy khi `pg_dump` hoặc một báo cáo dài đang chạy. Trên một máy laptop đang bận (PostgreSQL 16 trong Docker), 100.000 bút toán trong phân vùng mặc định bên cạnh một triệu bút toán ở các tháng thường mất 1,4 đến 2,9 giây; hãy đo trên bản sao sổ cái của bạn. Sau đó các pod bản cũ vẫn hoạt động, trừ khi một pod nhớ nhầm rằng một tháng đã được tạo: pod đó không ghi được vào tháng ấy cho đến khi được thay. Tháng mà một pod như vậy đang tạo dở trong lúc migration chạy có thể tạm thời chấp nhận `TRUNCATE`; các pod mới tìm những tháng như vậy mỗi phút (`astra.ledger.check-every`) và thêm trigger. Từ phiên bản này, bút toán có ngày sớm hơn mười năm trước hoặc muộn hơn một năm sau bị từ chối với `ledger.date.out-of-range`; các bút toán đã có ngày như vậy vẫn còn và vẫn đảo được.
- **Bảng mới và thống kê.** `V10__stock_ledger.sql` và `V11__idempotency.sql` chỉ thêm bảng, cho sổ kho và cho khóa của các request gửi lặp lại. `V13__document_statistics.sql` để PostgreSQL chạy analyze trên các bảng chứng từ sau một số lần thay đổi cố định; migration này không đổi chứng từ nào, và khóa của nó không phải chờ ai đang đọc hay ghi.
- **Vai trò mới của tenant.** Tenant cũ chưa có nhóm Keycloak cho `cashier`, `store-manager` và các vai trò mới khác. Nhóm của một vai trò được tạo khi có người đầu tiên được gán vai trò đó qua `/api/iam/tenants/{tenant}/members`, nên không cần làm gì nếu thêm người bằng cách này. **Tenant có người dùng do nhà cung cấp danh tính quản lý qua SCIM** cần thêm một bước: SCIM chỉ cho thấy những nhóm đã có, nên trước tiên hãy gán mỗi vai trò mới cho một người qua địa chỉ trên. Hãy chọn người vốn sẽ giữ vai trò đó, vì vai trò mới thay thế vai trò hiện có của họ trong tenant. Sau đó nhà cung cấp danh tính mới gán được vai trò này.
- **Tài khoản của AI agent.** Tài khoản có vai trò `release-bot` giờ nhận các trường cá nhân (`pii`) đã che cả qua REST, chẳng hạn số điện thoại và địa chỉ của khách, và bị từ chối với mã `permission.personal-filter` khi lọc theo một trường như vậy. Vai trò `admin` gán kèm không còn tác dụng. Tích hợp nào cần giá trị thật hoặc quản trị tenant thì phải dùng tài khoản không có vai trò `release-bot`.
- **Lọc khoảng trên số tiền.** Kernel thêm cho mỗi trường Currency materialised một cột mới, `m4_<field>`, tính theo phần vạn, và điền dữ liệu ở nền. Trong lúc đó bộ lọc trả kết quả như cũ, chỉ chậm hơn. Cột cũ `m_<field>` vẫn còn và vẫn được ghi, nên bản cũ vẫn đọc đúng số. Một migration sau này có thể bỏ cột đó.
- **Rollback.** Các pod bản cũ đang chạy vẫn hoạt động, nhưng pod bản cũ khởi động sau migration sẽ dừng với lỗi "applied migration not resolved locally" kèm số của một migration, từ 9 trở đi. Hãy đặt `QUARKUS_FLYWAY_IGNORE_MIGRATION_PATTERNS=*:future` cho bản cũ trước khi nâng cấp, hoặc khi rollback. Bản cũ không biết về tiền tệ, nên nó đọc số tiền của đơn dùng loại tiền thứ hai như thể theo tiền tệ gốc. Với thiết lập đó, 0.1.0 đã khởi động trên một cơ sở dữ liệu đã nâng cấp và nhận đơn mới. Bản đó không biết phần bán hàng tại quầy và kho: những gì đã nhập ở đó vẫn nằm trong cơ sở dữ liệu, nhưng không xem hay sửa được cho đến khi bạn nâng cấp lại. Chỉ phục hồi bản sao lưu khi chính dữ liệu bị sai, vì mọi thứ từ lúc sao lưu trở đi bị mất và các số chứng từ được dùng lại, kể cả những số mà hãng vận chuyển hoặc khách hàng đã có.
- **Múi giờ mặc định.** Ngày nghiệp vụ của tenant không khai `time_zone` nay theo `ASTRA_DEFAULT_TIME_ZONE`, mặc định là `UTC`. Trước đây cước luôn tính theo giờ Việt Nam ở mọi bản triển khai; `deploy/k8s/base` đặt `Asia/Ho_Chi_Minh` để giữ như vậy. Hãy đặt biến này trong bản triển khai của bạn.
- **Tiền tệ mặc định.** Đừng đổi `ASTRA_DEFAULT_CURRENCY` khi các tenant không có `TenantSettings` đã có bút toán: đó là tiền tệ gốc của họ, và chỉ thiết lập trong chứng từ mới được khóa.
- **Chứng từ cũ.** Chứng từ không có tiền tệ được hiểu là theo tiền tệ gốc, trong câu trả lời lẫn trong bộ lọc. Số tiền có nhiều chữ số thập phân hơn tiền tệ của nó được làm tròn khi đọc. `Datetime` không có offset là giờ UTC, và câu trả lời nay ghi rõ điều đó. `replica_order.currency` để trống cho đến lần thay đổi tiếp theo của đơn; để trống nghĩa là tiền tệ gốc.
- **Giá trị của trường Int, Float và Check** nay được kiểm tra, ở mọi app. Script gửi `"active": "true"` hoặc `"timeout_ms": "50"` dưới dạng chữ sẽ nhận 422: hãy gửi `true` và `50` không có dấu ngoặc kép. Trường Float vẫn nhận số viết dưới dạng chữ. Giá trị sai đã lưu từ trước được giữ nguyên cho đến khi có người sửa, và không làm hỏng việc gì.
- <a id="gia-tri-mac-dinh-sai"></a>**App riêng của bạn có giá trị mặc định sai thì máy chủ không khởi động được.** Giá trị mặc định của trường Int, Float hoặc Check được kiểm tra như trên khi đọc các file DocType, và lỗi nêu tên file và trường. Hãy tìm trước khi nâng cấp:

  ```bash
  grep -rniE 'type: *"?(int|check|float)"?.*default:' --include='*.doctype.yaml' path/to/your/apps
  ```

  Trường Check cần `true` hoặc `false` không có dấu ngoặc kép, không dùng `"true"` hay `1`. Trường Int cần số nguyên không có dấu ngoặc kép, `3` chứ không phải `"3"` hay `1.5`. Trường Float cần một số. Lệnh trên tìm các trường viết trên một dòng, như trong repository này; với cách viết khác, hãy tự xem lại. Giá trị mặc định sai trong overlay của tenant không làm máy chủ dừng: trường đó không lấy giá trị mặc định từ overlay, và log ghi lại điều này.
- **Câu trả lời của API.** Chứng từ có số tiền nay có thêm `currency`, và lỗi có `code`, kèm `params` hoặc `details`. `error` và `errors` vẫn còn.
- **Plugin.** Các jar `CarrierAdapter` và `EInvoiceProvider` đã biên dịch vẫn chạy, nhưng plugin hóa đơn bỏ qua `InvoiceRequest.currency` phải được build lại trước khi tenant của nó dùng loại tiền thứ hai. Code tạo `PriceLine`, `QuoteLines`, `QuoteRequest`, `DocTypeDefinition` hoặc `Releases.Artifact`, hay cài đặt `PluginContext` hoặc `GeneralLedger`, phải biên dịch lại với SPI mới.

### Người dùng demo do script realm để lại

Trước phiên bản này, `scripts/keycloak-sync-realm.sh` thêm người dùng demo của repository vào mọi realm mà nó chạy trên đó, với mật khẩu ai cũng biết là `Astra@123`. Nếu bạn từng chạy script, hoặc chạy với `--demo`, trên realm có người dùng thật, hãy xóa những người dùng này. Người đầu tiên, `platform`, quản trị mọi tenant.

Script không xóa gì. Khi chạy không có `--demo`, nay script cảnh báo nếu realm có client `astra-dev-cli`, vốn đi kèm với demo. Không có cảnh báo không có nghĩa là không còn người dùng demo: có thể ai đó chỉ xóa client này.

Hãy chạy lệnh sau trong bản mã nguồn của phiên bản này, với mật khẩu của người dùng `admin` trong Keycloak đặt ở `KC_ADMIN_PASSWORD`. Lệnh không thay đổi gì. Nó liệt kê những người dùng trùng tên với người dùng demo, kèm địa chỉ email và ngày tạo:

```bash
KC=https://your-keycloak/auth
TOKEN=$(curl -sf "$KC/realms/master/protocol/openid-connect/token" -d grant_type=password -d client_id=admin-cli \
  -d username=admin --data-urlencode "password=$KC_ADMIN_PASSWORD" | jq -r .access_token)
jq -r '.users[] | select(.serviceAccountClientId == null) | .username' deploy/keycloak/realm/astra-realm.json |
while read -r name; do
  curl -sf -G -H "Authorization: Bearer $TOKEN" "$KC/admin/realms/astra/users" -d exact=true --data-urlencode "username=$name" |
    jq -r '.[] | [.username, .email, (.createdTimestamp / 1000 | floor | todate)] | @tsv'
done
```

**Hãy xem kỹ trước khi xóa.** Đó là những tên thường gặp như `lan`, `minh` hoặc `demo`, và có thể là tên của một người thật ở chỗ bạn. Script chưa bao giờ sửa một tài khoản đã có từ trước. Người dùng demo có địa chỉ kết thúc bằng `.test` và được tạo vào lúc chạy script. Nếu có người đang làm việc bằng một tài khoản demo, hãy cấp cho họ tài khoản riêng trước.

Sau đó hãy xóa trong realm `astra`, ở trang quản trị Keycloak, theo thứ tự này:

1. Identity provider `acme-corp` và cả realm `acme-corp-idp`. Người dùng ở đó cũng có mật khẩu ai cũng biết, và sẽ có tài khoản mới ở lần đăng nhập sau. Tài khoản đến từ đó có tên `acme-corp.linh` và `acme-corp.bao`; hãy xóa cả hai nếu có.
2. Những người dùng demo trong danh sách.
3. Các client `astra-dev-cli`, `scim-acme` và `scim-globex`. Client đầu đổi mật khẩu lấy token, còn secret của hai client kia ai cũng biết.
4. Các nhóm `acme`, `globex`, `saigon-express`, `hanoi-express`, `angkor-express` và `demo-cafe` trong `tenants`, trừ khi đó là tenant của bạn. Hãy xem thành viên của các nhóm vai trò bên trong trước: ai ở trong đó sẽ mất vai trò.

**Giữ lại client `astra-server`**, vì máy chủ cần nó. Nếu secret vẫn là `astra-server-local-secret`, hãy tạo secret mới, đặt vào `ASTRA_KEYCLOAK_CLIENT_SECRET` rồi khởi động lại máy chủ.

Nếu người ngoài truy cập được Keycloak đó, hãy tìm cả những tài khoản và thành viên mà bạn không biết: `platform` có thể đã tạo ra chúng.
