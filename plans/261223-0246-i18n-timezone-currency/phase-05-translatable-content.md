---
phase: 5
title: "Phase 5: Nội dung dịch được"
status: done
priority: P1
effort: "2d"
dependencies: [1, 4]
---

# Phase 5: Nội dung dịch được

## Overview

Trường khai `translatable: true` lưu một bản cho mỗi ngôn ngữ của tenant; đọc trả bản khớp `Accept-Language`, ghi kèm `Content-Language` cập nhật đúng bản đó.

## Bối cảnh

- Tài liệu lưu trong `astra_doc.data` (JSONB); trường `projected` có expression index, trường `materialised` có cột riêng; lọc bằng query parameter là so sánh bằng trên giá trị trong `data`.
- `astra-apps/cms` có DocType `Article` là nơi dùng đầu tiên.

## Thiết kế

- **Lưu trữ**: giá trị ở ngôn ngữ mặc định của tenant vẫn nằm tại `data.<field>` như hiện nay; các bản dịch nằm trong khóa dành riêng `data._i18n = { "<locale>": { "<field>": giá trị } }`. Nhờ vậy index, cột materialised, bộ lọc, CDC và mọi hook đang đọc `data.<field>` không đổi, và không cần migration schema.
- **Chỉ cho** `Data` và `Text`; khai `translatable` trên kiểu khác là lỗi nạp. `_i18n` là tên dành riêng: người gọi gửi trường tên đó bị từ chối, trừ đường ghi nhiều ngôn ngữ dưới đây.
- **Đọc**: với ngôn ngữ L khác mặc định, phản hồi thay `data.<field>` bằng bản L nếu có, không có thì giữ bản mặc định; `Content-Language` phản ánh ngôn ngữ đã thương lượng. `_i18n` không xuất hiện trong phản hồi thường. `?locale=all` trả thêm `translations: {locale: {field: giá trị}}` cho trình soạn thảo.
- **Ghi**: `Content-Language: vi` trên `POST`/`PUT` nghĩa là các trường translatable trong thân request thuộc bản `vi`; trường không translatable ghi bình thường. Không có header thì ghi bản mặc định. Thân request có `translations: {...}` ghi nhiều ngôn ngữ một lần. Ngôn ngữ ngoài `locales` của tenant bị từ chối 422.
- **Tạo mới bằng ngôn ngữ không mặc định**: giá trị cũng được chép vào `data.<field>` để trường `required` và index có giá trị; bản mặc định sửa sau.
- **Validation**: `required` kiểm trên bản mặc định; bản dịch rỗng coi như chưa dịch.
- **Bộ lọc và tìm kiếm** chạy trên bản mặc định; ghi rõ trong tài liệu. Lọc theo bản dịch là việc của tương lai, không làm ở đây.
- **Vòng đời**: bản dịch theo tài liệu qua amend và lịch sử phiên bản; tài liệu đã submit chỉ sửa được bản dịch khi trường đó cho phép sửa sau submit theo luật hiện có (không thêm ngoại lệ).
- **PII**: trường `pii` có bản dịch thì mọi bản đều bị che khi ra MCP.
- **Chỗ áp dụng**: lớp view trong `DocResource.toJson` và đường ghi trong `DocumentStore`; hook nhận `Document` với `data` ở bản mặc định và đọc bản dịch qua `Document.translation(locale, field)` mới trong SPI.

## Files to Create / Modify

- Modify: `astra-spi/.../doctype/FieldDefinition.java` (thêm `translatable`, giữ constructor cũ), `astra-spi/.../doc/Document.java`
- Modify: `astra-doctype/.../registry/DocTypeLoader.java`, `store/{DocumentStore,DocumentValidator}.java`, `api/DocResource.java`
- Modify: `astra-ai` (che PII cho bản dịch), `astra-apps/cms/.../article.doctype.yaml` (đánh dấu tiêu đề và thân bài)
- Create: `astra-server/src/test/java/io/astra/server/TranslatableContentTest.java`

## Implementation Steps

1. Đọc `DocumentStore` phần insert/update/amend và cách MCP che PII.
2. Thêm cờ `translatable` và kiểm tra kiểu.
3. Đường ghi: tách thân request theo `Content-Language`, gộp vào `_i18n` trong cùng transaction và cùng kiểm tra `version`.
4. Đường đọc: view theo ngôn ngữ, `?locale=all`.
5. Đánh dấu trường của `Article`, viết test.

## Todo

- [x] Cờ `translatable` trong SPI và loader
- [x] Ghi theo `Content-Language` và `translations`
- [x] Đọc theo `Accept-Language`, `?locale=all`
- [x] Amend, lịch sử, PII
- [x] `Article` và test

Bằng chứng: `TranslatableContentTest`.

## Success Criteria

- Tạo `Article` tiếng Anh, `PUT` với `Content-Language: vi`, rồi `GET` với `Accept-Language: vi` trả bản Việt và `GET` không header trả bản Anh.
- Ngôn ngữ chưa dịch rơi về bản mặc định.
- Lọc `?title=...` vẫn dùng index hiện có (kiểm bằng `EXPLAIN` như các test hiệu năng đang làm).
- Người gọi không ghi đè được `_i18n` trực tiếp; ngôn ngữ ngoài danh sách của tenant bị từ chối.
- Bản dịch của trường `pii` bị che qua MCP.

## Rủi ro

- Đổi `default_locale` của tenant sau khi có dữ liệu làm lệch nghĩa `data.<field>`: `TenantSettingsService` từ chối đổi khi tenant đã có tài liệu chứa `_i18n`, và nêu lý do trong thông báo.
- Hai người sửa hai ngôn ngữ cùng lúc: dùng chung cơ chế `version` hiện có, người sau nhận xung đột.

## Rollback

Bỏ cờ `translatable` khỏi YAML là trường trở lại một ngôn ngữ; `_i18n` còn trong dữ liệu nhưng không được đọc.
