---
phase: 1
title: "Phase 1: Cấu hình tenant và ngữ cảnh request"
status: done
priority: P1
effort: "1.5d"
dependencies: []
---

# Phase 1: Cấu hình tenant và ngữ cảnh request

## Overview

Tạo nơi lưu ngôn ngữ, múi giờ và tiền tệ gốc của tenant, và đưa ngôn ngữ cùng múi giờ hiển thị của request vào một ngữ cảnh mà kernel và app đọc được qua SPI. Mọi phase sau dựa vào đây.

## Bối cảnh

- Chưa có cấu hình tenant: `tenants/<id>/overlays` chỉ chứa overlay DocType, không có bảng tenant.
- `TenantResolverFilter` (`astra-kernel`) là bộ lọc request duy nhất; `TenantRequest` (request-scoped) giữ tenant, user, roles.
- `TenantContext` là `ScopedValue`; job nền (`TenantJobRunner`) chạy ngoài request nên không có header.

## Thiết kế

- **DocType `TenantSettings`** trong `astra-doctype` (module `core`, một tài liệu tên cố định `settings` cho mỗi tenant, lưu trong `astra_doc` dưới RLS): `default_locale` (mặc định `en`), `locales` (JSON, mặc định `[en, vi]`), `time_zone` (mặc định lấy từ `astra.tenancy.default-time-zone`, giá trị cấu hình mặc định `UTC`), `base_currency` (mặc định từ `astra.tenancy.default-currency`, giá trị `VND` để dữ liệu demo giữ nguyên nghĩa). Chỉ vai trò quản trị tenant được ghi; mọi thành viên được đọc.
- Tenant chưa có tài liệu `settings` dùng giá trị mặc định; không cần backfill.
- **`TenantSettingsService`** (`astra-doctype`): đọc qua `DocumentStore`, kiểm tra hợp lệ khi lưu (`Locale.forLanguageTag`, `ZoneId.of`, `java.util.Currency.getInstance`), cache theo tenant và xóa cache khi tài liệu đổi. Nhiều pod: dùng lại đúng cơ chế làm mới mà `DocTypeOverlays` đang dùng cho overlay (đọc code đó trước khi viết, không tạo kênh thông báo mới).
- **SPI `io.astra.spi.tenant.TenantProfile`**: `Locale defaultLocale()`, `List<Locale> locales()`, `ZoneId timeZone()`, `Currency baseCurrency()`; app lấy bằng CDI.
- **SPI `io.astra.spi.i18n.RequestLocale`**: `ScopedValue` giống `TenantContext`, mang `Locale` đã thương lượng và `Optional<ZoneId>` hiển thị; ngoài request trả ngôn ngữ mặc định của tenant và rỗng.
- **`LocaleResolverFilter`** (`astra-kernel`, chạy sau `TenantResolverFilter`): phân tích `Accept-Language` bằng `Locale.LanguageRange.parse` và `Locale.lookup` trên `locales` của tenant; đọc `X-Astra-Timezone`, zone không hợp lệ trả 400. Kết quả ghi vào `TenantRequest`; các resource bind vào scope cùng chỗ đang bind tenant (gom thành một helper dùng chung thay cho các `scoped(...)` lặp lại).
- **Response filter**: thêm `Content-Language` và `Vary: Accept-Language, X-Astra-Timezone`.
- Endpoint `@WithoutTenant` và lỗi xảy ra trước khi biết tenant: thương lượng trên danh sách ngôn ngữ hệ thống (`en`, `vi`).

## Files to Create / Modify

- Create: `astra-spi/src/main/java/io/astra/spi/tenant/TenantProfile.java`, `astra-spi/src/main/java/io/astra/spi/i18n/RequestLocale.java`
- Create: `astra-doctype/src/main/resources/META-INF/astra/doctypes/tenant-settings.doctype.yaml`, `astra-doctype/src/main/java/io/astra/doctype/tenant/TenantSettingsService.java`
- Create: `astra-kernel/src/main/java/io/astra/kernel/i18n/LocaleResolverFilter.java`, `LocaleResponseFilter.java`
- Modify: `astra-kernel/.../tenant/TenantRequest.java`, các resource trong `astra-doctype/.../api/` và `astra-iam`, `astra-ai` có bind `TenantContext`, `astra-doctype/.../jobs/TenantJobRunner.java`, `astra-server/src/main/resources/application.yml`
- Create: `astra-server/src/test/java/io/astra/server/TenantSettingsTest.java`, `RequestLocaleTest.java`

## Implementation Steps

1. Đọc `DocTypeOverlays`, `Overlays`, `TenantJobRunner` và cách `astra-plugin-host` đăng ký DocType của chính nó, để dùng lại cách nạp DocType lõi và cách làm mới cache.
2. Thêm SPI `TenantProfile` và `RequestLocale`.
3. Thêm DocType `TenantSettings`, `TenantSettingsService` với kiểm tra hợp lệ và cache.
4. Thêm hai filter, mở rộng `TenantRequest`, gom helper bind scope và áp vào mọi resource.
5. Bind ngôn ngữ mặc định của tenant trong `TenantJobRunner`.
6. Viết test rồi chạy `./mvnw -pl astra-server -am test`.

## Todo

- [x] SPI `TenantProfile`, `RequestLocale`
- [x] DocType `TenantSettings` và service có cache
- [x] `LocaleResolverFilter`, `LocaleResponseFilter`
- [x] Helper bind scope dùng chung cho mọi resource
- [x] Job nền dùng ngôn ngữ mặc định của tenant
- [x] Test

Bằng chứng: `TenantSettingsTest`, `RequestLocaleTest`.

## Success Criteria

- `Accept-Language: vi-VN,vi;q=0.9,en;q=0.5` chọn `vi`; `fr` rơi về `default_locale` của tenant; tenant chỉ khai `locales: [en]` luôn nhận `en`.
- `X-Astra-Timezone: Mars/Olympus` trả 400; header hợp lệ có mặt trong `RequestLocale`.
- Lưu `time_zone`, `base_currency` hoặc locale sai bị từ chối 422.
- Tenant A không đọc được `settings` của tenant B; đổi `settings` có hiệu lực ở pod khác trong thời gian mà cơ chế overlay hiện bảo đảm.
- Phản hồi có `Content-Language` và `Vary`.

## Rủi ro

- Lồng thêm `ScopedValue` vào đường request nóng: đo lại `scripts` bench hiện có cho `GET /api/doc`, chấp nhận khi không chậm quá nhiễu đo.
- `base_currency` đổi sau khi đã có bút toán làm sai sổ: phase 8 chặn việc đổi khi tenant đã có dòng trong `astra_ledger`.

## Rollback

Thay đổi chỉ thêm mới; gỡ filter là hệ thống về hành vi cũ. Tài liệu `TenantSettings` vô hại khi không ai đọc.
