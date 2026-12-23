---
phase: 9
title: "Phase 9: Tài liệu và review"
status: done
priority: P2
effort: "1d"
dependencies: [2, 3, 4, 5, 6, 7, 8]
---

# Phase 9: Tài liệu và review

## Overview

Tài liệu song ngữ mô tả đúng những gì đã chạy, và thay đổi SPI cùng hai migration được review trước khi gộp.

## Requirements

- Tài liệu chỉ nói "chạy" cho phần có trong repo (AGENTS.md mục 7).
- Mỗi tài liệu có bản `name.md` và `name.vi.md`.
- Thay đổi `astra-spi` được nêu rõ vì đó là hợp đồng công khai.

## Files to Create / Modify

- Create: `docs/internationalisation.md` và `docs/internationalisation.vi.md`: header, thứ tự chọn ngôn ngữ, dạng thân lỗi và danh sách mã, cách thêm ngôn ngữ, bản dịch metadata, nội dung dịch được, múi giờ, tiền tệ, tỷ giá, sổ cái hai loại tiền, giới hạn đã biết (lọc trên bản mặc định, không đánh giá lại tỷ giá).
- Modify: `docs/what-runs-today.md` và `.vi.md`, `docs/README.md` và `.vi.md`, `README.md` và `README.vi.md` (một dòng trong bảng tính năng), `docs/roadmap.md` và `.vi.md`.
- Modify: `docs/blueprint/erp.md` và `.vi.md` (phần multi-currency đã có lõi), `docs/blueprint/doctype-engine.md` và `.vi.md` (thuộc tính `translatable`, `currency`, `currency-field`, khối `translations`, kiểu `CurrencyCode`).
- Modify: `CONTRIBUTING.md` (quy tắc: thông báo hướng tới người gọi phải có mã và hai bản dịch), `AGENTS.md` (một dòng về quy tắc đó).
- Modify: `docs/articles/02-doctype.md` và `.vi.md`, `docs/articles/09-developer.md` và `.vi.md` nếu ví dụ trong đó đổi.

## Implementation Steps

1. Đọc từng tài liệu trước khi sửa; đối chiếu mọi câu với code và test.
2. Viết `docs/internationalisation` hai bản.
3. Cập nhật các tài liệu còn lại.
4. Chạy `./mvnw test` toàn bộ, rồi `make demo-reset && make demo-seed` trên k3d.
5. Review code tập trung vào: thay đổi SPI, V9 và V10, cô lập tenant của `TenantSettings` và `ExchangeRate`, đường nóng `GET /api/doc`.
6. So kết quả với Success Criteria trong `plan.md`.

## Todo

- [x] `docs/internationalisation` (en, vi)
- [x] `what-runs-today`, README, roadmap, blueprint
- [x] `CONTRIBUTING.md`, `AGENTS.md`
- [x] Toàn bộ test và demo seed
- [x] Code review và xử lý phát hiện
- [x] Đối chiếu tiêu chí nghiệm thu

Bằng chứng: `./mvnw test` 246 test, 0 lỗi; demo seed trên stack Compose tạm; xem `plans/reports/261223-1206-implementation-i18n-timezone-currency.md`.

## Success Criteria

- Mọi liên kết trong tài liệu mới mở được; ví dụ `curl` trong tài liệu chạy đúng trên demo.
- Review không còn phát hiện mức quan trọng chưa xử lý.
- Mọi dòng trong Success Criteria của `plan.md` được đánh dấu kèm bằng chứng (tên test hoặc lệnh).

## Rollback

Chỉ là tài liệu.
