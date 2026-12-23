---
phase: 4
title: "Phase 4: Bản dịch metadata DocType"
status: done
priority: P1
effort: "1.5d"
dependencies: [1]
---

# Phase 4: Bản dịch metadata DocType

## Overview

Tên hiển thị của DocType, nhãn trường và nhãn lựa chọn Select trả theo ngôn ngữ của request; app khai bản dịch trong YAML và tenant ghi đè bằng overlay.

## Bối cảnh

- `FieldDefinition` có `label` (một chuỗi) và `options` (danh sách chuỗi vừa là giá trị lưu vừa là nhãn).
- Overlay của `hanoi-express` đang đặt thẳng nhãn tiếng Việt vào `label`; cách đó phải tiếp tục chạy.
- `DocTypeResource` trả thẳng `DocTypeDefinition`; MCP server (`astra-ai`) cũng lộ metadata cho agent.

## Thiết kế

- **Giá trị lưu không đổi**: Select vẫn lưu giá trị gốc (`Standard`, `Express`); chỉ nhãn được dịch. Lọc, luật giá và dữ liệu cũ không bị ảnh hưởng.
- **YAML**: khối `translations` ở cấp DocType, tách khỏi định nghĩa trường để YAML hiện có không phải sửa:

  ```yaml
  translations:
    vi:
      label: Đơn hàng
      fields:
        cod_amount: Tiền thu hộ
        service: { label: Dịch vụ, options: { Standard: Tiêu chuẩn, Express: Hỏa tốc } }
  ```

- **SPI**: `DocTypeDefinition` thêm `Map<Locale, Translation>`; `FieldDefinition` không đổi chữ ký. Hai phương thức mới: `label(Locale)` và `optionLabel(String value, Locale)` có dự phòng về `label` gốc.
- **Overlay**: thêm khối `translations` cùng cấu trúc; overlay thắng app. `label` đặt trực tiếp trong overlay (kiểu cũ) được coi là nhãn của `default_locale` của tenant.
- **API**: `GET /api/doctype` và `/{name}` trả `label` và, với Select, `optionLabels: {value: nhãn}` theo ngôn ngữ đã thương lượng; `options` vẫn là danh sách giá trị. Tham số `?translations=all` trả toàn bộ bản dịch cho công cụ soạn thảo.
- **Kiểm tra lúc nạp**: bản dịch trỏ tới trường hoặc giá trị Select không tồn tại là lỗi (app: lỗi khởi động; overlay: 422 có mã).
- **MCP**: tool mô tả DocType trả nhãn theo ngôn ngữ mặc định của tenant.
- Thêm bản dịch `vi` cho mọi DocType đi kèm (`express`, `hrm`, `stms`, `cms`, `astra-plugin-host`, `TenantSettings`).

## Files to Create / Modify

- Modify: `astra-spi/.../doctype/DocTypeDefinition.java`; `astra-doctype/.../registry/{DocTypeLoader,Overlays,DocTypeOverlays}.java`; `astra-doctype/.../api/DocTypeResource.java`
- Modify: mọi `*.doctype.yaml` đi kèm (thêm khối `translations.vi`); `tenants/hanoi-express/overlays/customer-order.overlay.yaml` giữ nguyên làm ca kiểm thử tương thích
- Modify: tool metadata trong `astra-ai`
- Create: `astra-server/src/test/java/io/astra/server/DocTypeTranslationsTest.java`

## Implementation Steps

1. Mở rộng `DocTypeDefinition` và `DocTypeLoader`, kèm kiểm tra tham chiếu.
2. Gộp bản dịch trong `Overlays` theo thứ tự app rồi overlay.
3. Dựng lớp view cho API thay vì trả thẳng record (giữ nguyên các khóa JSON đang có).
4. Viết bản dịch `vi` cho các DocType đi kèm.
5. Test.

## Todo

- [x] Mô hình và loader
- [x] Gộp với overlay
- [x] API metadata theo ngôn ngữ, `?translations=all`
- [x] Bản dịch `vi` cho DocType đi kèm
- [x] MCP
- [x] Test

Bằng chứng: `DocTypeTranslationsTest`.

## Success Criteria

- `Accept-Language: vi` trả nhãn tiếng Việt và `optionLabels`; không header trả đúng JSON hiện tại cộng các khóa mới.
- Overlay của `hanoi-express` vẫn áp được không sửa, nhãn của nó hiện với `vi` (ngôn ngữ mặc định của tenant đó trong dữ liệu demo).
- Bản dịch cho trường không tồn tại bị từ chối.
- Tài liệu lưu giá trị Select gốc bất kể ngôn ngữ.

## Rủi ro

- Client đang đọc `options` làm nhãn: không vỡ vì `options` giữ nguyên.
- Cache metadata theo tenant phải thêm chiều ngôn ngữ, hoặc dịch lúc dựng view (chọn cách sau: không nhân cache).

## Rollback

Khối `translations` là tùy chọn; bỏ view là API về dạng cũ.
