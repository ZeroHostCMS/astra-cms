---
phase: 8
title: "Phase 8: Tỷ giá và sổ cái hai loại tiền"
status: done
priority: P1
effort: "2d"
dependencies: [6, 7]
---

# Phase 8: Tỷ giá và sổ cái hai loại tiền

## Overview

Tenant khai tỷ giá theo ngày; mỗi dòng sổ cái lưu số tiền theo loại tiền giao dịch và số quy đổi về tiền gốc; sổ luôn cân theo tiền gốc.

## Bối cảnh

- `astra_ledger`: `debit`, `credit` là `numeric(18,2)`, không có cột tiền tệ; trigger chặn `UPDATE` và `DELETE` với mọi vai trò; phân vùng theo tháng của `posting_date`; RLS trên bảng cha và từng phân vùng.
- `GeneralLedger.post(voucherType, voucherNo, postingDate, entries, remarks)` với `Entry(account, party, debit, credit)`; người gọi: `OrderPostingHook`, `RemittanceHook`, `WaybillScanHook`, `PayrollEntryHook`; `balance` dùng trong `RemittanceHook`, `CodOutstandingTool`.

## Thiết kế

- **DocType `ExchangeRate`** (`astra-doctype`, module `core`): `from_currency`, `to_currency` (`CurrencyCode`), `rate` (Float, lưu dạng chuỗi thập phân để không mất chính xác), `effective_date` (Date). Khóa duy nhất theo bộ ba; chỉ vai trò kế toán và quản trị tenant được ghi.
- **SPI `io.astra.spi.money.ExchangeRates`**: `BigDecimal rate(Currency from, Currency to, LocalDate date)` và `Money convert(Money, Currency to, LocalDate date)`. Lấy tỷ giá có `effective_date` gần nhất không sau `date`; cùng loại tiền trả 1; có tỷ giá chiều ngược thì nghịch đảo; không tìm thấy thì ném lỗi có mã `money.rate.missing` (không đoán tỷ giá). Làm tròn `HALF_UP` theo số chữ số thập phân của tiền đích.
- **Migration `V10__ledger_currency.sql`** (chỉ thêm cột, không `UPDATE`):
  - `currency text`, `txn_debit numeric(20,4)`, `txn_credit numeric(20,4)`, `exchange_rate numeric(20,10)`: cho phép NULL. NULL nghĩa là dòng ghi bằng tiền gốc, đúng với mọi dòng cũ.
  - `debit`, `credit` giữ nghĩa cũ và trở thành **số theo tiền gốc**; nới kiểu lên `numeric(20,4)` để tiền gốc 3 chữ số thập phân dùng được.
  - Ràng buộc: `currency` có giá trị thì `txn_*` và `exchange_rate` phải có và một bên `txn_*` dương.
  - Áp cho bảng cha để mọi phân vùng nhận theo; kiểm lại hàm `astra_ledger_ensure_partition` không cần sửa.
- **SPI `GeneralLedger`**: `Entry` thêm biến thể mang `Money`; `post(...)` thêm overload nhận `Currency` của chứng từ và tỷ giá tùy chọn (không truyền thì lấy từ `ExchangeRates` theo `postingDate`). Chữ ký cũ giữ nguyên và nghĩa là "tiền gốc", nên bốn hook hiện có chạy không sửa cho tới khi chúng được chuyển.
- **Cân sổ**: kiểm cân theo tiền giao dịch trước, rồi quy đổi từng dòng; chênh do làm tròn được dồn vào dòng lớn nhất để tổng tiền gốc cân tuyệt đối (ghi rõ quy tắc này trong tài liệu).
- **Đảo bút toán**: `reverse` chép nguyên `currency`, `txn_*` và **tỷ giá của bút toán gốc**, không lấy tỷ giá hôm nay; ngày đảo là `BusinessClock.today()`.
- **Truy vấn**: `balance(account, party)` và bảng cân đối thử trả theo tiền gốc như cũ; thêm `balance(account, party, Currency)` trả số dư theo tiền giao dịch. `LedgerResource` trả thêm các cột mới.
- **Chặn đổi tiền gốc**: `TenantSettingsService` từ chối đổi `base_currency` khi tenant đã có dòng trong `astra_ledger`.
- **App**: `express` và `hrm` ghi sổ bằng loại tiền của chứng từ (trường `currency` thêm ở phase 7).
- **CDC**: kiểm `astra-cdc-rust` và `V5__cdc_replicas.sql` xem bảng replica của sổ cái có cần thêm cột; nếu có thì thêm trong cùng migration.

## Files to Create / Modify

- Create: `astra-doctype/src/main/resources/META-INF/astra/doctypes/exchange-rate.doctype.yaml`, `astra-doctype/src/main/java/io/astra/doctype/ledger/ExchangeRateService.java`
- Create: `astra-spi/src/main/java/io/astra/spi/money/ExchangeRates.java`
- Create: `astra-doctype/src/main/resources/db/migration/V10__ledger_currency.sql`
- Modify: `astra-spi/.../ledger/GeneralLedger.java`, `astra-doctype/.../ledger/LedgerStore.java`, `api/LedgerResource.java`, `tenant/TenantSettingsService.java`
- Modify: `astra-apps/express/.../{OrderPostingHook,RemittanceHook,WaybillScanHook,CodOutstandingTool}.java`, `astra-apps/hrm/.../PayrollEntryHook.java`; `scripts/demo-seed.sh` (tỷ giá mẫu cho tenant Campuchia `angkor-express`)
- Create: `astra-server/src/test/java/io/astra/server/MultiCurrencyLedgerTest.java`

## Implementation Steps

1. Sao lưu cơ sở dữ liệu; viết V10 và chạy trên bản sao có dữ liệu demo, xác nhận trigger append-only không bị kích hoạt.
2. `ExchangeRate` và `ExchangeRateService`.
3. Mở rộng `GeneralLedger` và `LedgerStore` (post, reverse, balance, trial balance).
4. Chuyển hook của `express` và `hrm`.
5. Chặn đổi `base_currency`.
6. Test.

## Todo

- [x] Migration V9
- [x] `ExchangeRate` và SPI `ExchangeRates`
- [x] Ghi sổ hai loại tiền, cân theo tiền gốc
- [x] Đảo bút toán giữ tỷ giá gốc
- [x] Số dư theo tiền giao dịch, API sổ cái
- [x] Hook của `express`, `hrm`; dữ liệu demo
- [x] Test

Bằng chứng: `MultiCurrencyLedgerTest`, `SeataTest`; migration `V9__ledger_currency.sql` mất 4,8 giây trên một triệu bút toán, bảng cân đối thử và bộ lọc `cod_amount` trước và sau giống hệt nhau. Khác kế hoạch: số hiệu V9, tỷ giá `numeric(28,14)`.

## Success Criteria

- Tenant gốc VND ghi đơn 100 USD với tỷ giá 25 400: dòng sổ có `currency = USD`, `txn_debit = 100`, `debit = 2 540 000`, `exchange_rate = 25400`.
- Chứng từ ba dòng có số lẻ sau quy đổi vẫn cân tuyệt đối theo tiền gốc.
- Đảo bút toán sau khi tỷ giá đổi cho số dư bằng 0 ở cả hai loại tiền.
- Thiếu tỷ giá: chứng từ bị từ chối với `money.rate.missing`, không có dòng sổ nào được ghi (cùng transaction với tài liệu).
- Dòng sổ cũ đọc ra như tiền gốc; bảng cân đối thử trước và sau migration giống nhau trên dữ liệu demo.
- Tenant A không thấy tỷ giá của tenant B.

## Rủi ro

- `ALTER COLUMN TYPE` trên bảng phân vùng viết lại bảng và giữ khóa: chấp nhận ở giai đoạn pre-release, ghi chú thời gian chạy đo được vào tài liệu vận hành.
- `rate` kiểu Float trong JSON mất chính xác: lưu và đọc qua `BigDecimal` từ chuỗi.

## Rollback

Khôi phục bản sao lưu trước V10. Chữ ký SPI cũ vẫn còn nên app chưa chuyển không bị ảnh hưởng.
