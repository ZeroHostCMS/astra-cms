# Blueprint: thiết kế mục tiêu

<p><a href="README.md">English</a> · <b>Tiếng Việt</b></p>

> **Thiết kế mục tiêu.** Các trang này mô tả hướng đi của Astra CMS và public API dự kiến. Code mẫu có thể chưa compile được, và số liệu hiệu năng là mục tiêu thiết kế. Những gì đã chạy nằm ở [Những gì đang chạy](../what-runs-today.vi.md) và mục [Trạng thái dự án](../../README.vi.md#trạng-thái-dự-án) trong README.

| Trang | Nội dung |
| --- | --- |
| [Kiến trúc](architecture.vi.md) | Hệ thống mục tiêu trong một sơ đồ: kernel pod, plugin host, control plane, giao dịch, lưu trữ |
| [DocType engine](doctype-engine.vi.md) | DocType khai báo những gì, lưu trữ zero-DDL, vòng đời chứng từ, overlay, API sinh tự động |
| [Hệ thống plugin](plugin-system.vi.md) | Extension point có kiểu, ba tầng cô lập, manifest của app, rollout, bảo mật |
| [Hợp đồng tương thích](compatibility-contract.vi.md) | Nền tảng thay đổi mỗi ngày mà không phá vỡ hôm qua bằng cách nào |
| [Đa tenant](multi-tenancy.vi.md) | Mô hình tenant, profile cô lập, quota, vòng đời |
| [Tuân thủ](compliance.vi.md) | Metadata tuân thủ trên DocType, control trong kernel, tự động hoá bằng chứng |
| [Hướng tới ERP](erp.vi.md) | Astra ERP, sản phẩm thứ hai trên nền tảng |
| [Hiệu năng](performance.vi.md) | Nguyên tắc và mục tiêu thiết kế |
| [AI](ai-native.vi.md) | Cơ chế cho agent viết app và agent dùng app |
| [Trải nghiệm lập trình viên](developer-experience.vi.md) | API mục tiêu qua năm ví dụ, cấu trúc module dự kiến, quy trình mục tiêu |

Liên quan: [Tầm nhìn](../vision.vi.md) · [Lập luận thiết kế](../explain.md) · [Lộ trình](../roadmap.vi.md)
