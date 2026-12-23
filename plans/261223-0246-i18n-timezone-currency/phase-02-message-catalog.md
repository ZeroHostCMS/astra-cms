---
phase: 2
title: "Phase 2: Danh mục thông báo và lỗi có mã"
status: done
priority: P1
effort: "2.5d"
dependencies: [1]
---

# Phase 2: Danh mục thông báo và lỗi có mã

## Overview

Mọi thông báo mà nền tảng (`astra-spi`, `astra-kernel`, `astra-doctype`, `astra-iam`, `astra-ai`, `astra-plugin-host`) trả cho người gọi có một mã ổn định và được dịch theo ngôn ngữ của request.

## Bối cảnh

- Số chỗ tạo lỗi hướng tới người gọi: `astra-doctype` 87, `astra-plugin-host` 54, `astra-kernel` 11, `astra-spi` 10, `astra-iam` 9, `astra-ai` 6, `astra-server` 4.
- `DocValidationException` mang `List<String>`; `ApiExceptionMappers` và `IamExceptionMappers` trả `{"error": e.getMessage()}`; `TenantResolverFilter.error(...)` tự dựng JSON.
- Nhiều `IllegalStateException` là lỗi lập trình hoặc lỗi khởi động (ví dụ thiếu `astra_ext.tenants()`); chúng chỉ vào log, **không** dịch.

## Thiết kế

- **`io.astra.spi.i18n.Message`**: record `(String code, Map<String,Object> params)`; `Message.of("doctype.field.required", "field", name)`.
- **`io.astra.spi.i18n.Messages`** (CDI): `String text(Message m)` theo `RequestLocale`, `String text(Message m, Locale l)`.
- **`io.astra.spi.i18n.LocalizedException`**: `RuntimeException` có `Message` và `int status`; `getMessage()` trả câu tiếng Anh để log và test cũ không đổi.
- **`DocValidationException`** nhận thêm `List<Message>` (`errors()` vẫn trả chuỗi tiếng Anh; thêm `messages()`); constructor nhận chuỗi giữ lại cho hook cũ, chuỗi đó đi ra nguyên văn với mã `validation.custom`.
- **Danh mục**: `messages.properties` (tiếng Anh, nguồn chuẩn) và `messages_vi.properties` trong từng module, đặt tại `META-INF/astra/i18n/`. `MessageCatalog` (`astra-kernel`) gộp mọi tệp trên classpath lúc khởi động, dùng `java.text.MessageFormat` với locale để số và ngày trong tham số cũng đúng định dạng. Mã trùng giữa hai module là lỗi khởi động.
- **Quy ước mã**: `<module>.<chủ thể>.<lỗi>`, chữ thường, ví dụ `doctype.field.required`, `tenant.unresolved`, `ledger.voucher.unbalanced`, `plugin.capability.denied`. Mã là hợp đồng công khai: không đổi tên sau khi phát hành.
- **Mapper**: một `ErrorBody` dựng `{"error", "code", "params"}`; validation thêm `details`. `ApiExceptionMappers`, `IamExceptionMappers` và các `abortWith` trong filter cùng dùng nó. `NotFoundException` của JAX-RS được map về `doc.not-found`.
- **Phân loại từng chỗ ném lỗi**: (a) hướng tới người gọi thì chuyển sang `Message`; (b) lỗi cấu hình hay lập trình thì giữ nguyên. Ghi quyết định phân loại bằng một dòng chú thích hành vi tại chỗ nào không hiển nhiên.
- **Lỗi lúc nạp YAML/overlay** (`DocTypeLoader`, `DocTypeOverlays`): overlay do tenant gửi qua API nên là loại (a); YAML đóng gói trong app là loại (b).

## Files to Create / Modify

- Create: `astra-spi/src/main/java/io/astra/spi/i18n/{Message,Messages,LocalizedException}.java`
- Create: `astra-kernel/src/main/java/io/astra/kernel/i18n/{MessageCatalog,ErrorBody}.java`
- Create: `META-INF/astra/i18n/messages.properties` và `messages_vi.properties` trong `astra-kernel`, `astra-doctype`, `astra-iam`, `astra-ai`, `astra-plugin-host`
- Modify: `astra-spi/.../doc/DocValidationException.java`, `astra-doctype/.../api/ApiExceptionMappers.java`, `astra-iam/.../IamExceptionMappers.java`, `IamException.java`, `astra-kernel/.../tenant/TenantResolverFilter.java`, `DocumentValidator.java`, `DocumentStore.java`, `DocPermissions.java`, `LedgerStore.java`, `SeriesService.java`, `Overlays.java`, `DocTypeOverlays.java`, `RuleValidator.java`, các lớp trong `astra-plugin-host` và `astra-ai` có lỗi loại (a)
- Create: `astra-server/src/test/java/io/astra/server/LocalizedErrorsTest.java`, `MessageCatalogCompletenessTest.java`

## Implementation Steps

1. Liệt kê mọi chỗ ném lỗi bằng `grep` theo mẫu đã dùng khi khảo sát, phân loại (a)/(b).
2. Thêm SPI và `MessageCatalog`, test đơn vị cho thương lượng và `MessageFormat`.
3. Chuyển `astra-doctype` trước (nhiều nhất và có test dày nhất), chạy lại suite, rồi tới `astra-kernel`, `astra-iam`, `astra-ai`, `astra-plugin-host`.
4. Viết bản dịch tiếng Việt cho mọi mã; dùng thuật ngữ đã có trong các tài liệu `*.vi.md`.
5. `MessageCatalogCompletenessTest`: mọi mã có `en` và `vi`, cùng tập tham số; quét bytecode hoặc mã nguồn để chắc mọi `Message.of("...")` có trong danh mục.

## Todo

- [x] SPI `Message`, `Messages`, `LocalizedException`
- [x] `MessageCatalog` và `ErrorBody`
- [x] Chuyển `astra-doctype`
- [x] Chuyển `astra-kernel`, `astra-iam`, `astra-ai`
- [x] Chuyển `astra-plugin-host`
- [x] Bản dịch tiếng Việt
- [x] Test hoàn chỉnh danh mục và test lỗi theo header

Bằng chứng: `LocalizedErrorsTest`, `MessageCatalogCompletenessTest`. Khác kế hoạch: tham số viết `{tên}` thay cho MessageFormat; 401 và 404 do framework trả không có `code`.

## Success Criteria

- `POST /api/doc/CustomerOrder` thiếu trường bắt buộc: `Accept-Language: vi` trả câu tiếng Việt, không header trả đúng câu tiếng Anh hiện tại; `code` và `details[].field` giống nhau.
- 401, 403, 404, 400 (không xác định được tenant) đều có `code`.
- Toàn bộ test hiện có xanh mà không sửa assertion.
- Test hoàn chỉnh danh mục thất bại khi bỏ một khóa `vi`.

## Rủi ro

- Câu tiếng Anh lệch một ký tự làm vỡ test cũ: chuyển từng module và chạy suite sau mỗi module.
- Lỗi từ PostgreSQL (trigger append-only, RLS) lọt ra nguyên văn: map về mã riêng, không lộ chi tiết SQL.

## Rollback

`getMessage()` vẫn là tiếng Anh nên gỡ mapper mới là quay về thân lỗi cũ.
