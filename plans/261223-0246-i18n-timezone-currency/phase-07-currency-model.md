---
phase: 7
title: "Phase 7: Mô hình tiền tệ"
status: done
priority: P1
effort: "2d"
dependencies: [1, 6]
---

# Phase 7: Mô hình tiền tệ

## Overview

Mỗi trường `Currency` xác định được mã ISO 4217 của nó, số tiền được kiểm theo đúng số chữ số thập phân của loại tiền đó, và cột materialised lưu được mọi loại tiền.

## Bối cảnh

- `Currency` hiện là số trần trong `data`; không có khái niệm loại tiền.
- `MaterialisedProjections` lưu `bigint` phần trăm (`movePointRight(2)`), sai cho tiền 3 hoặc 4 chữ số thập phân (KWD, CLF).
- `EInvoiceProvider` đã dùng số nguyên theo đơn vị nhỏ nhất kèm `currency`.
- `hrm` có nhiều trường `Currency` (lương); `express` có `cod_amount`, `shipping_fee`.

## Thiết kế

- **Giá trị JSON giữ nguyên là số** (tương thích ngược). Loại tiền của một trường xác định theo thứ tự:
  1. `currency: USD` trên trường: mã cố định.
  2. `currency-field: currency` trên trường: tên một trường khác của cùng tài liệu chứa mã.
  3. Không khai gì: tiền tệ gốc của tenant.
- **Kiểu trường mới `CURRENCY_CODE`** (`type: CurrencyCode`): chuỗi 3 chữ, kiểm bằng `java.util.Currency`, mặc định là tiền gốc của tenant khi bỏ trống. `currency-field` phải trỏ tới trường kiểu này (kiểm lúc nạp).
- **SPI `io.astra.spi.money.Money`**: record `(BigDecimal amount, Currency currency)`, có `ofMinor(long, Currency)`, `minorUnits()`, phép cộng chỉ cho cùng loại tiền; `Document.money(field)` trả `Money` đã phân giải theo quy tắc trên. `PriceLine` và báo giá mang loại tiền của đơn.
- **Validation khi ghi**: số chữ số thập phân vượt `Currency.getDefaultFractionDigits()` bị từ chối (VND `1000.5` sai, KWD `1.234` đúng), không làm tròn ngầm. Mã không tồn tại bị từ chối.
- **Cột materialised**: đổi sang `bigint` ở thang cố định 4 chữ số thập phân (phần vạn), đủ cho mọi mã ISO; trần giá trị là 9,2 × 10^14 đơn vị tiền, đủ cho VND. Bộ lọc khoảng nhân theo thang mới. So sánh khoảng chỉ có nghĩa trong cùng loại tiền: khi trường dùng `currency-field`, tài liệu hướng dẫn lọc kèm mã tiền.
- **Migration `V9__currency_scale.sql`**: với mỗi cột materialised kiểu Currency, nhân giá trị hiện có với 100 trong một transaction mỗi bảng (hoặc dùng lại đường backfill sẵn có của `MaterialisedProjections` nếu nó tạo lại cột; đọc code để chọn cách ít khóa hơn). Sao lưu trước khi chạy.
- **Định dạng**: API trả số, không trả chuỗi định dạng. `Messages` định dạng `Money` trong tham số thông báo theo locale (`NumberFormat.getCurrencyInstance`) để câu lỗi hiển thị đúng.
- **Metadata**: `GET /api/doctype/{name}` trả `currency` hoặc `currencyField` cho trường, cùng `fractionDigits` khi mã cố định.
- **App**: `express` thêm trường `currency` (`CurrencyCode`) cho `CustomerOrder`, `CODRemittance`, `Waybill` và nối `cod_amount`, `shipping_fee` bằng `currency-field`; `hrm` tương tự cho bảng lương; `einvoice-vn`/`einvoice-kh` lấy mã từ tài liệu thay vì giả định.

## Files to Create / Modify

- Create: `astra-spi/src/main/java/io/astra/spi/money/Money.java`
- Modify: `astra-spi/.../doctype/{FieldType,FieldDefinition}.java`, `astra-spi/.../doc/Document.java`, `astra-spi/.../pricing/{PriceLine,RuleQuote}.java`
- Modify: `astra-doctype/.../registry/DocTypeLoader.java`, `store/{DocumentValidator,MaterialisedProjections,DocumentStore}.java`, `api/DocTypeResource.java`
- Create: `astra-doctype/src/main/resources/db/migration/V9__currency_scale.sql`
- Modify: các `*.doctype.yaml` có Currency trong `express` và `hrm`; `EInvoiceJob.java`, `ShippingFeeHook.java`, `hrm/Values.java`
- Create: `astra-server/src/test/java/io/astra/server/CurrencyFieldTest.java`; cập nhật `StorageLayoutTest` cho thang mới

## Implementation Steps

1. Đọc `MaterialisedProjections` và V7 để hiểu cột được tạo và backfill thế nào; chọn cách migration.
2. Thêm `Money`, `CURRENCY_CODE`, các thuộc tính `currency`/`currency-field` và kiểm tra lúc nạp.
3. Validation số chữ số thập phân.
4. Đổi thang cột materialised và viết migration; chạy trên bản sao dữ liệu demo trước.
5. Cập nhật DocType và hook của `express`, `hrm`.
6. Test.

## Todo

- [x] `Money` và `CurrencyCode`
- [x] Phân giải loại tiền của trường
- [x] Validation theo đơn vị nhỏ nhất
- [x] Thang 4 cho cột materialised và migration
- [x] `express`, `hrm`, plugin hóa đơn
- [x] Test

Bằng chứng: `CurrencyFieldTest`, `OlderDocumentsTest`. Khác kế hoạch: dùng `java.util.Currency` thay cho `CurrencyCode`; cột thang 4 là cột mới `m4_<field>` cạnh cột cũ, không có migration viết lại cột.

## Success Criteria

- Tenant gốc VND: `cod_amount: 1000.5` bị từ chối có mã lỗi; đơn có `currency: USD` nhận `12.34`; trường KWD giữ `1.234` cả trong `data` lẫn cột materialised.
- Bộ lọc `cod_amount__gt=` trả cùng kết quả trước và sau migration trên dữ liệu demo, vẫn dùng index.
- Tài liệu cũ không có trường `currency` đọc ra là tiền gốc của tenant.
- `DocTypeLoader` từ chối `currency-field` trỏ tới trường không phải `CurrencyCode`.

## Rủi ro

- Migration nhân 100 chạy hai lần làm sai dữ liệu: Flyway bảo đảm một lần; thêm kiểm tra trong test so tổng trước và sau.
- Dữ liệu demo `hrm` có số lẻ ở VND: sửa dữ liệu seed, không nới validation.

## Rollback

Khôi phục bản sao lưu trước V9; phần SPI là thêm mới.
