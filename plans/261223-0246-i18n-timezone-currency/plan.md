---
title: "Đa ngôn ngữ, đa múi giờ, đa tiền tệ cho Astra"
description: "Thông báo API, metadata và nội dung theo ngôn ngữ của request; ngày nghiệp vụ theo múi giờ tenant; số tiền có mã ISO 4217, tỷ giá và sổ cái hai loại tiền."
status: done
priority: P1
effort: 14d
branch: feat/i18n-timezone-currency
tags: [feature, backend, api, database]
blockedBy: []
blocks: []
created: 2026-12-23
---

# Đa ngôn ngữ, đa múi giờ, đa tiền tệ cho Astra

## Overview

Thông báo API, metadata và nội dung theo ngôn ngữ của request; ngày nghiệp vụ theo múi giờ tenant; số tiền có mã ISO 4217, tỷ giá và sổ cái hai loại tiền.
Hiện trạng: khoảng 300 chuỗi lỗi tiếng Anh gắn cứng, `LocalDate.now()` theo múi giờ máy chủ, trường `Currency` là số trần, `astra_ledger` không có cột tiền tệ, chưa có nơi lưu cấu hình tenant.

## Quyết định (user, 2026-12-23)

- **Ngôn ngữ** phủ ba lớp: thông báo API theo `Accept-Language`, nhãn DocType và Select, nội dung tài liệu dịch được. Giao diện Desk **không** nằm trong phạm vi.
- Ngôn ngữ đi kèm: **tiếng Anh (dự phòng) và tiếng Việt**.
- **Múi giờ**: tenant quyết định ngày nghiệp vụ; header `X-Astra-Timezone` chỉ đổi cách hiển thị Datetime trong phản hồi.
- **Tiền tệ**: mã tiền trên mỗi số tiền, tiền tệ gốc của tenant, DocType tỷ giá, sổ cái lưu cả số giao dịch lẫn số quy đổi.

## Hợp đồng công khai

| Bề mặt | Hợp đồng |
| --- | --- |
| Request | `Accept-Language` (RFC 9110, có q-value); `X-Astra-Timezone: <IANA zone>`; `Content-Language` khi ghi bản dịch |
| Response | `Content-Language`, `Vary: Accept-Language, X-Astra-Timezone` |
| Lỗi | `{"error": "<câu đã dịch>", "code": "doctype.field.required", "params": {...}}`; lỗi validation giữ `errors: [chuỗi]` và thêm `details: [{code, field, message}]`. Khóa `error` và câu tiếng Anh hiện tại **không đổi** khi không gửi header |
| Thứ tự chọn ngôn ngữ | `Accept-Language` khớp `locales` của tenant, rồi `default-locale` của tenant, rồi `en` |
| Tài liệu | Giá trị Datetime luôn lưu dạng ISO có offset; không gửi `X-Astra-Timezone` thì phản hồi vẫn là UTC như hiện nay |
| SPI mới | `io.astra.spi.i18n` (`Messages`, `LocalizedException`), `io.astra.spi.time.BusinessClock`, `io.astra.spi.money` (`Money`, `ExchangeRates`), `GeneralLedger.post` có tiền tệ |

## Non-goals

- Dịch giao diện Desk, định dạng số và ngày phía client.
- Ngôn ngữ thứ ba; cơ chế chỉ cần thêm tệp `messages_<locale>.properties`.
- Lấy tỷ giá tự động từ nguồn ngoài, đánh giá lại chênh lệch tỷ giá cuối kỳ, sổ cái nhiều tiền tệ gốc cho một tenant.
- Múi giờ theo từng người dùng lưu trong hồ sơ; múi giờ phân vùng tháng (`astra.doctype.partition-time-zone`) vẫn là cấu hình toàn cụm.
- Dịch tự động nội dung bằng AI.

## Phases

| # | Phase | Status |
|---|-------|--------|
| 1 | [Cấu hình tenant và ngữ cảnh request](./phase-01-start.md) | Done |
| 2 | [Danh mục thông báo và lỗi có mã](./phase-02-message-catalog.md) | Done |
| 3 | [Thông báo của các app và plugin](./phase-03-app-messages.md) | Done |
| 4 | [Bản dịch metadata DocType](./phase-04-doctype-metadata-translations.md) | Done |
| 5 | [Nội dung dịch được](./phase-05-translatable-content.md) | Done |
| 6 | [Múi giờ](./phase-06-time-zones.md) | Done |
| 7 | [Mô hình tiền tệ](./phase-07-currency-model.md) | Done |
| 8 | [Tỷ giá và sổ cái hai loại tiền](./phase-08-exchange-rates-dual-ledger.md) | Done |
| 9 | [Tài liệu và review](./phase-09-docs-and-review.md) | Done |

Thứ tự: 1 → 2 → 3 → 4 → 5 → 6 → 7 → 8 → 9. Phase 2 đến 8 đều phụ thuộc phase 1. Phase 6 và 7 độc lập về nghiệp vụ nhưng cùng sửa `DocumentStore` và `MaterialisedProjections`, nên làm lần lượt. Phase 8 cần phase 6 (ngày ghi sổ) và phase 7 (`Money`).

## Ràng buộc

- App chỉ dùng `astra-spi` (AGENTS.md mục 1); mọi thứ app cần phải có trong SPI.
- Tenant lấy từ `TenantContext`; cấu hình tenant đọc dưới row-level security, không có đường đọc chéo tenant.
- Không nới lỏng test hiện có: phản hồi tiếng Anh mặc định giữ nguyên câu chữ, nên các assertion cũ vẫn đúng.
- Sao lưu cơ sở dữ liệu trước mọi migration; `astra_ledger` là append-only nên migration chỉ thêm cột, không `UPDATE`.
- Tài liệu song ngữ `name.md` và `name.vi.md` cập nhật cùng lúc; `docs/what-runs-today` chỉ ghi phần đã chạy.

## Success Criteria

- [x] `./mvnw test` xanh, gồm test mới của từng phase. Bằng chứng: 246 test, 0 lỗi, 0 bỏ qua (2026-12-23).
- [x] Cùng một request lỗi trả câu tiếng Việt với `Accept-Language: vi`, câu tiếng Anh khi không có header, và cùng một `code` ở cả hai. Bằng chứng: `LocalizedErrorsTest.aRejectedDocumentSaysWhyInTheCallersLanguage`.
- [x] Không còn chuỗi lỗi hướng tới người dùng nào gắn cứng trong main code: test quét danh mục xác nhận mọi `code` có đủ `en` và `vi`. Bằng chứng: `MessageCatalogCompletenessTest`.
- [x] `GET /api/doctype/{name}` và `GET /api/doc/...` trả nhãn và nội dung theo ngôn ngữ; tenant overlay ghi đè được bản dịch. Bằng chứng: `DocTypeTranslationsTest`, `TranslatableContentTest`.
- [x] Hai tenant khác múi giờ tạo chứng từ cùng một thời điểm UTC nhận số series và ngày ghi sổ theo ngày địa phương của mỗi tenant. Bằng chứng: `TimeZoneTest.twoTenantsAreOnTheirOwnDayAtTheSameMoment`.
- [x] Số tiền VND bị từ chối khi có phần thập phân, KWD giữ được 3 chữ số; chứng từ USD trong tenant gốc VND ghi sổ cả số USD lẫn số VND theo tỷ giá, và bảng cân đối thử cân theo tiền gốc. Bằng chứng: `CurrencyFieldTest`, `MultiCurrencyLedgerTest`.
- [x] Dữ liệu demo hiện có (`make demo-reset && make demo-seed`) chạy không sửa tay. Bằng chứng: chạy `scripts/demo-reset.sh compose` rồi `scripts/demo-seed.sh` trên stack Compose tạm; chưa chạy trên k3d.

<!-- slug: i18n-timezone-currency -->
