---
phase: 6
title: "Phase 6: Múi giờ"
status: done
priority: P1
effort: "1.5d"
dependencies: [1]
---

# Phase 6: Múi giờ

## Overview

Ngày nghiệp vụ tính theo múi giờ của tenant ở mọi nơi; giá trị Datetime lưu không mơ hồ; `X-Astra-Timezone` đổi cách hiển thị Datetime trong phản hồi.

## Bối cảnh

Những chỗ đang dùng múi giờ máy chủ hoặc gắn cứng:

| Chỗ | Hiện tại |
| --- | --- |
| `SeriesService.next` | `LocalDate.now()` cho phần ngày trong số series |
| `LedgerStore.reverse` | `LocalDate.now()` làm ngày ghi sổ đảo |
| `OrderPostingHook`, `RemittanceHook`, `WaybillScanHook` | `LocalDate.now()` làm ngày ghi sổ |
| `RemittanceAnomalyHook` | `LocalDate.now()` để đếm số ngày |
| `ShippingFeeHook` | `BUSINESS_ZONE = Asia/Ho_Chi_Minh` gắn cứng |
| `QuoteRequest` | `LocalDate.now()` khi không truyền ngày |
| `MaterialisedProjections.parseInstant` | Datetime không có offset được hiểu là UTC |
| `DocResource.toJson` | `createdAt`, `modifiedAt` là `Instant` (UTC) |
| `LedgerPartitions`, `MonthPartitions` | tạo phân vùng theo `LocalDate.now()` hoặc múi giờ cấu hình toàn cụm |

## Thiết kế

- **SPI `io.astra.spi.time.BusinessClock`** (CDI): `ZoneId zone()`, `LocalDate today()`, `LocalDate dateOf(Instant)`, `ZonedDateTime now()`; đọc `time_zone` của tenant trong scope hiện tại. Dùng `java.time.Clock` tiêm được để test đặt thời điểm cố định.
- Thay toàn bộ các chỗ trong bảng (trừ hai dòng phân vùng) bằng `BusinessClock`. `QuoteRequest` là record SPI thuần không có CDI: bỏ mặc định `LocalDate.now()`, người gọi truyền ngày từ `BusinessClock`.
- **Datetime khi ghi**: `DocumentStore` chuẩn hóa mọi trường `Datetime` thành ISO-8601 có offset trước khi lưu. Giá trị không có offset được hiểu theo múi giờ tenant; giá trị sai định dạng bị từ chối 422. Trường `Date` giữ `YYYY-MM-DD`, không có múi giờ.
- **Dữ liệu Datetime cũ không có offset**: trước đây được hiểu là UTC, nên `parseInstant` và biểu thức SQL của cột materialised giữ nguyên quy tắc "không offset là UTC" cho dữ liệu đã lưu. Không viết lại dữ liệu cũ.
- **Hiển thị**: có `X-Astra-Timezone` thì `createdAt`, `modifiedAt` và mọi trường `Datetime` trong `data` trả về cùng thời điểm với offset của zone đó; không có header thì giữ nguyên dạng hiện tại. Áp trong cùng lớp view của phase 5. Sổ cái (`LedgerResource`): `posted_at` theo cùng quy tắc, `posting_date` không đổi.
- **Bộ lọc Datetime**: giá trị lọc không có offset hiểu theo múi giờ tenant, nhất quán với lúc ghi.
- **Phân vùng**: giữ múi giờ toàn cụm. Bản ghi chỉ cần rơi vào một phân vùng tồn tại; `months-ahead: 2` đủ che chênh lệch tối đa 26 giờ giữa hai múi giờ. Thêm test cho mốc chuyển tháng.
- **Job nền**: `TenantJobRunner` đã bind tenant nên `BusinessClock` hoạt động; job dùng "N ngày trước" (`CustomerProfileJob`) tính trên `Instant`, không đổi.

## Files to Create / Modify

- Create: `astra-spi/src/main/java/io/astra/spi/time/BusinessClock.java`, hiện thực trong `astra-doctype/.../tenant/`
- Modify: `SeriesService.java`, `LedgerStore.java`, `DocumentStore.java`, `MaterialisedProjections.java`, `DocResource.java`, `LedgerResource.java`
- Modify: `astra-spi/.../pricing/QuoteRequest.java`; `astra-apps/express/.../{ShippingFeeHook,OrderPostingHook,RemittanceHook,WaybillScanHook,RemittanceAnomalyHook}.java`; `astra-apps/stms/.../DispatchPlanHook.java` nếu có ngày nghiệp vụ
- Create: `astra-server/src/test/java/io/astra/server/TimeZoneTest.java`

## Implementation Steps

1. `grep` lại `LocalDate.now|ZoneId.of|Instant.now` trên main code để chắc bảng trên đủ.
2. Thêm `BusinessClock` với `Clock` tiêm được.
3. Thay các chỗ trong kernel, rồi trong app.
4. Chuẩn hóa Datetime khi ghi; hiển thị theo header.
5. Test hai tenant khác múi giờ tại một thời điểm cố định quanh nửa đêm và quanh mốc đổi tháng.

## Todo

- [x] `BusinessClock` trong SPI và hiện thực
- [x] Series, sổ cái, hook dùng `BusinessClock`
- [x] Chuẩn hóa Datetime khi ghi
- [x] Hiển thị theo `X-Astra-Timezone`
- [x] Test

Bằng chứng: `TimeZoneTest`, `OlderDocumentsTest`.

## Success Criteria

- Tại 2026-12-31T18:30Z, tenant `Asia/Ho_Chi_Minh` nhận series và ngày ghi sổ 2027-01-01, tenant `America/New_York` nhận 2026-12-31.
- Ghi `"2026-12-23T09:00"` ở tenant Việt Nam lưu thành `2026-12-23T09:00:00+07:00`; đọc với `X-Astra-Timezone: Asia/Tokyo` trả `11:00:00+09:00`; không header trả đúng dạng hiện nay.
- `ShippingFeeHook` không còn zone gắn cứng; test giá theo ngày hiện có vẫn xanh.
- Không còn `LocalDate.now()` không tham số trong main code (test quét mã nguồn).

## Rủi ro

- Tenant demo hiện ngầm chạy theo `Asia/Ho_Chi_Minh` qua zone gắn cứng: `demo-seed.sh` đặt `time_zone` cho ba tenant demo để hành vi không đổi.
- Giờ mùa hè: mọi phép tính ngày đi qua `ZoneId`, không dùng offset cố định.

## Rollback

`BusinessClock` trả múi giờ mặc định của cụm khi tenant không cấu hình, tương đương hành vi cũ.
